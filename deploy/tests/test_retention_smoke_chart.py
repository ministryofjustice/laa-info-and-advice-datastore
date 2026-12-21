import os
from pathlib import Path
import subprocess
import tempfile
import unittest

import yaml

from test_backup_chart import CHART, SERVICE, render, selects


TRIAL_RELEASE = "mem-1639-retention"


class RetentionSmokeChartTests(unittest.TestCase):
    def resources(self, environment="uat"):
        result = render(
            environment=environment,
            **{"backups.backupAndPruneSchedulesEnabled": False},
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return [r for r in yaml.safe_load_all(result.stdout) if r]

    def test_enabled_only_for_canonical_uat_and_staging(self):
        for environment in ("uat", "staging", "production"):
            result = render(environment=environment)
            self.assertEqual(result.returncode, 0, result.stderr)
            smoke_enabled = any(
                r and r["metadata"].get("labels", {}).get("app.kubernetes.io/component") == "retention-smoke"
                for r in yaml.safe_load_all(result.stdout)
            )
            self.assertEqual(smoke_enabled, environment in ("uat", "staging"))
        for environment in ("uat", "staging"):
            for release in (TRIAL_RELEASE, "another-branch"):
                with self.subTest(environment=environment, release=release):
                    result = render(environment=environment, release=release,
                                    **{"backups.backupAndPruneSchedulesEnabled": False,
                                       "retentionSmoke.enabled": False})
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertFalse(any(
                        r and r["metadata"].get("labels", {}).get("app.kubernetes.io/component") == "retention-smoke"
                        for r in yaml.safe_load_all(result.stdout)
                    ))
        for settings in (
            {"release": SERVICE, "namespace": f"{SERVICE}-prod"},
            {"release": SERVICE, "namespace": "unrelated-staging"},
            {"environment": "production"},
            {"release": TRIAL_RELEASE},
            {"release": "another-branch"},
            {"environment": "staging", "release": "another-branch"},
            {"release": SERVICE, "kube_version": "1.26.0"},
        ):
            with self.subTest(settings=settings):
                result = render(**{"backups.backupAndPruneSchedulesEnabled": False,
                                   "retentionSmoke.enabled": True, **settings})
                self.assertNotEqual(result.returncode, 0)
        result = render(extra_args=["--set-string", "retentionSmoke.enabled=false"],
                        **{"backups.backupAndPruneSchedulesEnabled": False})
        self.assertNotEqual(result.returncode, 0)

    def test_job_configuration_uses_uat_secret_tls_and_existing_network_policies(self):
        resources = self.resources()
        job = next(r for r in resources if r["kind"] == "CronJob")
        self.assertLessEqual(len(job["metadata"]["name"]), 52)
        spec = job["spec"]
        self.assertEqual((spec["schedule"], spec["timeZone"], spec["concurrencyPolicy"]),
                         ("0 3 * * *", "Etc/UTC", "Forbid"))
        self.assertEqual(spec["jobTemplate"]["spec"]["backoffLimit"], 0)
        template = spec["jobTemplate"]["spec"]["template"]
        pod = template["spec"]
        self.assertFalse(pod["automountServiceAccountToken"])
        container = pod["containers"][0]
        variables = {entry["name"]: entry for entry in container["env"]}
        for variable, key in (("PGHOST", "rds_instance_address"), ("PGDATABASE", "database_name"),
                              ("PGUSER", "database_username"), ("PGPASSWORD", "database_password")):
            self.assertEqual(variables[variable]["valueFrom"]["secretKeyRef"], {
                "name": "rds-postgresql-instance-output", "key": key,
            })
        self.assertEqual(variables["PGSSLMODE"]["value"], "verify-full")
        self.assertEqual(variables["PGSSLROOTCERT"]["value"], "/ca/rds-ca-bundle.pem")
        self.assertTrue(container["securityContext"]["readOnlyRootFilesystem"])
        config = next(r for r in resources if r["kind"] == "ConfigMap"
                      and r["metadata"].get("labels", {}).get("app.kubernetes.io/component") == "retention-smoke")
        self.assertEqual(config["data"]["draft.sql"], (CHART / "files/retention-smoke-draft.sql").read_text())
        self.assertEqual(next(v for v in pod["volumes"] if v["name"] == "script")["configMap"]["name"],
                         config["metadata"]["name"])
        policies = [r for r in resources if r["kind"] == "NetworkPolicy"
                    and selects(r["spec"]["podSelector"], template["metadata"]["labels"])]
        names = {p["metadata"]["name"] for p in policies}
        self.assertTrue(any(name.endswith("-allow-egress-dns") for name in names))
        self.assertTrue(any(name.endswith("-allow-egress-rds") for name in names))

    def test_staging_uses_its_own_fixture_marker_and_existing_network_policies(self):
        resources = self.resources(environment="staging")
        job = next(r for r in resources if r["kind"] == "CronJob")
        spec = job["spec"]
        self.assertEqual((spec["schedule"], spec["timeZone"], spec["concurrencyPolicy"]),
                         ("0 3 * * *", "Etc/UTC", "Forbid"))
        template = spec["jobTemplate"]["spec"]["template"]
        container = template["spec"]["containers"][0]
        variables = {entry["name"]: entry for entry in container["env"]}
        for variable in ("PGHOST", "PGDATABASE", "PGUSER", "PGPASSWORD"):
            self.assertEqual(variables[variable]["valueFrom"]["secretKeyRef"]["name"],
                             "rds-postgresql-instance-output")
        self.assertEqual(variables["PGSSLMODE"]["value"], "verify-full")
        config = next(r for r in resources if r["kind"] == "ConfigMap"
                      and r["metadata"].get("labels", {}).get("app.kubernetes.io/component") == "retention-smoke")
        uat_sql = (CHART / "files/retention-smoke-draft.sql").read_text()
        self.assertIn("retention-smoke-uat", uat_sql)
        self.assertEqual(config["data"]["draft.sql"],
                         uat_sql.replace("retention-smoke-uat", "retention-smoke-staging"))
        policies = [r for r in resources if r["kind"] == "NetworkPolicy"
                    and selects(r["spec"]["podSelector"], template["metadata"]["labels"])]
        names = {p["metadata"]["name"] for p in policies}
        self.assertTrue(any(name.endswith("-allow-egress-dns") for name in names))
        self.assertTrue(any(name.endswith("-allow-egress-rds") for name in names))

    def test_smoke_and_backup_jobs_are_enabled_together(self):
        for environment in ("uat", "staging"):
            with self.subTest(environment=environment):
                result = render(environment=environment)
                self.assertEqual(result.returncode, 0, result.stderr)
                jobs = [r for r in yaml.safe_load_all(result.stdout) if r and r["kind"] == "CronJob"]
                components = [job["metadata"]["labels"]["app.kubernetes.io/component"] for job in jobs]
                self.assertEqual(components.count("backup"), 2)
                self.assertEqual(components.count("retention-smoke"), 1)

    def test_bootstrap_and_failed_checks_fail_without_retry(self):
        job = next(r for r in self.resources() if r["kind"] == "CronJob")
        command = job["spec"]["jobTemplate"]["spec"]["template"]["spec"]["containers"][0]["command"]
        with tempfile.TemporaryDirectory() as work:
            psql = Path(work) / "psql"
            psql.write_text("#!/bin/sh\nprintf '%s\\n' \"$MOCK_RESULT\"\nexit \"$MOCK_EXIT\"\n")
            psql.chmod(0o755)
            for result, status, expected in (("BOOTSTRAPPED", "0", 1), ("PASSED", "0", 0),
                                             ("unexpected", "0", 1), ("", "1", 1)):
                with self.subTest(result=result, status=status):
                    completed = subprocess.run(
                        command, env={**os.environ, "PATH": work, "MOCK_RESULT": result, "MOCK_EXIT": status},
                        capture_output=True, text=True, timeout=5,
                    )
                    self.assertEqual(completed.returncode, expected, completed.stderr)


if __name__ == "__main__":
    unittest.main()
