package uk.gov.justice.laa.ia.datastore.scheduled;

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
  private final ApplicationRepository applicationRepository;
  private final AuditLogger auditLogger;
  private final SlackClient slackClient;

  /** Runs the task, isolating failures when processing individual applications. */
  public void run() {
    try (var ignored = MDC.putCloseable("correlationId", UUID.randomUUID().toString())) {
      String taskName = getTaskName();
      auditLogger.task(AuditAction.TASK_STARTED, taskName, Outcome.SUCCESS, Map.of());
      TaskResult result;
      try {
        result = runInternal();
      } catch (RuntimeException e) {
        auditLogger.task(AuditAction.TASK_COMPLETED, taskName, Outcome.FAILURE, Map.of());
        log.error("Task {} failed with exception", taskName, e);
        return;
      }
      log.info("Number of applications processed: {}", result.processed());
      auditLogger.task(
          AuditAction.TASK_COMPLETED,
          taskName,
          result.failed() ? Outcome.FAILURE : Outcome.SUCCESS,
          Map.of("processed", result.processed(), "failed", result.failedCount()));
    }
  }

  private TaskResult runInternal() {
    List<ApplicationEntity> applications = List.of();
    try {
      applications = applicationRepository.findAll(getApplicationSpecification());
      log.info("Found {} applications for task {}", applications.size(), getTaskName());
    } catch (Exception e) {
      log.error("Error fetching applications for task {}", getTaskName(), e);
      slackClient.sendAlert(
          "Error fetching applications for task " + getTaskName() + ": " + e.getMessage());
      return new TaskResult(0, 0, true);
    }

    int numberOfApplicationsFailedToProcess = 0;
    int numberOfApplicationsProcessed = 0;
    for (ApplicationEntity application : applications) {
      try {
        processApplication(application);
        numberOfApplicationsProcessed++;
      } catch (Exception e) {
        log.error(
            "Error processing application {} for task {}", application.getId(), getTaskName(), e);
        numberOfApplicationsFailedToProcess++;
      }
    }
    if (numberOfApplicationsFailedToProcess > 0) {
      slackClient.sendAlert(
          numberOfApplicationsFailedToProcess
              + " applications failed to process for task "
              + getTaskName());
    }
    return new TaskResult(
        numberOfApplicationsProcessed,
        numberOfApplicationsFailedToProcess,
        numberOfApplicationsFailedToProcess > 0);
  }

  protected abstract Specification<ApplicationEntity> getApplicationSpecification();

  protected abstract void processApplication(ApplicationEntity entity);

  /** Name used for logging, auditing and Slack alerts; defaults to the simple class name. */
  protected String getTaskName() {
    return getClass().getSimpleName();
  }

  private record TaskResult(int processed, int failedCount, boolean failed) {}
}
