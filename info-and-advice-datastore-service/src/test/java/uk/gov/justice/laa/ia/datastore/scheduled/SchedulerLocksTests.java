package uk.gov.justice.laa.ia.datastore.scheduled;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;
import uk.gov.justice.laa.ia.datastore.scheduled.config.local.LocalDataDeletionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.local.LocalDataRetentionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.local.LocalDraftDataDeletionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.prod.ProdDataDeletionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.prod.ProdDataRetentionScheduler;
import uk.gov.justice.laa.ia.datastore.scheduled.config.prod.ProdDraftDataDeletionScheduler;

class SchedulerLocksTests {

  @Test
  void allDataRetentionSchedulersShareOneLockSoTheyCannotRunConcurrently() throws Exception {
    final var schedulers =
        List.of(
            LocalDataRetentionScheduler.class,
            ProdDataDeletionScheduler.class,
            LocalDataDeletionScheduler.class,
            ProdDataRetentionScheduler.class);

    for (var scheduler : schedulers) {
      final var run = scheduler.getMethod("run");
      assertEquals(
          true,
          run.isAnnotationPresent(Scheduled.class),
          scheduler.getSimpleName() + " @Scheduled");
      assertEquals(
          SchedulerLocks.DATA_RETENTION,
          run.getAnnotation(SchedulerLock.class).name(),
          scheduler.getSimpleName());
    }
  }

  @Test
  void draftDeletionSchedulersUseTheirOwnLockSoTheyDoNotBlockTheOtherJobs() throws Exception {
    final var schedulers =
        List.of(ProdDraftDataDeletionScheduler.class, LocalDraftDataDeletionScheduler.class);

    for (var scheduler : schedulers) {
      final var run = scheduler.getMethod("run");
      assertEquals(
          true,
          run.isAnnotationPresent(Scheduled.class),
          scheduler.getSimpleName() + " @Scheduled");
      assertEquals(
          SchedulerLocks.DRAFT_DATA_DELETION,
          run.getAnnotation(SchedulerLock.class).name(),
          scheduler.getSimpleName());
    }
    assertNotEquals(SchedulerLocks.DATA_RETENTION, SchedulerLocks.DRAFT_DATA_DELETION);
  }
}
