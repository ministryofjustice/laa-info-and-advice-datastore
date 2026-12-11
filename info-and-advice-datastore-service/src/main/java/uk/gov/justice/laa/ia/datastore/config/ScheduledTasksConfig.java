package uk.gov.justice.laa.ia.datastore.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import uk.gov.justice.laa.ia.datastore.ExcludeFromCodeCoverage;
import uk.gov.justice.laa.ia.datastore.audit.AuditLogger;
import uk.gov.justice.laa.ia.datastore.client.SlackClient;
import uk.gov.justice.laa.ia.datastore.gateway.ClaimsGateway;
import uk.gov.justice.laa.ia.datastore.repository.ApplicationRepository;
import uk.gov.justice.laa.ia.datastore.scheduled.DataDeletionTask;
import uk.gov.justice.laa.ia.datastore.scheduled.DataRetentionDateResolverTask;
import uk.gov.justice.laa.ia.datastore.scheduled.DraftDataDeletionTask;
import uk.gov.justice.laa.ia.datastore.scheduled.config.local.LocalDataDeletionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.local.LocalDataRetentionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.local.LocalDraftDataDeletionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.prod.ProdDataDeletionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.prod.ProdDataRetentionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.prod.ProdDraftDataDeletionScheduler;
import uk.gov.justice.laa.ia.datastore.service.ApplicationDataDeletionService;
import uk.gov.justice.laa.ia.datastore.service.RetentionDateUpdateService;

/** Configuration class for scheduled tasks. */
@Configuration
@EnableScheduling
@ExcludeFromCodeCoverage(reason = "Config")
public class ScheduledTasksConfig {
  /** Resolves retention dates for completed applications, based on claims or ineligibility. */
  @Bean
  public DataRetentionDateResolverTask dataRetentionDateResolver(
      ApplicationRepository applicationRepository,
      AuditLogger auditLogger,
      SlackClient slackClient,
      MeterRegistry meterRegistry,
      ClaimsGateway claimsGateway,
      @Value("${laa.datastore.data-retention.years-offset}") int dataRetentionYearsOffset,
      @Value("${laa.datastore.data-retention.ineligible-years-offset}")
          int ineligibleRetentionYearsOffset,
      RetentionDateUpdateService retentionDateUpdateService) {
    return new DataRetentionDateResolverTask(
        applicationRepository,
        auditLogger,
        slackClient,
        meterRegistry,
        claimsGateway,
        dataRetentionYearsOffset,
        ineligibleRetentionYearsOffset,
        retentionDateUpdateService);
  }

  /**
   * Bean local development configuration for the data deletion task, runs immediately on startup
   * and then hourly.
   */
  @Bean
  @Profile("local")
  public DataDeletionTask dataDeletionTask(
      ApplicationRepository applicationRepository,
      AuditLogger auditLogger,
      SlackClient slackClient,
      MeterRegistry meterRegistry,
      ClaimsGateway claimsGateway,
      @Value("${laa.datastore.data-retention.years-offset}") int dataRetentionYearsOffset,
      RetentionDateUpdateService retentionDateUpdateService,
      ApplicationDataDeletionService applicationDataDeletionService) {
    return new DataDeletionTask(
        applicationRepository,
        auditLogger,
        slackClient,
        meterRegistry,
        claimsGateway,
        dataRetentionYearsOffset,
        retentionDateUpdateService,
        applicationDataDeletionService);
  }

  /**
   * Nightly data retention scheduler for deployed environments, switched on per environment with
   * {@code laa.datastore.data-retention.schedulers-enabled}.
   */
  @Bean
  @Profile("!local")
  @ConditionalOnProperty(
      name = "laa.datastore.data-retention.schedulers-enabled",
      havingValue = "true")
  public ProdDataRetentionScheduler prodDataRetentionScheduler(
      DataRetentionDateResolverTask dataRetentionDateResolver) {
    return new ProdDataRetentionScheduler(dataRetentionDateResolver);
  }

  /**
   * Nightly data deletion scheduler for deployed environments, switched on per environment with
   * {@code laa.datastore.data-retention.schedulers-enabled}. Runs an hour after the retention date
   * resolver.
   */
  @Bean
  @Profile("!local")
  @ConditionalOnProperty(
      name = "laa.datastore.data-retention.schedulers-enabled",
      havingValue = "true")
  public ProdDataDeletionScheduler prodDataDeletionScheduler(DataDeletionTask dataDeletionTask) {
    return new ProdDataDeletionScheduler(dataDeletionTask);
  }

  /**
   * Bean for the local development data retention scheduler, runs immediately on startup and then
   * each 10 minutes.
   */
  @Bean
  @Profile("local")
  public LocalDataRetentionScheduler localDataRetentionScheduler(
      DataRetentionDateResolverTask dataRetentionDateResolver) {
    return new LocalDataRetentionScheduler(dataRetentionDateResolver);
  }

  /**
   * Bean for the local development data deletion scheduler, runs every 10 minutes starting 5
   * minutes after startup, so it doesn't contend with the retention scheduler for the shared lock.
   */
  @Bean
  @Profile("local")
  public LocalDataDeletionScheduler localDataDeletionScheduler(DataDeletionTask dataDeletionTask) {
    return new LocalDataDeletionScheduler(dataDeletionTask);
  }

  /**
   * Nightly draft deletion scheduler for deployed environments, switched on per environment with
   * {@code laa.datastore.data-retention.schedulers-enabled}. Runs an hour after the data deletion
   * scheduler.
   */
  @Bean
  @Profile("!local")
  @ConditionalOnProperty(
      name = "laa.datastore.data-retention.schedulers-enabled",
      havingValue = "true")
  public ProdDraftDataDeletionScheduler prodDraftDataDeletionScheduler(
      DraftDataDeletionTask draftDataDeletionTask) {
    return new ProdDraftDataDeletionScheduler(draftDataDeletionTask);
  }

  /**
   * Bean for the local development draft deletion scheduler, runs every 10 minutes starting 2
   * minutes after startup.
   */
  @Bean
  @Profile("local")
  public LocalDraftDataDeletionScheduler localDraftDataDeletionScheduler(
      DraftDataDeletionTask draftDataDeletionTask) {
    return new LocalDraftDataDeletionScheduler(draftDataDeletionTask);
  }
}
