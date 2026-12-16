package uk.gov.justice.laa.ia.datastore.gateway;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import uk.gov.justice.laa.ia.datastore.config.ClaimsApiProperties;
import uk.gov.justice.laa.ia.datastore.models.ApplicationClaimResponse;
import uk.gov.justice.laa.ia.datastore.models.ClaimsModel;

/**
 * Calls the claims API retention lookup, which returns only VALID claims for an office and UFN
 * without any PII. Results are paged, so every page is read to make sure the latest claim is seen.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "laa.datastore.claims-api.mode", havingValue = "live")
public class ClaimsApiGateway implements ClaimsGateway {
  private static final String RETENTION_LOOKUP_PATH = "/api/v1/claims/retention-lookup";
  private static final String RATE_LIMITER_NAME = "claims-api";
  private static final String RETRY_NAME = "claims-api";
  private static final String REQUEST_DURATION_METRIC = "claims.api.request.duration";
  private static final int MAX_429_RETRIES = 3;
  private static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(30);

  private final RestClient restClient;
  private final RateLimiter rateLimiter;
  private final Retry retry;
  private final Timer requestDurationTimer;
  private final int pageSize;

  /** Builds the REST client from {@link ClaimsApiProperties}. */
  public ClaimsApiGateway(
      RestClient.Builder restClientBuilder,
      ClaimsApiProperties properties,
      MeterRegistry meterRegistry) {
    if (properties.requestsPerSecond() <= 0) {
      throw new IllegalArgumentException(
          "Claims API requests per second must be greater than zero");
    }
    final var httpClient =
        HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build();
    final var requestFactory = new JdkClientHttpRequestFactory(httpClient);
    requestFactory.setReadTimeout(properties.readTimeout());
    this.restClient =
        restClientBuilder
            .baseUrl(properties.baseUrl())
            .requestFactory(requestFactory)
            .defaultHeader(HttpHeaders.AUTHORIZATION, properties.apiKey())
            .defaultHeader("X-Service-Name", "info-and-advice-datastore")
            .build();
    this.requestDurationTimer =
        Timer.builder(REQUEST_DURATION_METRIC)
            .description("Time spent waiting for Claims API HTTP responses")
            .register(meterRegistry);
    this.rateLimiter =
        RateLimiterRegistry.of(
                RateLimiterConfig.custom()
                    .limitForPeriod(properties.requestsPerSecond())
                    .limitRefreshPeriod(Duration.ofSeconds(1))
                    .timeoutDuration(Duration.ZERO)
                    .build())
            .rateLimiter(RATE_LIMITER_NAME);
    this.retry =
        Retry.of(
            RETRY_NAME,
            RetryConfig.<RetentionLookupResult>custom()
                .maxAttempts(MAX_429_RETRIES + 1)
                .retryOnException(ClaimsApiGateway::isRetryable429)
                .intervalBiFunction(
                    (attempt, outcome) -> retryDelayMillis(attempt, outcome.getLeft()))
                .build());
    this.pageSize = properties.pageSize();
  }

  @Override
  public ApplicationClaimResponse getClaims(String officeCode, String ufn) {
    final var claims = new ArrayList<ClaimsModel>();
    int page = 0;
    int totalPages;
    do {
      final var result = fetchPage(officeCode, ufn, page);
      if (result == null || result.content() == null) {
        throw new IllegalStateException(
            "Claims API returned no content for page %d, so the claims are incomplete"
                .formatted(page));
      }
      result.content().stream().map(ClaimsApiGateway::toModel).forEach(claims::add);
      totalPages = result.totalPages();
      page++;
    } while (page < totalPages);
    return ApplicationClaimResponse.builder().claims(claims).build();
  }

  private RetentionLookupResult fetchPage(String officeCode, String ufn, int page) {
    return Retry.decorateSupplier(retry, () -> fetchPageOnce(officeCode, ufn, page)).get();
  }

  private RetentionLookupResult fetchPageOnce(String officeCode, String ufn, int page) {
    return RateLimiter.decorateSupplier(
            rateLimiter,
            () -> {
              final long startNanos = System.nanoTime();
              try {
                return restClient
                    .get()
                    .uri(uriBuilder ->
                        uriBuilder
                            .path(RETENTION_LOOKUP_PATH)
                            .queryParam("office_code", "{officeCode}")
                            .queryParam("ufn", "{ufn}")
                            .queryParam("page", "{page}")
                            .queryParam("size", "{size}")
                            .build(officeCode, ufn, page, pageSize))
                    .retrieve()
                    .body(RetentionLookupResult.class);
              } finally {
                requestDurationTimer.record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
              }
            })
        .get();
  }

  private static boolean isRetryable429(Throwable throwable) {
    if (!(throwable instanceof HttpClientErrorException.TooManyRequests exception)) {
      return false;
    }
    return parseRetryAfter(exception.getResponseHeaders())
        .map(delay -> delay.compareTo(MAX_RETRY_DELAY) <= 0)
        .orElse(true);
  }

  private static long retryDelayMillis(int attempt, Throwable throwable) {
    if (!(throwable instanceof HttpClientErrorException.TooManyRequests exception)) {
      return 0;
    }
    final var retryAfter = parseRetryAfter(exception.getResponseHeaders());
    if (retryAfter.isPresent()) {
      return retryAfter.get().toMillis();
    }
    if (exception.getResponseHeaders() != null
        && exception.getResponseHeaders().containsHeader(HttpHeaders.RETRY_AFTER)) {
      log.warn("Claims API returned an invalid Retry-After header; using exponential backoff");
    }
    final int exponent = Math.max(0, attempt - 1);
    final var delay = Duration.ofSeconds(1L << exponent);
    log.warn(
        "Claims API returned 429; retrying in {} ms (retry {} of {})",
        delay.toMillis(),
        attempt,
        MAX_429_RETRIES);
    return delay.toMillis();
  }

  private static Optional<Duration> parseRetryAfter(HttpHeaders headers) {
    if (headers == null || headers.getFirst(HttpHeaders.RETRY_AFTER) == null) {
      return Optional.empty();
    }
    final var value = headers.getFirst(HttpHeaders.RETRY_AFTER);
    try {
      final long seconds = Long.parseLong(value);
      return seconds >= 0 ? Optional.of(Duration.ofSeconds(seconds)) : Optional.empty();
    } catch (NumberFormatException ignored) {
      try {
        final var retryAt = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
        final var delay = Duration.between(Instant.now(), retryAt.toInstant());
        return Optional.of(delay.isNegative() ? Duration.ZERO : delay);
      } catch (DateTimeParseException ignoredDate) {
        return Optional.empty();
      }
    }
  }

  private static ClaimsModel toModel(RetentionLookupClaim claim) {
    if (claim.updatedOn() == null) {
      throw new IllegalStateException(
          "Claims API returned claim %s without updated_on".formatted(claim.claimId()));
    }
    return ClaimsModel.builder()
        .claimId(claim.claimId())
        .status(claim.status())
        .createdOn(claim.createdOn())
        .updatedOn(claim.updatedOn())
        .build();
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  record RetentionLookupResult(
      List<RetentionLookupClaim> content, @JsonProperty("total_pages") int totalPages) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  record RetentionLookupClaim(
      @JsonProperty("claim_id") UUID claimId,
      String status,
      @JsonProperty("created_on") OffsetDateTime createdOn,
      @JsonProperty("updated_on") OffsetDateTime updatedOn) {}
}
