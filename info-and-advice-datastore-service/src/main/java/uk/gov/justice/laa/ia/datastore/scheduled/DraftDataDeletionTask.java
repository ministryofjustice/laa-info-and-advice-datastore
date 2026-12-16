package uk.gov.justice.laa.ia.datastore.scheduled;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;
import uk.gov.justice.laa.ia.datastore.audit.AuditLogger;
import uk.gov.justice.laa.ia.datastore.client.SlackClient;
import uk.gov.justice.laa.ia.datastore.entity.ApplicationEntity;
import uk.gov.justice.laa.ia.datastore.repository.ApplicationRepository;
import uk.gov.justice.laa.ia.datastore.service.ApplicationDataDeletionService;
import uk.gov.justice.laa.ia.datastore.specification.ApplicationSpecification;

/**
 * Task responsible for deleting draft applications that have not been modified within the
 * configured draft retention period. Unlike completed applications, drafts have no claims to
 * consider, so age alone decides deletion.
 */
@Component
public class DraftDataDeletionTask extends BaseDataTask {
  private final int draftRetentionYearsOffset;
  private final ApplicationDataDeletionService applicationDataDeletionService;

  /** Constructs the task, binding the configured draft retention years offset. */
  public DraftDataDeletionTask(
      ApplicationRepository applicationRepository,
      AuditLogger auditLogger,
      SlackClient slackClient,
      MeterRegistry meterRegistry,
      @Value("${laa.datastore.data-retention.draft-years-offset}") int draftRetentionYearsOffset,
      ApplicationDataDeletionService applicationDataDeletionService) {
    super(applicationRepository, auditLogger, slackClient, meterRegistry);
    this.draftRetentionYearsOffset =
        requirePositiveOffset(
            draftRetentionYearsOffset, "laa.datastore.data-retention.draft-years-offset");
    this.applicationDataDeletionService = applicationDataDeletionService;
  }

  @Override
  protected Specification<ApplicationEntity> getApplicationSpecification() {
    final Instant cutoff =
        ZonedDateTime.now(ZoneOffset.UTC).minusYears(draftRetentionYearsOffset).toInstant();
    return ApplicationSpecification.findByExpiredDraft(cutoff);
  }

  @Override
  protected ApplicationResult processApplication(ApplicationEntity application) {
    return ApplicationResult.fromChanged(
        applicationDataDeletionService.deleteAndRecord(
            application.getId(), application.getEtag(), getTaskName()));
  }
}
