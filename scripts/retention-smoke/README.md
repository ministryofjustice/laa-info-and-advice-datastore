# Local draft retention smoke check

This is a local development prototype, **not a UAT or production job**. It checks that an
old draft is deleted by the normal scheduled task, then reseeds it for the next cycle.
It does not call the Claims API. The first run seeds the fixture and exits 1; later
failures leave the fixture intact for investigation.

The script only connects to its dedicated `retention-draft-smoke-local` Docker Compose
Postgres container over a Unix socket. It rejects Docker connection overrides and
non-Unix Docker contexts. The SQL also checks the database, user and connection type.
It briefly disables the application `modified_at` trigger inside its transaction to
backdate the fixture. This is safe only for this isolated database and is not a proposed
UAT or staging backdating mechanism.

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

This checks one fixture, not whether every unrelated task candidate succeeded. UAT fixtures,
safe shared-database backdating, scheduling, and production isolation remain to be designed.
