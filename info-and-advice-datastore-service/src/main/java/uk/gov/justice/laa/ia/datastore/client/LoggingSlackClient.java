package uk.gov.justice.laa.ia.datastore.client;

import java.util.Map;
import lombok.extern.slf4j.Slf4j;

/** Fallback {@link SlackClient} that logs alerts when a Slack webhook has not been configured. */
@Slf4j
public class LoggingSlackClient implements SlackClient {

  @Override
  public void sendAlert(String message, Map<String, ?> properties) {
    log.warn(
        "Slack alert: {} | source: info-and-advice-datastore | properties: {}",
        message,
        properties);
  }
}
