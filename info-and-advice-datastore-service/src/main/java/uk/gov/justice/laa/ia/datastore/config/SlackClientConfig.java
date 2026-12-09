package uk.gov.justice.laa.ia.datastore.config;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import uk.gov.justice.laa.ia.datastore.client.LoggingSlackClient;
import uk.gov.justice.laa.ia.datastore.client.SlackClient;
import uk.gov.justice.laa.ia.datastore.client.WebhookSlackClient;

/** Configures Slack alerts for scheduled tasks. */
@Configuration
@Slf4j
public class SlackClientConfig {
  /** Selects webhook delivery when configured, otherwise logging. */
  @Bean
  public SlackClient slackClient(
      RestClient.Builder builder, @Value("${laa.datastore.slack.webhook-url:}") String webhookUrl) {
    if (webhookUrl.isBlank()) {
      return new LoggingSlackClient();
    }

    URI uri;
    try {
      uri = URI.create(webhookUrl);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Slack webhook URL must be a valid HTTPS URL");
    }
    if (!"https".equalsIgnoreCase(uri.getScheme())
        || uri.getHost() == null
        || uri.getUserInfo() != null
        || uri.getFragment() != null) {
      throw new IllegalArgumentException("Slack webhook URL must be a valid HTTPS URL");
    }

    var httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    var requestFactory = new JdkClientHttpRequestFactory(httpClient);
    requestFactory.setReadTimeout(Duration.ofSeconds(10));
    var client = new WebhookSlackClient(builder.requestFactory(requestFactory).build(), uri);
    log.info("Slack webhook client configured");
    return client;
  }
}
