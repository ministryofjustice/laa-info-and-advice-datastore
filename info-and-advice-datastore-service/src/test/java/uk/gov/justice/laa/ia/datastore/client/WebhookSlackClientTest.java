package uk.gov.justice.laa.ia.datastore.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class WebhookSlackClientTest {
  private static final String WEBHOOK_URL = "https://hooks.slack.com/services/secret";
  private MockRestServiceServer server;
  private WebhookSlackClient client;

  @BeforeEach
  void setUp() {
    RestClient.Builder builder = RestClient.builder();
    server = MockRestServiceServer.bindTo(builder).build();
    client = new WebhookSlackClient(builder.build(), URI.create(WEBHOOK_URL));
  }

  @Test
  void postsAlertAsJson() {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("task", "\"test\"");
    properties.put("failed", 2);
    server
        .expect(requestTo(WEBHOOK_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().contentType(MediaType.APPLICATION_JSON))
        .andExpect(
            content()
                .json(
                    "{\"blocks\":["
                        + "{\"type\":\"markdown\",\"text\":\"# Info and Advice"
                        + " Datastore Data Retention Alert\"},"
                        + "{\"type\":\"markdown\",\"text\":"
                        + "\"Failure: \\\"quoted\\\"\\nnext line\"},"
                        + "{\"type\":\"data_table\",\"caption\":\"Properties\","
                        + "\"rows\":["
                        + "{\"propName\":{\"text\":\"task\",\"type\":\"raw_text\"},"
                        + "\"propValue\":{\"text\":\"\\\"test\\\"\",\"type\":\"raw_text\"}},"
                        + "{\"propName\":{\"text\":\"failed\",\"type\":\"raw_text\"},"
                        + "\"propValue\":{\"text\":\"2\",\"type\":\"raw_text\"}}]}]}",
                    JsonCompareMode.STRICT))
        .andRespond(withSuccess());

    client.sendAlert("Failure: \"quoted\"\nnext line", properties);
    server.verify();
  }

  @Test
  void omitsDataTableWhenPropertiesAreEmpty() {
    server
        .expect(requestTo(WEBHOOK_URL))
        .andExpect(
            content()
                .json(
                    "{\"blocks\":["
                        + "{\"type\":\"markdown\",\"text\":\"# Info and"
                        + " Advice Datastore Data Retention Alert\"},"
                        + "{\"type\":\"markdown\",\"text\":\"failure\"}]}",
                    JsonCompareMode.STRICT))
        .andRespond(withSuccess());

    client.sendAlert("failure", Map.of());
    server.verify();
  }

  @Test
  void sendsLongMessageWithoutSplittingIt() {
    String message = "a".repeat(3001);
    server
        .expect(requestTo(WEBHOOK_URL))
        .andExpect(
            content()
                .json(
                    "{\"blocks\":["
                        + "{\"type\":\"markdown\",\"text\":\"# Info and"
                        + " Advice Datastore Data Retention Alert\"},"
                        + "{\"type\":\"markdown\",\"text\":\""
                        + message
                        + "\"}]}",
                    JsonCompareMode.STRICT))
        .andRespond(withSuccess());

    client.sendAlert(message, Map.of());
    server.verify();
  }

  @Test
  void logsEmptyMessagesWithoutSendingThem() {
    Logger logger = (Logger) LoggerFactory.getLogger(WebhookSlackClient.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      client.sendAlert("", Map.of());
      server.verify();
      assertThat(appender.list)
          .extracting(ILoggingEvent::getFormattedMessage)
          .containsExactly("Failed to send Slack webhook alert: message must not be empty");
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void reportsNonSuccessfulResponsesWithoutExposingWebhook() {
    server.expect(requestTo(WEBHOOK_URL)).andRespond(withStatus(HttpStatus.BAD_REQUEST));

    assertThatCode(() -> client.sendAlert("failure", Map.of())).doesNotThrowAnyException();
  }

  @Test
  void reportsTransportFailuresWithoutExposingWebhook() {
    server
        .expect(requestTo(WEBHOOK_URL))
        .andRespond(request -> {
          throw new IOException("Unable to reach " + WEBHOOK_URL);
        });

    assertThatCode(() -> client.sendAlert("failure", Map.of())).doesNotThrowAnyException();
  }
}
