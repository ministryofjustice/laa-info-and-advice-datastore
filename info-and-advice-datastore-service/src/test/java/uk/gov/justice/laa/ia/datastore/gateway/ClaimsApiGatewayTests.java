package uk.gov.justice.laa.ia.datastore.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import uk.gov.justice.laa.ia.datastore.config.ClaimsApiProperties;

class ClaimsApiGatewayTests {
  private static final String API_KEY = "secret-key";
  private static final UUID CLAIM_1 = UUID.randomUUID();
  private static final UUID CLAIM_2 = UUID.randomUUID();

  private HttpServer server;
  private final List<String> requestUris = new ArrayList<>();
  private final List<String> authHeaders = new ArrayList<>();
  private final List<String> serviceNameHeaders = new ArrayList<>();
  private final List<Long> requestTimesNanos = new ArrayList<>();
  private final PrometheusMeterRegistry meterRegistry =
      new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
  private int errorStatus = 0;
  private int rateLimitResponsesRemaining = 0;
  private String retryAfterHeader;
  private String page0Override;
  private String page1Override;

  @BeforeEach
  void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    server.createContext(
        "/api/v1/claims/retention-lookup",
        exchange -> {
          requestUris.add(exchange.getRequestURI().toString());
          requestTimesNanos.add(System.nanoTime());
          authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
          serviceNameHeaders.add(exchange.getRequestHeaders().getFirst("X-Service-Name"));
          final var query = exchange.getRequestURI().getQuery();
          final var page = query.contains("page=1") ? 1 : 0;
          final var override = page == 1 ? page1Override : page0Override;
          final boolean rateLimited = rateLimitResponsesRemaining > 0;
          if (rateLimited) {
            rateLimitResponsesRemaining--;
          }
          final int responseStatus =
              errorStatus != 0 ? errorStatus : rateLimited ? 429 : HttpStatus.OK.value();
          final var body =
              responseStatus != HttpStatus.OK.value()
                  ? "{}"
                  : override != null ? override : pageBody(page);
          final var bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          if (retryAfterHeader != null) {
            exchange.getResponseHeaders().add("Retry-After", retryAfterHeader);
          }
          exchange.sendResponseHeaders(responseStatus, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  @Test
  void readsEveryPageAndMapsSnakeCaseFields() {
    final var response = gateway().getClaims("0R695K", "230493/001");

    assertEquals(2, response.getClaims().size());
    final var first = response.getClaims().get(0);
    assertEquals(CLAIM_1, first.getClaimId());
    assertEquals("VALID", first.getStatus());
    assertEquals(OffsetDateTime.parse("2024-01-02T03:04:05Z"), first.getCreatedOn());
    assertEquals(OffsetDateTime.parse("2024-02-03T04:05:06Z"), first.getUpdatedOn());
    assertEquals(CLAIM_2, response.getClaims().get(1).getClaimId());
    assertEquals(2, requestUris.size());
  }

  @Test
  void recordsClaimsApiRequestDurationInPrometheusTimer() {
    gateway().getClaims("0R695K", "230493/001");

    final Timer timer = meterRegistry.get("claims.api.request.duration").timer();
    assertEquals(2, timer.count());
    assertTrue(timer.totalTime(TimeUnit.NANOSECONDS) > 0);
    assertTrue(meterRegistry.scrape().contains("claims_api_request_duration_seconds_count"));
  }

  @Test
  void sendsOfficeCodeUfnPagingAndApiKey() {
    gateway().getClaims("0R695K", "230493/001");

    final var firstRequest = requestUris.get(0);
    assertTrue(firstRequest.contains("office_code=0R695K"), firstRequest);
    assertTrue(firstRequest.contains("ufn=230493%2F001"), firstRequest);
    assertTrue(firstRequest.contains("page=0"), firstRequest);
    assertTrue(firstRequest.contains("size=50"), firstRequest);
    assertTrue(requestUris.get(1).contains("page=1"));
    assertEquals(List.of(API_KEY, API_KEY), authHeaders);
    assertEquals(
        List.of("info-and-advice-datastore", "info-and-advice-datastore"), serviceNameHeaders);
  }

  @Test
  void propagatesServerErrorsSoTheCallerCanSkipTheApplication() {
    errorStatus = 500;

    assertThrows(HttpServerErrorException.class, () -> gateway().getClaims("0R695K", "230493/001"));
  }

  @Test
  void failsWhenLaterPageHasNoBodySoDeletionIsNotBasedOnIncompleteClaims() {
    page1Override = "";

    assertThrows(IllegalStateException.class, () -> gateway().getClaims("0R695K", "230493/001"));
  }

  @Test
  void rateLimitsEachPageRequest() {
    final var gateway = gateway(1);

    assertThrows(RequestNotPermitted.class, () -> gateway.getClaims("0R695K", "230493/001"));
    assertEquals(1, requestUris.size());
  }

  @Test
  void retriesTooManyRequestsUsingRetryAfterHeader() {
    rateLimitResponsesRemaining = 1;
    retryAfterHeader = "1";

    final var response = gateway().getClaims("0R695K", "230493/001");

    assertEquals(2, response.getClaims().size());
    assertEquals(3, requestUris.size());
    assertTrue(requestUris.get(0).contains("page=0"));
    assertTrue(requestUris.get(1).contains("page=0"));
    assertTrue(requestUris.get(2).contains("page=1"));
    assertEquals(3, meterRegistry.get("claims.api.request.duration").timer().count());
    assertTrue(
        Duration.ofNanos(requestTimesNanos.get(1) - requestTimesNanos.get(0))
                .compareTo(Duration.ofSeconds(1))
            >= 0);
  }

  @Test
  void usesExponentialBackoffWhenRetryAfterHeaderIsMissing() {
    rateLimitResponsesRemaining = 1;

    gateway().getClaims("0R695K", "230493/001");

    assertEquals(3, requestUris.size());
    assertTrue(
        Duration.ofNanos(requestTimesNanos.get(1) - requestTimesNanos.get(0))
                .compareTo(Duration.ofSeconds(1))
            >= 0);
  }

  @Test
  void propagatesTooManyRequestsAfterMaximumRetries() {
    rateLimitResponsesRemaining = 10;
    retryAfterHeader = "0";

    assertThrows(
        HttpClientErrorException.TooManyRequests.class,
        () -> gateway().getClaims("0R695K", "230493/001"));

    assertEquals(4, requestUris.size());
  }

  @Test
  void failsWhenClaimHasNoUpdatedOn() {
    page0Override =
        """
        {"content":[{"claim_id":"%s","status":"VALID","created_on":"2024-01-02T03:04:05Z"}],\
        "total_pages":1}\
        """
            .formatted(CLAIM_1);

    assertThrows(IllegalStateException.class, () -> gateway().getClaims("0R695K", "230493/001"));
  }

  @Test
  void returnsNoClaimsWhenTheLookupHasNoResults() {
    page0Override = "{\"content\":[],\"total_pages\":0}";

    assertTrue(gateway().getClaims("0R695K", "230493/001").getClaims().isEmpty());
  }

  private ClaimsApiGateway gateway() {
    return gateway(100);
  }

  private ClaimsApiGateway gateway(int requestsPerSecond) {
    final var properties =
        new ClaimsApiProperties(
            ClaimsApiProperties.LIVE_MODE,
            "http://localhost:" + server.getAddress().getPort(),
            API_KEY,
            50,
            requestsPerSecond,
            Duration.ofSeconds(2),
            Duration.ofSeconds(5));
    return new ClaimsApiGateway(RestClient.builder(), properties, meterRegistry);
  }

  private static String pageBody(int page) {
    final var claim = page == 0 ? CLAIM_1 : CLAIM_2;
    return """
    {"content":[{"claim_id":"%s","status":"VALID",\
    "created_on":"2024-01-02T03:04:05Z","updated_on":"2024-02-03T04:05:06Z",\
    "ignored":"x"}],\
    "total_pages":2,"total_elements":2,"number":%d,"size":1}\
    """
        .formatted(claim, page);
  }
}
