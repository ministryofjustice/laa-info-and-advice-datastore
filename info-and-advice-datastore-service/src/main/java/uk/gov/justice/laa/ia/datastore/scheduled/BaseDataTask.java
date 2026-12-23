package uk.gov.justice.laa.ia.datastore.scheduled;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.sentry.Sentry;
import io.sentry.SentryAttribute;
import io.sentry.SentryAttributes;
import io.sentry.metrics.SentryMetricsParameters;
import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.data.jpa.domain.Specification;
import uk.gov.justice.laa.ia.datastore.audit.AuditAction;
import uk.gov.justice.laa.ia.datastore.audit.AuditLogger;
import uk.gov.justice.laa.ia.datastore.audit.AuditLogger.Outcome;
import uk.gov.justice.laa.ia.datastore.client.SlackClient;
import uk.gov.justice.laa.ia.datastore.entity.ApplicationEntity;
import uk.gov.justice.laa.ia.datastore.repository.ApplicationRepository;

/** Shared execution and reporting for scheduled application data tasks. */
@Slf4j
@RequiredArgsConstructor
public abstract class BaseDataTask {
  private static final String PROCESSED_METRIC = "scheduled.task.applications.processed";
  private static final String SKIPPED_METRIC = "scheduled.task.applications.skipped";
  private static final String FAILED_METRIC = "scheduled.task.applications.failed";
  private static final String RUNS_METRIC = "scheduled.task.runs";

  private final ApplicationRepository applicationRepository;
  private final AuditLogger auditLogger;
  private final SlackClient slackClient;
  private final MeterRegistry meterRegistry;
  private Counter processedCounter;
  private Counter skippedCounter;
  private Counter failedCounter;
  private Counter successfulRunCounter;
  private Counter failedRunCounter;

  @PostConstruct
  private void registerOutcomeMetrics() {
    String taskName = getTaskName();
    processedCounter = meterRegistry.counter(PROCESSED_METRIC, "task", taskName);
    skippedCounter = meterRegistry.counter(SKIPPED_METRIC, "task", taskName);
    failedCounter = meterRegistry.counter(FAILED_METRIC, "task", taskName);
    // Registered at zero so a run that never happens is visible as a flat series.
    successfulRunCounter =
        meterRegistry.counter(RUNS_METRIC, "task", taskName, "outcome", "success");
    failedRunCounter = meterRegistry.counter(RUNS_METRIC, "task", taskName, "outcome", "failure");
  }

  protected static int requirePositiveOffset(int value, String property) {
    if (value <= 0) {
      throw new IllegalArgumentException(property + " must be greater than zero");
    }
    return value;
  }

  /**
   * Runs the task, isolating failures when processing individual applications. The completion audit
   * records separate processed, skipped and failed counts. Every run, including one that finds
   * nothing to do, increments {@code scheduled.task.runs} so a missing run can be alerted on.
   */
  public void run() {
    try (var ignored = MDC.putCloseable("correlationId", UUID.randomUUID().toString())) {
      String taskName = getTaskName();
      registerOutcomeMetrics();
      auditLogger.task(AuditAction.TASK_STARTED, taskName, Outcome.SUCCESS, Map.of());
      TaskResult result;
      try {
        result = runInternal();
      } catch (RuntimeException e) {
        auditLogger.task(AuditAction.TASK_COMPLETED, taskName, Outcome.FAILURE, Map.of());
        log.error("Task {} failed with exception", taskName, e);
        failedRunCounter.increment();
        return;
      }
      log.info("Number of applications processed[{}]: {}", getTaskName(), result.processed());
      log.info("Number of applications skipped[{}]: {}", getTaskName(), result.skipped());
      log.info("Number of applications failed[{}]: {}", getTaskName(), result.failedCount());
      recordOutcomeMetrics(taskName, result);
      (result.failed() ? failedRunCounter : successfulRunCounter).increment();
      auditLogger.task(
          AuditAction.TASK_COMPLETED,
          taskName,
          result.failed() ? Outcome.FAILURE : Outcome.SUCCESS,
          Map.of(
              "processed", result.processed(),
              "skipped", result.skipped(),
              "failed", result.failedCount()));
    }
  }

  private void recordOutcomeMetrics(String taskName, TaskResult result) {
    var parameters =
        SentryMetricsParameters.create(
            SentryAttributes.of(SentryAttribute.stringAttribute("task", taskName)));
    var metrics = Sentry.metrics();
    metrics.count(PROCESSED_METRIC, (double) result.processed(), null, parameters);
    metrics.count(SKIPPED_METRIC, (double) result.skipped(), null, parameters);
    metrics.count(FAILED_METRIC, (double) result.failedCount(), null, parameters);
  }

  private TaskResult runInternal() {

    List<ApplicationEntity> applications = List.of();
    try {
      applications = applicationRepository.findAll(getApplicationSpecification());
      log.info("Found {} applications for task {}", applications.size(), getTaskName());
    } catch (Exception e) {
      log.error("Error fetching applications for task {}", getTaskName(), e);
      slackClient.sendAlert(
          "Error fetching applications for data retention ",
          Map.of(
              "task", getTaskName(),
              "exception", e.getMessage()));
      return new TaskResult(0, 0, 0, true);
    }

    int numberOfApplicationsFailedToProcess = 0;
    int numberOfApplicationsProcessed = 0;
    int numberOfApplicationsSkipped = 0;
    for (ApplicationEntity application : applications) {
      try {
        ApplicationResult result = processApplication(application);
        switch (result) {
          case APPLICATION_PROCESSED -> {
            numberOfApplicationsProcessed++;
            processedCounter.increment();
          }
          case APPLICATION_SKIPPED -> {
            numberOfApplicationsSkipped++;
            skippedCounter.increment();
          }
          case FAILURE -> {
            log.error(
                "Failed to process application {} for task {}", application.getId(), getTaskName());
            numberOfApplicationsFailedToProcess++;
            failedCounter.increment();
          }
          default -> throw new IllegalStateException("Unexpected application result: " + result);
        }
      } catch (Exception e) {
        log.error(
            "Error processing application {} for task {}", application.getId(), getTaskName(), e);
        numberOfApplicationsFailedToProcess++;
        failedCounter.increment();
      }
    }
    if (numberOfApplicationsFailedToProcess > 0) {
      slackClient.sendAlert(
          numberOfApplicationsFailedToProcess
              + " applications failed to process for task "
              + getTaskName(),
          Map.of(
              "task", getTaskName(),
              "processed", numberOfApplicationsProcessed,
              "skipped", numberOfApplicationsSkipped,
              "failed", numberOfApplicationsFailedToProcess));
    }
    return new TaskResult(
        numberOfApplicationsProcessed,
        numberOfApplicationsSkipped,
        numberOfApplicationsFailedToProcess,
        numberOfApplicationsFailedToProcess > 0);
  }

  protected abstract Specification<ApplicationEntity> getApplicationSpecification();

  /** Processes one application; exceptions are also counted as failures. */
  protected abstract ApplicationResult processApplication(ApplicationEntity entity);

  /** Outcome of processing one application. */
  protected enum ApplicationResult {
    APPLICATION_PROCESSED,
    APPLICATION_SKIPPED,
    FAILURE;

    static ApplicationResult fromChanged(boolean changed) {
      return changed ? APPLICATION_PROCESSED : APPLICATION_SKIPPED;
    }
  }

  /** Name used for logging, auditing and Slack alerts; defaults to the simple class name. */
  protected String getTaskName() {
    return getClass().getSimpleName();
  }

  private record TaskResult(int processed, int skipped, int failedCount, boolean failed) {}
}
