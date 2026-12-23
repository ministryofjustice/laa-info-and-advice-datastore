package uk.gov.justice.laa.ia.datastore.scheduled;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.sentry.Sentry;
import io.sentry.metrics.IMetricsApi;
import io.sentry.metrics.SentryMetricsParameters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.data.jpa.domain.Specification;
import uk.gov.justice.laa.ia.datastore.audit.AuditAction;
import uk.gov.justice.laa.ia.datastore.audit.AuditLogger;
import uk.gov.justice.laa.ia.datastore.client.SlackClient;
import uk.gov.justice.laa.ia.datastore.entity.ApplicationEntity;
import uk.gov.justice.laa.ia.datastore.repository.ApplicationRepository;

@ExtendWith(MockitoExtension.class)
class BaseDataTaskTest {
  private static final String TASK_NAME = "TestTask";

  @Mock private ApplicationRepository repository;
  @Mock private SlackClient slackClient;

  private final Specification<ApplicationEntity> specification = (root, query, builder) -> null;
  private final Logger taskLogger = (Logger) LoggerFactory.getLogger(BaseDataTask.class);
  private final Logger auditLogger = (Logger) LoggerFactory.getLogger(AuditLogger.LOGGER_NAME);
  private final ListAppender<ILoggingEvent> taskEvents = capturingAppender();
  private final ListAppender<ILoggingEvent> auditEvents = capturingAppender();
  private final List<ApplicationEntity> processed = new ArrayList<>();
  private final PrometheusMeterRegistry meterRegistry =
      new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

  @BeforeEach
  void attach() {
    taskEvents.start();
    auditEvents.start();
    taskLogger.addAppender(taskEvents);
    auditLogger.addAppender(auditEvents);
  }

  @AfterEach
  void detach() {
    taskLogger.detachAppender(taskEvents);
    auditLogger.detachAppender(auditEvents);
    taskEvents.stop();
    auditEvents.stop();
    MDC.clear();
  }

  @Test
  void successfulRunLogsCountsAndCorrelatedAuditEventsWithoutAlerting() {
    var first = application();
    var second = application();
    when(repository.findAll(specification)).thenReturn(List.of(first, second));

    baseDataTask(processed::add).run();

    assertThat(processed).containsExactly(first, second);
    verify(repository).findAll(specification);
    verifyNoInteractions(slackClient);
    assertLog(Level.INFO, "Found 2 applications for task TestTask");
    assertLog(Level.INFO, "Number of applications processed[TestTask]: 2");
    assertAudit("success", 2, 0, 0);
  }

  @Test
  void emptyRunCompletesWithoutAlerting() {
    when(repository.findAll(specification)).thenReturn(List.of());

    baseDataTask(processed::add).run();

    assertThat(processed).isEmpty();
    verifyNoInteractions(slackClient);
    assertLog(Level.INFO, "Found 0 applications for task TestTask");
    assertLog(Level.INFO, "Number of applications processed[TestTask]: 0");
    assertAudit("success", 0, 0, 0);
  }

  @Test
  void processingFailuresAreLoggedAndSummarisedWhileRemainingApplicationsRun() {
    var first = application();
    var second = application();
    var third = application();
    when(repository.findAll(specification)).thenReturn(List.of(first, second, third));

    baseDataTask(
            application -> {
              if (application == first || application == third) {
                throw new IllegalStateException("processing failed");
              }
              processed.add(application);
            })
        .run();

    assertThat(processed).containsExactly(second);
    assertLog(Level.ERROR, "Error processing application " + first.getId() + " for task TestTask");
    assertLog(Level.ERROR, "Error processing application " + third.getId() + " for task TestTask");
    assertLog(Level.INFO, "Number of applications processed[TestTask]: 1");
    verify(slackClient)
        .sendAlert(
            "2 applications failed to process for task TestTask",
            Map.of(
                "task", "TestTask",
                "processed", 1,
                "skipped", 0,
                "failed", 2));
    assertAudit("failure", 1, 0, 2);
  }

  @Test
  void returnedResultsCountProcessedSkippedAndFailedSeparately() {
    var changed = application();
    var skipped = application();
    var failed = application();
    when(repository.findAll(specification)).thenReturn(List.of(changed, skipped, failed));
    IMetricsApi metrics = mock(IMetricsApi.class);

    try (MockedStatic<Sentry> sentry = mockStatic(Sentry.class)) {
      sentry.when(Sentry::metrics).thenReturn(metrics);
      taskWithResults(
              application -> {
                if (application == changed) {
                  return BaseDataTask.ApplicationResult.APPLICATION_PROCESSED;
                }
                if (application == skipped) {
                  return BaseDataTask.ApplicationResult.APPLICATION_SKIPPED;
                }
                return BaseDataTask.ApplicationResult.FAILURE;
              })
          .run();
    }

    assertLog(Level.INFO, "Number of applications processed[TestTask]: 1");
    assertLog(Level.INFO, "Number of applications skipped[TestTask]: 1");
    assertLog(Level.INFO, "Number of applications failed[TestTask]: 1");
    assertMetric(metrics, "scheduled.task.applications.processed", 1.0);
    assertMetric(metrics, "scheduled.task.applications.skipped", 1.0);
    assertMetric(metrics, "scheduled.task.applications.failed", 1.0);
    verify(slackClient)
        .sendAlert(
            "1 applications failed to process for task TestTask",
            Map.of(
                "task", "TestTask",
                "processed", 1,
                "skipped", 1,
                "failed", 1));
    assertAudit("failure", 1, 1, 1);
  }

