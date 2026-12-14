package uk.gov.justice.laa.ia.datastore.client;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class LoggingSlackClientTest {

  @Test
  void sendAlertLogsMessageAndProperties() {
    Logger logger = (Logger) LoggerFactory.getLogger(LoggingSlackClient.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      new LoggingSlackClient().sendAlert("something went wrong", Map.of("task", "TestTask"));
      assertThat(appender.list)
          .extracting(ILoggingEvent::getFormattedMessage)
          .containsExactly(
              "Slack alert: something went wrong | source: info-and-advice-datastore"
                  + " | properties: {task=TestTask}");
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }
}
