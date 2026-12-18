import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("retention_smoke_local", Path(__file__).with_name("local.py"))
local = importlib.util.module_from_spec(spec)
spec.loader.exec_module(local)


def docker_response(*args, **kwargs):
    if args == ("context", "inspect"):
        return json.dumps([{"Endpoints": {"docker": {"Host": "unix:///var/run/docker.sock"}}}])
    if args == ("inspect", local.CONTAINER):
        return json.dumps([{
            "State": {"Running": True},
            "Config": {
                "Labels": {
                    "com.docker.compose.project": "retention-draft-smoke-local",
                    "com.docker.compose.service": "postgres",
                },
                "Image": "postgres:18@sha256:3a82e1f56c8f0f5616a11103ac3d47e632c3938698946a7ad26da0df1334744a",
            },
        }])
    raise AssertionError(args)


class LocalSmokeTest(unittest.TestCase):
    @patch.dict(os.environ, {"DOCKER_HOST": "tcp://prod:2375"}, clear=True)
    @patch.object(local, "docker")
    def test_refuses_docker_connection_override(self, docker):
        with self.assertRaises(RuntimeError):
            local.validate_target()
        docker.assert_not_called()

    @patch.dict(os.environ, {}, clear=True)
    @patch.object(local, "docker")
    def test_refuses_remote_context_before_inspecting_container(self, docker):
        docker.return_value = json.dumps([{"Endpoints": {"docker": {"Host": "tcp://prod:2375"}}}])
        with self.assertRaises(RuntimeError):
            local.validate_target()
        docker.assert_called_once_with("context", "inspect")

    @patch.dict(os.environ, {}, clear=True)
    @patch.object(local, "docker")
    def test_refuses_wrong_container(self, docker):
        def response(*args, **kwargs):
            result = json.loads(docker_response(*args, **kwargs))
            if args[0] == "inspect":
                result[0]["Config"]["Labels"]["com.docker.compose.project"] = "other"
            return json.dumps(result)

        docker.side_effect = response
        with self.assertRaises(RuntimeError):
            local.validate_target()

    @patch.dict(os.environ, {}, clear=True)
    @patch.object(local, "docker")
    def test_bootstrap_reports_failure(self, docker):
        docker.side_effect = lambda *args, **kwargs: (
            "BOOTSTRAPPED" if args[0] == "exec" else docker_response(*args, **kwargs)
        )
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(local.main(), 1)

    @patch.dict(os.environ, {}, clear=True)
    @patch.object(local, "docker")
    def test_success_and_database_errors_propagate(self, docker):
        docker.side_effect = lambda *args, **kwargs: (
            "PASSED" if args[0] == "exec" else docker_response(*args, **kwargs)
        )
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(local.main(), 0)

        def failing(*args, **kwargs):
            if args[0] == "exec":
                raise subprocess.CalledProcessError(1, args, stderr="fixture check failed")
            return docker_response(*args, **kwargs)

        docker.side_effect = failing
        with contextlib.redirect_stderr(io.StringIO()) as stderr:
            self.assertEqual(local.main(), 1)
        self.assertIn("fixture check failed", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