  @Test
  void skippedApplicationsDoNotFailTaskOrTriggerAlert() {
    when(repository.findAll(specification)).thenReturn(List.of(application()));

    taskWithResults(entity -> BaseDataTask.ApplicationResult.APPLICATION_SKIPPED).run();

    verifyNoInteractions(slackClient);
    assertAudit("success", 0, 1, 0);
  }

  @Test
  void prometheusCountersAccumulateOutcomesEvenWhenAlertFails() {
    var changed = application();
    var skipped = application();
    var failed = application();
    var throwsException = application();
    when(repository.findAll(specification))
        .thenReturn(List.of(changed, skipped, failed, throwsException));
    doThrow(new IllegalStateException("slack unavailable"))
        .when(slackClient)
        .sendAlert(
            "2 applications failed to process for task TestTask",
            Map.of("task", "TestTask", "processed", 1, "skipped", 1, "failed", 2));
    var task =
        taskWithResults(application -> {
          if (application == changed) {
            return BaseDataTask.ApplicationResult.APPLICATION_PROCESSED;
          }
          if (application == skipped) {
            return BaseDataTask.ApplicationResult.APPLICATION_SKIPPED;
          }
          if (application == throwsException) {
            throw new IllegalStateException("processing failed");
          }
          return BaseDataTask.ApplicationResult.FAILURE;
        });

    task.run();
    task.run();

    assertThat(meterRegistry.scrape())
        .contains("scheduled_task_applications_processed_total{task=\"TestTask\"} 2.0")
        .contains("scheduled_task_applications_skipped_total{task=\"TestTask\"} 2.0")
        .contains("scheduled_task_applications_failed_total{task=\"TestTask\"} 4.0");
  }

  @Test
  void prometheusCountersAreZeroWhenLookupFails() {
    when(repository.findAll(specification)).thenThrow(new IllegalStateException("database down"));

    baseDataTask(processed::add).run();

    assertThat(meterRegistry.scrape())
        .contains("scheduled_task_applications_processed_total{task=\"TestTask\"} 0.0")
        .contains("scheduled_task_applications_skipped_total{task=\"TestTask\"} 0.0")
        .contains("scheduled_task_applications_failed_total{task=\"TestTask\"} 0.0");
  }

  @Test
  void prometheusCountersSeparateTasks() {
    when(repository.findAll(specification)).thenReturn(List.of(application()));

    taskWithResults(entity -> BaseDataTask.ApplicationResult.APPLICATION_PROCESSED).run();
    taskWithResults("OtherTask", entity -> BaseDataTask.ApplicationResult.APPLICATION_SKIPPED)
        .run();

    assertThat(meterRegistry.scrape())
        .contains("scheduled_task_applications_processed_total{task=\"TestTask\"} 1.0")
        .contains("scheduled_task_applications_skipped_total{task=\"TestTask\"} 0.0")
        .contains("scheduled_task_applications_processed_total{task=\"OtherTask\"} 0.0")
        .contains("scheduled_task_applications_skipped_total{task=\"OtherTask\"} 1.0");
  }

  @Test
  void runCounterCountsEmptyRuns() {
    when(repository.findAll(specification)).thenReturn(List.of());

    baseDataTask(processed::add).run();

    assertThat(meterRegistry.scrape())
        .contains("scheduled_task_runs_total{outcome=\"success\",task=\"TestTask\"} 1.0")
        .contains("scheduled_task_runs_total{outcome=\"failure\",task=\"TestTask\"} 0.0");
  }

  @Test
  void runCounterRecordsFailedRuns() {
    when(repository.findAll(specification)).thenThrow(new IllegalStateException("database down"));

    baseDataTask(processed::add).run();

    assertThat(meterRegistry.scrape())
        .contains("scheduled_task_runs_total{outcome=\"success\",task=\"TestTask\"} 0.0")
        .contains("scheduled_task_runs_total{outcome=\"failure\",task=\"TestTask\"} 1.0");
  }

