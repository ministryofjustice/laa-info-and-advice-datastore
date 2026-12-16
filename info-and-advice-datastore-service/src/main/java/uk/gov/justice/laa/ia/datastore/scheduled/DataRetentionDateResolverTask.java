package uk.gov.justice.laa.ia.datastore.scheduled;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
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
import uk.gov.justice.laa.ia.datastore.service.RetentionDateUpdateService;
import uk.gov.justice.laa.ia.datastore.specification.ApplicationSpecification;

/**
 * Scheduled task that sets the retention date for applications to be deleted for based on data
 * retention policies.
 */
@Component
@Slf4j
public class DataRetentionDateResolverTask extends BaseDataTask {
  private final ClaimsGateway claimsGateway;
  private final int dataRetentionYearsOffset;
  private final int ineligibleRetentionYearsOffset;
  private final RetentionDateUpdateService retentionDateUpdateService;

  /** Constructs the resolver, binding the configured data retention years offsets. */
  public DataRetentionDateResolverTask(
      ApplicationRepository applicationRepository,
      AuditLogger auditLogger,
      SlackClient slackClient,
      MeterRegistry meterRegistry,
      ClaimsGateway claimsGateway,
      @Value("${laa.datastore.data-retention.years-offset}") int dataRetentionYearsOffset,
      @Value("${laa.datastore.data-retention.ineligible-years-offset}")
          int ineligibleRetentionYearsOffset,
      RetentionDateUpdateService retentionDateUpdateService) {
    super(applicationRepository, auditLogger, slackClient, meterRegistry);
    this.claimsGateway = claimsGateway;
    this.dataRetentionYearsOffset =
        requirePositiveOffset(
            dataRetentionYearsOffset, "laa.datastore.data-retention.years-offset");
    this.ineligibleRetentionYearsOffset =
        requirePositiveOffset(
            ineligibleRetentionYearsOffset, "laa.datastore.data-retention.ineligible-years-offset");
    this.retentionDateUpdateService = retentionDateUpdateService;
  }

  @Override
  protected Specification<ApplicationEntity> getApplicationSpecification() {
    return ApplicationSpecification.findByMissingDataRetentionDateAndStatus();
  }

  /**
   * Resolves and saves the retention date for an application missing one, in its own transaction so
   * one failure doesn't prevent others in the collection from being processed.
   */
  @Override
  protected ApplicationResult processApplication(ApplicationEntity application) {
    RetentionDateUpdate update = shouldUpdateDataRetentionDate(application);
    if (update.shouldUpdate) {
      Instant previousRetentionDate = application.getDataRetentionDate();
      return ApplicationResult.fromChanged(
          retentionDateUpdateService.saveAndRecord(
              application.getId(),
              application.getEtag(),
              previousRetentionDate,
              update.newRetentionDate,
              update.claimsId()));
    }
    return ApplicationResult.APPLICATION_SKIPPED;
  }

  private record RetentionDateUpdate(
      boolean shouldUpdate, Instant newRetentionDate, UUID claimsId) {
    static RetentionDateUpdate hasApproval(Instant newRetentionDate, UUID claimsId) {
      return new RetentionDateUpdate(true, newRetentionDate, claimsId);
    }

    static RetentionDateUpdate noApproval() {
      return new RetentionDateUpdate(false, null, null);
    }
  }

  private RetentionDateUpdate shouldUpdateDataRetentionDate(ApplicationEntity application) {
    if (application.hasIneligibleMostRecentResult()) {
      // Ineligible applications never lead to a claim, so their date is based on the last
      // modification and the claims API isn't consulted.
      return RetentionDateUpdate.hasApproval(
          addYears(
              application.getModifiedAt().atOffset(ZoneOffset.UTC), ineligibleRetentionYearsOffset),
          null);
    }
    if (application.getUfn() == null || application.getUfn().isBlank()) {
      log.warn(
          "Completed application with ID {} has no UFN, skipping application", application.getId());
      return RetentionDateUpdate.noApproval();
    }
    final var response =
        claimsGateway.getClaims(application.getProviderOfficeCode(), application.getUfn());
    final var latestClaim = getLatestClaim(response);
    if (latestClaim != null) {
      return RetentionDateUpdate.hasApproval(
          addYears(latestClaim.getUpdatedOn(), dataRetentionYearsOffset), latestClaim.getClaimId());
    }
    return RetentionDateUpdate.noApproval();
  }

  private static Instant addYears(OffsetDateTime from, int years) {
    return from.plus(years, ChronoUnit.YEARS).toInstant();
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
