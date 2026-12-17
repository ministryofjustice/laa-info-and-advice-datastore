#!/usr/bin/env python3
"""Run the draft retention smoke check against the dedicated local Docker database only."""

import json
import os
from pathlib import Path
import subprocess
import sys

CONTAINER = "retention-draft-smoke-local-postgres-1"
SQL = Path(__file__).with_name("draft.sql")


def docker(*args, input_text=None):
    return subprocess.run(
        ["docker", *args],
        input=input_text,
        capture_output=True,
        text=True,
        check=True,
        timeout=120,
    ).stdout.strip()


def validate_target():
    if os.environ.get("DOCKER_HOST") or os.environ.get("DOCKER_CONTEXT"):
        raise RuntimeError("Docker connection overrides are not allowed")
    context = json.loads(docker("context", "inspect"))
    if len(context) != 1 or not context[0]["Endpoints"]["docker"]["Host"].startswith("unix://"):
        raise RuntimeError("A local Docker Unix socket is required")
    container = json.loads(docker("inspect", CONTAINER))[0]
    labels = container["Config"].get("Labels") or {}
    if (
        not container["State"]["Running"]
        or labels.get("com.docker.compose.project") != "retention-draft-smoke-local"
        or labels.get("com.docker.compose.service") != "postgres"
        or container["Config"]["Image"]
        != "postgres:18@sha256:3a82e1f56c8f0f5616a11103ac3d47e632c3938698946a7ad26da0df1334744a"
    ):
        raise RuntimeError("Dedicated local smoke-test database container not found")


def main():
    try:
        validate_target()
        result = docker(
            "exec",
            "-i",
            CONTAINER,
            "env",
            "-i",
            "PATH=/usr/local/bin:/usr/bin:/bin",
            "PGHOST=/var/run/postgresql",
            "PGUSER=retention_draft_smoke_local",
            "PGDATABASE=retention_draft_smoke_local",
            "psql",
            "-X",
            "-qAt",
            "-v",
            "ON_ERROR_STOP=1",
            input_text=SQL.read_text(),
        )
        if result == "BOOTSTRAPPED":
            print("No draft fixture found: seeded the first cycle; check again after the job runs.")
            return 1
        if result != "PASSED":
            raise RuntimeError("Unexpected database response")
        print("Draft retention smoke check passed; fixture reset for the next cycle.")
        return 0
    except (RuntimeError, subprocess.SubprocessError, OSError, ValueError, KeyError) as error:
        if isinstance(error, subprocess.CalledProcessError):
            print(error.stderr.strip(), file=sys.stderr)
        else:
            print(f"Retention smoke check failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