  @Test
  void lookupFailureIsLoggedAlertedAndAuditedAsFailure() {
    when(repository.findAll(specification)).thenThrow(new IllegalStateException("database down"));

    baseDataTask(processed::add).run();

    assertThat(processed).isEmpty();
    assertLog(Level.ERROR, "Error fetching applications for task TestTask");
    assertLog(Level.INFO, "Number of applications processed[TestTask]: 0");
    verify(slackClient)
        .sendAlert(
            "Error fetching applications for data retention ",
            Map.of(
                "task", "TestTask",
                "exception", "database down"));
    assertAudit("failure", 0, 0, 0);
  }

  @Test
  void notificationFailureIsAuditedAsFailure() {
    when(repository.findAll(specification)).thenThrow(new IllegalStateException("database down"));
    doThrow(new IllegalStateException("slack unavailable"))
        .when(slackClient)
        .sendAlert(
            "Error fetching applications for data retention ",
            Map.of(
                "task", "TestTask",
                "exception", "database down"));

    baseDataTask(processed::add).run();

    assertAuditEvents("failure");
    assertThat(details(auditEvents.list.get(1)))
        .doesNotContainKeys("labels.processed", "labels.failed");
  }

  private BaseDataTask baseDataTask(Consumer<ApplicationEntity> processor) {
    return taskWithResults(entity -> {
      processor.accept(entity);
      return BaseDataTask.ApplicationResult.APPLICATION_PROCESSED;
    });
  }

  private BaseDataTask taskWithResults(
      Function<ApplicationEntity, BaseDataTask.ApplicationResult> processor) {
    return taskWithResults(TASK_NAME, processor);
  }

  private BaseDataTask taskWithResults(
      String taskName, Function<ApplicationEntity, BaseDataTask.ApplicationResult> processor) {
    return new BaseDataTask(repository, new AuditLogger(), slackClient, meterRegistry) {
      @Override
      protected Specification<ApplicationEntity> getApplicationSpecification() {
        return specification;
      }

      @Override
      protected ApplicationResult processApplication(ApplicationEntity entity) {
        return processor.apply(entity);
      }

      @Override
      protected String getTaskName() {
        return taskName;
      }
    };
  }

  private static ApplicationEntity application() {
    return ApplicationEntity.builder().id(UUID.randomUUID()).build();
  }

  private void assertLog(Level level, String message) {
    assertThat(taskEvents.list)
        .anySatisfy(event -> {
          assertThat(event.getLevel()).isEqualTo(level);
          assertThat(event.getFormattedMessage()).isEqualTo(message);
        });
  }

  private static void assertMetric(IMetricsApi metrics, String name, double value) {
    ArgumentCaptor<SentryMetricsParameters> parameters =
        ArgumentCaptor.forClass(SentryMetricsParameters.class);
    verify(metrics).count(eq(name), eq(value), eq((String) null), parameters.capture());
    assertThat(parameters.getValue().getAttributes().getAttributes().get("task").getValue())
        .isEqualTo(TASK_NAME);
  }

  private void assertAudit(String outcome, int processedCount, int skippedCount, int failedCount) {
    assertAuditEvents(outcome);
    assertThat(details(auditEvents.list.get(1)))
        .containsEntry("labels.processed", processedCount)
        .containsEntry("labels.skipped", skippedCount)
        .containsEntry("labels.failed", failedCount);
  }

  private void assertAuditEvents(String outcome) {
    assertThat(auditEvents.list).hasSize(2);
    assertThat(details(auditEvents.list.get(0)))
        .containsEntry("event.action", AuditAction.TASK_STARTED)
        .containsEntry("event.outcome", "success");
    assertThat(details(auditEvents.list.get(1)))
        .containsEntry("event.action", AuditAction.TASK_COMPLETED)
        .containsEntry("event.outcome", outcome);
    String correlationId = auditEvents.list.get(0).getMDCPropertyMap().get("correlationId");
    assertThat(UUID.fromString(correlationId)).isNotNull();
    for (var event : auditEvents.list) {
      assertThat(event.getLevel()).isEqualTo(Level.INFO);
      assertThat(details(event))
          .containsEntry("event.category", "domain")
          .containsEntry("user.id", "SYSTEM")
          .containsEntry("resource.type", "task")
          .containsEntry("resource.id", TASK_NAME);
      assertThat(event.getMDCPropertyMap()).containsEntry("correlationId", correlationId);
    }
    assertThat(taskEvents.list)
        .allSatisfy(event ->
            assertThat(event.getMDCPropertyMap()).containsEntry("correlationId", correlationId));
    assertThat(MDC.get("correlationId")).isNull();
  }

  private static Map<String, Object> details(ILoggingEvent event) {
    return event.getKeyValuePairs().stream()
        .collect(Collectors.toMap(pair -> pair.key, pair -> pair.value));
  }

  private static ListAppender<ILoggingEvent> capturingAppender() {
    return new ListAppender<>() {
      @Override
      protected void append(ILoggingEvent event) {
        event.prepareForDeferredProcessing();
        super.append(event);
      }
    };
  }
}
