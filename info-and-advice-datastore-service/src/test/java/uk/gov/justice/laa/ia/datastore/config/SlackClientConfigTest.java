package uk.gov.justice.laa.ia.datastore.config;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;
import uk.gov.justice.laa.ia.datastore.client.LoggingSlackClient;
import uk.gov.justice.laa.ia.datastore.client.SlackClient;
import uk.gov.justice.laa.ia.datastore.client.WebhookSlackClient;

class SlackClientConfigTest {
  private final Logger logger = (Logger) LoggerFactory.getLogger(SlackClientConfig.class);
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withUserConfiguration(SlackClientConfig.class)
          .withBean(RestClient.Builder.class, RestClient::builder);

  @BeforeEach
  void attachAppender() {
    appender.start();
    logger.addAppender(appender);
  }

  @AfterEach
  void detachAppender() {
    logger.detachAppender(appender);
    appender.stop();
  }

  @Test
  void usesLoggingFallbackWhenWebhookIsMissingOrBlank() {
    contextRunner.run(context ->
        assertThat(context.getBean(SlackClient.class)).isInstanceOf(LoggingSlackClient.class));
    contextRunner
        .withPropertyValues("laa.datastore.slack.webhook-url= ")
        .run(context ->
            assertThat(context.getBean(SlackClient.class)).isInstanceOf(LoggingSlackClient.class));
    assertThat(appender.list).isEmpty();
  }

  @Test
  void configuresWebhookClientWhenUrlIsPresent() {
    contextRunner
        .withPropertyValues(
            "laa.datastore.slack.webhook-url=https://hooks.slack.com/services/secret")
        .run(context ->
            assertThat(context.getBean(SlackClient.class)).isInstanceOf(WebhookSlackClient.class));
    assertThat(appender.list).hasSize(1);
    assertThat(appender.list.get(0).getLevel()).isEqualTo(Level.INFO);
    assertThat(appender.list.get(0).getFormattedMessage())
        .isEqualTo("Slack webhook client configured");
  }

  @Test
  void rejectsInvalidWebhookWithoutExposingItsValue() {
    contextRunner
        .withPropertyValues("laa.datastore.slack.webhook-url=http://example.com/secret")
        .run(context ->
            assertThat(context.getStartupFailure())
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .rootCause()
                .hasMessage("Slack webhook URL must be a valid HTTPS URL"));
    assertThat(appender.list).isEmpty();
  }
}
