# Local draft retention smoke check

This is a local development prototype, **not a UAT or production job**. It checks that an
old draft is deleted by the normal scheduled task, then reseeds it for the next cycle.
It does not call the Claims API. The first run seeds the fixture and exits 1; later
failures leave the fixture intact for investigation.

The script only connects to its dedicated `retention-draft-smoke-local` Docker Compose
Postgres container over a Unix socket. It rejects Docker connection overrides and
non-Unix Docker contexts. The SQL also checks the database, user and connection type.
It briefly disables the application `modified_at` trigger inside its transaction to
backdate the fixture. The UAT job described below uses separate SQL.

## Run locally

From the repository root, start the dedicated database:

```sh
docker compose -p retention-draft-smoke-local -f scripts/retention-smoke/compose.local.yml up -d --wait
```

In another terminal, start the application once with schedulers disabled to run Flyway
migrations. Stop it with Ctrl-C when it has started.

```sh
DB_URL=jdbc:postgresql://127.0.0.1:55433/retention_draft_smoke_local \
DB_USERNAME=retention_draft_smoke_local DB_PASSWORD=retention_draft_smoke_local \
SPRING_PROFILES_ACTIVE=smoke-local DATA_RETENTION_SCHEDULERS_ENABLED=false \
CLAIMS_API_MODE=stub SENTRY_ENABLED=false SERVER_PORT=0 \
./gradlew :info-and-advice-datastore-service:bootRun
```

Seed the first cycle (exit 1 is expected):

```sh
python3 scripts/retention-smoke/local.py
```

Start the application again, with draft deletion scheduled every minute and the other
retention schedules disabled:

```sh
DB_URL=jdbc:postgresql://127.0.0.1:55433/retention_draft_smoke_local \
DB_USERNAME=retention_draft_smoke_local DB_PASSWORD=retention_draft_smoke_local \
SPRING_PROFILES_ACTIVE=smoke-local DATA_RETENTION_SCHEDULERS_ENABLED=true \
RETENTION_RESOLVER_CRON=- RETENTION_DELETION_CRON=- DRAFT_DELETION_CRON='0 * * * * *' \
CLAIMS_API_MODE=stub SENTRY_ENABLED=false SERVER_PORT=0 \
./gradlew :info-and-advice-datastore-service:bootRun
```

Allow at least one minute after startup, then run `python3 scripts/retention-smoke/local.py`
again. Stop the application with Ctrl-C. To stop the dedicated database without deleting its
data, run:

```sh
docker compose -p retention-draft-smoke-local -f scripts/retention-smoke/compose.local.yml stop
```

This checks one fixture, not whether every unrelated task candidate succeeded.

## UAT

The canonical UAT release enables `laa-info-and-advice-datastore-retention-smoke`
at 03:00 UTC. Branch deployments explicitly disable the job. The job uses the existing
UAT RDS secret and verifies the database TLS certificate.

Before merging the promotion, allow the branch deployment to finish and confirm that
the trial CronJob `mem-1639-retention-retention-smoke` is gone. Both releases use the
same fixture and must not run together. There will be a gap until the canonical UAT
deployment after merge.

If there is no fixture, the first scheduled run seeds it and fails intentionally. The
draft task can delete it at 02:00 the following day; the next 03:00 check then verifies
and reseeds it. The canonical job reuses the trial's existing fixture. On a failed check,
the fixture is preserved. The UAT SQL temporarily disables the
`applications` modified-at trigger inside its transaction; a five-second lock timeout
limits waiting for the table lock.

Inspect the job using:

```sh
kubectl -n laa-info-and-advice-datastore-uat get cronjob laa-info-and-advice-datastore-retention-smoke
kubectl -n laa-info-and-advice-datastore-uat get jobs
kubectl -n laa-info-and-advice-datastore-uat logs job/<job-name>
```

Smoke-test Prometheus alerts are managed separately in the Cloud Platform environments
repository. Deploy them after the canonical CronJob exists; Slack delivery must be
verified separately.

## Staging

The canonical staging release enables the same CronJob at 03:00 UTC, using the staging
RDS secret and a staging-specific fixture marker. Its first run seeds the fixture and
fails intentionally; the following day's run verifies deletion and reseeds it. The SQL
uses the same trigger and lock precautions as UAT.

After merging, run the manually triggered **Deploy to staging** workflow on `main`.
Branch deployments disable the smoke job. Inspect it using:

```sh
kubectl -n laa-info-and-advice-datastore-staging get cronjob laa-info-and-advice-datastore-retention-smoke
kubectl -n laa-info-and-advice-datastore-staging get jobs
kubectl -n laa-info-and-advice-datastore-staging logs job/<job-name>
```

The UAT Prometheus alerts do not cover staging.
