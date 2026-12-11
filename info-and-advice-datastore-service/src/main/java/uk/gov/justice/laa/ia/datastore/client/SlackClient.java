package uk.gov.justice.laa.ia.datastore.client;

import java.util.Map;

/** Sends alerts for scheduled task failures. */
public interface SlackClient {
  /** Sends an alert message with additional properties. */
  void sendAlert(String message, Map<String, ?> properties);
}
