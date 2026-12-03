package uk.gov.justice.laa.ia.datastore.scheduled;

/** Sends alerts for scheduled task failures. */
public interface SlackClient {
  /** Sends an alert message. */
  void sendAlert(String message);
}
