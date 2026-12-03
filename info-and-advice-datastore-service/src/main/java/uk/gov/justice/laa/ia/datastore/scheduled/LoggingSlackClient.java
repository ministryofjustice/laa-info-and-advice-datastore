package uk.gov.justice.laa.ia.datastore.scheduled;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Default {@link SlackClient} that logs alerts rather than sending them anywhere, so scheduled data
 * tasks have somewhere to report failures until a real webhook-backed implementation is wired up.
 */
@Slf4j
@Component
public class LoggingSlackClient implements SlackClient {

  @Override
  public void sendAlert(String message) {
    log.warn("Slack alert: {}", message);
  }
}
