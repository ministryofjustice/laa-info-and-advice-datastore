package uk.gov.justice.laa.ia.datastore.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusOutputFormat;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes Prometheus metrics at {@code /metrics} for the platform scraper. Unauthenticated via
 * {@code laa.springboot.starter.oauth2.unprotected-uris}.
 */
@RestController
@RequiredArgsConstructor
public class MetricsController {

  private static final PrometheusOutputFormat FORMAT = PrometheusOutputFormat.CONTENT_TYPE_004;

  private final PrometheusScrapeEndpoint prometheusScrapeEndpoint;

  /** Returns the current Prometheus scrape in the text exposition format. */
  @GetMapping("/metrics")
  public ResponseEntity<byte[]> metrics() {
    WebEndpointResponse<byte[]> scrape = prometheusScrapeEndpoint.scrape(FORMAT, null);
    return ResponseEntity.status(scrape.getStatus())
        .contentType(MediaType.parseMediaType(FORMAT.getProducedMimeType().toString()))
        .body(scrape.getBody());
  }
}
