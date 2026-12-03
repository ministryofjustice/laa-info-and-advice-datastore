package uk.gov.justice.laa.ia.datastore.scheduled;

import static org.assertj.core.api.Assertions.assertThatCode;

import org.junit.jupiter.api.Test;

class LoggingSlackClientTest {

  @Test
  void sendAlertLogsWithoutThrowing() {
    assertThatCode(() -> new LoggingSlackClient().sendAlert("something went wrong"))
        .doesNotThrowAnyException();
  }
}
