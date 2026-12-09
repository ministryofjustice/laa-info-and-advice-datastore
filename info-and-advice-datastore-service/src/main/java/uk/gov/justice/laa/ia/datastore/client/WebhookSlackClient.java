package uk.gov.justice.laa.ia.datastore.client;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Sends alerts to a Slack incoming webhook. */
@Slf4j
public class WebhookSlackClient implements SlackClient {
  private static final String SOURCE = "info-and-advice-datastore";
  private static final int HEADER_LIMIT = 150;
  private static final int SECTION_LIMIT = 3000;
  private static final int BLOCK_LIMIT = 50;
  private final RestClient restClient;
  private final URI webhookUrl;

  public WebhookSlackClient(RestClient restClient, URI webhookUrl) {
    this.restClient = restClient;
    this.webhookUrl = webhookUrl;
  }

  @Override
  public void sendAlert(String message, Map<String, ?> properties) {
    if (message.isEmpty()) {
      log.error("Failed to send Slack webhook alert: message must not be empty");
      return;
    }
    try {
      restClient
          .post()
          .uri(webhookUrl)
          .contentType(MediaType.APPLICATION_JSON)
          .body(createPayload(message, properties))
          .exchange((request, response) -> {
            if (!response.getStatusCode().is2xxSuccessful()) {
              throw new IllegalStateException(
                  "Slack webhook returned HTTP " + response.getStatusCode().value());
            }
            return null;
          });
    } catch (IllegalStateException e) {
      log.error("Failed to send Slack webhook alert: {}", e.getMessage());
    } catch (RestClientException e) {
      // RestClient exceptions can contain the webhook URL, which is a secret.
      log.error("Failed to send Slack webhook alert");
    }
  }

  private static SlackPayload createPayload(String message, Map<String, ?> properties) {
    List<Object> blocks = new ArrayList<>();
    blocks.add(new SlackMessageHeader());
    if (!message.isEmpty()) {
      blocks.add(new SlackMessageContent(message));
    }
    if (properties != null && !properties.isEmpty()) {
      List<SlackDataTableRow> rows =
          properties.entrySet().stream()
              .map(entry ->
                  new SlackDataTableRow(
                      new SlackDataTableCell(entry.getKey()),
                      new SlackDataTableCell(String.valueOf(entry.getValue()))))
              .collect(Collectors.toList());
      blocks.add(new SlackDataTable(rows));
    }
    return new SlackPayload(blocks);
  }

  private record SlackDataTableCell(String text) {
    @JsonProperty("type")
    String type() {
      return "raw_text";
    }
  }

  private record SlackDataTableRow(SlackDataTableCell propName, SlackDataTableCell propValue) {}

  private record SlackDataTable(List<SlackDataTableRow> rows) {
    @JsonProperty("type")
    String type() {
      return "data_table";
    }

    @JsonProperty("caption")
    String caption() {
      return "Properties";
    }
  }

  private record SlackMessageHeader() {
    @JsonProperty("type")
    String type() {
      return "markdown";
    }

    @JsonProperty("text")
    String text() {
      return "# Info and Advice Datastore Data Retention Alert";
    }
  }

  private record SlackMessageContent(String text) {
    @JsonProperty("type")
    String type() {
      return "markdown";
    }
  }

  private record SlackPayload(List<Object> blocks) {}
}
