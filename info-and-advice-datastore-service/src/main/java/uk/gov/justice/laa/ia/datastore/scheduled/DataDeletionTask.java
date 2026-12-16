package uk.gov.justice.laa.ia.datastore.scheduled;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;
import uk.gov.justice.laa.ia.datastore.audit.AuditLogger;
import uk.gov.justice.laa.ia.datastore.client.SlackClient;
import uk.gov.justice.laa.ia.datastore.entity.ApplicationEntity;
import uk.gov.justice.laa.ia.datastore.gateway.ClaimsGateway;
import uk.gov.justice.laa.ia.datastore.models.ApplicationClaimResponse;
import uk.gov.justice.laa.ia.datastore.models.ClaimsModel;
import uk.gov.justice.laa.ia.datastore.repository.ApplicationRepository;
import uk.gov.justice.laa.ia.datastore.service.ApplicationDataDeletionService;
import uk.gov.justice.laa.ia.datastore.service.RetentionDateUpdateService;
import uk.gov.justice.laa.ia.datastore.specification.ApplicationSpecification;

/**
 * Task responsible for deleting completed applications that have passed their data retention period
 * with no additional claims.
 */
@Component
@Slf4j
public class DataDeletionTask extends BaseDataTask {
  private final ClaimsGateway claimsGateway;
  private final int dataRetentionYearsOffset;
  private final RetentionDateUpdateService retentionDateUpdateService;
  private final ApplicationDataDeletionService applicationDataDeletionService;

  /** Constructs the task, binding the configured data retention years offset. */
  public DataDeletionTask(
      ApplicationRepository applicationRepository,
      AuditLogger auditLogger,
      SlackClient slackClient,
      MeterRegistry meterRegistry,
      ClaimsGateway claimsGateway,
      @Value("${laa.datastore.data-retention.years-offset}") int dataRetentionYearsOffset,
      RetentionDateUpdateService retentionDateUpdateService,
      ApplicationDataDeletionService applicationDataDeletionService) {
    super(applicationRepository, auditLogger, slackClient, meterRegistry);
    this.claimsGateway = claimsGateway;
    this.dataRetentionYearsOffset =
        requirePositiveOffset(
            dataRetentionYearsOffset, "laa.datastore.data-retention.years-offset");
    this.retentionDateUpdateService = retentionDateUpdateService;
    this.applicationDataDeletionService = applicationDataDeletionService;
  }

  @Override
  protected Specification<ApplicationEntity> getApplicationSpecification() {
    return ApplicationSpecification.findByExpiredDataRetentionDateAndStatus();
  }

  /**
   * Extends the data retention date (if claims indicate the retention period has not really passed)
   * or deletes the application, each in its own transaction.
   */
  @Override
  @Transactional
  protected ApplicationResult processApplication(ApplicationEntity application) {
    if (application.hasIneligibleMostRecentResult()) {
      // Ineligible applications never lead to a claim, so there is nothing to extend the date for.
      return ApplicationResult.fromChanged(
          applicationDataDeletionService.deleteAndRecord(
              application.getId(), application.getEtag(), getTaskName()));
    }

    final ClaimsModel latestClaim;
    try {
      final var response =
          claimsGateway.getClaims(application.getProviderOfficeCode(), application.getUfn());
      latestClaim = getLatestClaim(response);
    } catch (Exception e) {
      log.error(
          "Error while fetching claims for application with ID {}, skipping application",
          application.getId(),
          e);
      return ApplicationResult.FAILURE;
    }

    if (latestClaim == null) {
      log.error(
          "Latest claim should not be null for a completed application with a data retention date"
              + " as it should only have been set when a claim was originally found"
              + ", skipping deleting or updating the retention date for application {}",
          application.getId());
      return ApplicationResult.FAILURE;
    }

    Instant candidateRetentionDate =
        latestClaim.getUpdatedOn().plus(dataRetentionYearsOffset, ChronoUnit.YEARS).toInstant();
    if (candidateRetentionDate.isAfter(Instant.now())) {
      return ApplicationResult.fromChanged(
          retentionDateUpdateService.saveAndRecord(
              application.getId(),
              application.getEtag(),
              application.getDataRetentionDate(),
              candidateRetentionDate,
              latestClaim.getClaimId()));
    }

    return ApplicationResult.fromChanged(
        applicationDataDeletionService.deleteAndRecord(
            application.getId(), application.getEtag(), getTaskName()));
  }

  private static ClaimsModel getLatestClaim(ApplicationClaimResponse response) {
    return hasClaims(response)
        ? response.getClaims().stream()
            .sorted((c1, c2) -> c2.getUpdatedOn().compareTo(c1.getUpdatedOn()))
            .findFirst()
            .orElse(null)
        : null;
  }

  private static boolean hasClaims(ApplicationClaimResponse response) {
    return response != null && response.getClaims() != null && !response.getClaims().isEmpty();
  }
}
