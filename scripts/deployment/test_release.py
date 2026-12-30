"""Offline fault injection. No Docker daemon, application, deployment host or database needed."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import release as r


class Gates(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.sha = "a" * 40
        self.old = "b" * 40
        self.job = Mock()
        self.job.plan = dict(commit=self.sha, database="drill", cluster="123", volume="test",
                             config="configuration", compose_sha256="config", host_id="host", backend="new-api", frontend="new-web")
        self.job.sha = self.sha
        self.job.directory = self.root
        self.job.path = self.root / (self.sha + ".json")
        self.job.archive = self.root / self.sha
        self.job.history.return_value = "v2"
        self.job.preserve.return_value = dict(backend="old-api", frontend="old-web")
        self.point = hashlib.sha256(b"encrypted").hexdigest()

        def backup(legacy):
            self.job.archive.mkdir()
            (self.job.archive / "point").write_bytes(b"encrypted")
            return "point", self.point

        self.job.backup.side_effect = backup

    def phase(self):
        return json.loads(self.job.path.read_text())["phase"]

    def prepare(self):
        r.execute(self.job, "prepare")

    def apply(self):
        r.execute(self.job, "apply", self.point)

    def test_dry_run_no_mutation(self):
        r.execute(self.job, "dry-run")
        self.assertEqual(list(self.root.iterdir()), [])
        self.assertEqual([x[0] for x in self.job.method_calls], ["preflight"])

    def test_preflight_failure_before_preservation(self):
        self.job.preflight.side_effect = RuntimeError()
        with self.assertRaises(RuntimeError):
            self.prepare()
        self.job.preserve.assert_not_called()
        self.assertFalse(self.job.path.exists())

    def test_wrong_missing_volume_and_cluster(self):
        for name, identity in (("", "123"), ("other", "123"), ("test", "999")):
            mounts = [dict(Type="volume", Name=name, Destination="/var/lib/postgresql/data")] if name else []
            with patch.object(r, "inspect", return_value=json.dumps(mounts)), self.assertRaises(RuntimeError):
                r.validate_storage("id", "test", "123", lambda q: identity)

    def test_missing_or_readable_secret(self):
        f = self.root / "credential"
        with self.assertRaises(FileNotFoundError):
            r.private(f)
        f.write_text("fixture")
        f.chmod(0o644)
        with self.assertRaises(RuntimeError):
            r.private(f, f.stat().st_uid)

    def test_missing_certificate(self):
        (self.root / "pg").mkdir()
        key = self.root / "pg/server.key"
        key.write_text("fixture")
        key.chmod(0o600)
        with self.assertRaises(RuntimeError):
            r.certificates(self.root, key.stat().st_uid)

    def test_runtime_mounts(self):
        paths = ["db-ca.crt", "runtime/spring.datasource.password", "runtime/va.api.key", "runtime/jwt.secret"]
        mounts = [dict(Source=str(r.FILES / path), Destination=str(r.FILES / path), RW=False) for path in paths]
        r.verify_mounts("backend", mounts)
        r.verify_mounts("frontend", [])
        with self.assertRaises(RuntimeError):
            r.verify_mounts("frontend", mounts)
        mounts[0]["Source"] = "/run/nextsitrep/migration.password"
        with self.assertRaises(RuntimeError):
            r.verify_mounts("backend", mounts)

    def test_concurrent_deployment(self):
        with r.lock(self.root), self.assertRaises(BlockingIOError), r.lock(self.root):
            self.fail()

    def test_backup_failure(self):
        self.job.backup.side_effect = RuntimeError()
        with self.assertRaises(RuntimeError):
            self.prepare()
        with self.assertRaises(RuntimeError):
            self.apply()
        self.job.migrate.assert_not_called()

    def test_unverified_or_replaced_archive(self):
        self.prepare()
        with self.assertRaises(RuntimeError):
            r.execute(self.job, "apply", "wrong")
        (self.job.archive / "point").write_bytes(b"changed")
        with self.assertRaises(RuntimeError):
            self.apply()
        self.job.migrate.assert_not_called()

    def test_failed_or_interrupted_migration_never_replayed(self):
        self.prepare()
        self.job.migrate.side_effect = RuntimeError()
        for _ in range(2):
            with self.assertRaises(RuntimeError):
                self.apply()
        self.assertEqual(self.phase(), "migrating")
        self.job.start.assert_not_called()
        self.job.migrate.assert_called_once()

    def test_failed_backend_stops_frontend(self):
        self.prepare()
        self.job.start.side_effect = RuntimeError()
        with self.assertRaises(RuntimeError):
            self.apply()
        self.job.start.assert_called_once_with("backend")
        self.assertEqual(self.phase(), "starting-backend")

    def test_resume_verified_checkpoint(self):
        self.prepare()
        state = json.loads(self.job.path.read_text())
        state["schema"] = "v2"
        r.record(self.job.path, state, "backend-ready")
        self.apply()
        self.job.migrate.assert_not_called()
        self.job.health.assert_called_once_with("backend")
        self.job.start.assert_called_once_with("frontend")

    def test_same_sha_rechecks_health(self):
        self.prepare()
        self.apply()
        self.job.health.side_effect = RuntimeError()
        with self.assertRaises(RuntimeError):
            self.apply()
        self.job.migrate.assert_called_once()
        self.assertEqual(self.job.start.call_count, 2)
        self.assertEqual(self.phase(), "recheck-failed")

    def test_failed_smoke_never_promoted(self):
        self.prepare()
        self.job.smoke.side_effect = RuntimeError()
        with self.assertRaises(RuntimeError):
            self.apply()
        self.assertNotEqual(self.phase(), "verified-traffic-closed")

    def test_rollback_only_prior_compatible_images(self):
        self.prepare()
        self.apply()
        prior = dict(plan=dict(self.job.plan, commit=self.old, **self.job.preserve.return_value),
                     phase="verified-traffic-closed", schema="v1")
        path = self.root / (self.old + ".json")
        path.write_text(json.dumps(prior))
        with self.assertRaises(RuntimeError):
            r.execute(self.job, "rollback", self.point, self.old)
        self.assertEqual(self.job.start.call_count, 2)
        prior["schema"] = "v2"
        path.write_text(json.dumps(prior))
        r.execute(self.job, "rollback", self.point, self.old)
        self.assertEqual(self.phase(), "rolled-back-traffic-closed")
        self.job.migrate.assert_called_once()

    def test_restore_not_supported(self):
        self.prepare()
        with self.assertRaises(RuntimeError):
            r.execute(self.job, "restore", self.point)
        self.job.start.assert_not_called()
