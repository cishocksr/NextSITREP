#!/usr/bin/env bash
set +x
exec python3 -I -B - "$(dirname "$0")/../.." <<'PYTHON'
import contextlib
from email.utils import formatdate
import errno
import hashlib
import io
import json
import os
from pathlib import Path
import re
import select
import shutil
import signal
import subprocess
import sys
import tempfile
import textwrap
import time
import types
import unittest
from unittest.mock import Mock, patch
import zipfile


REPO = Path(sys.argv[1]).resolve()
HELPER = REPO / "scripts/ci/init-maven.sh"
# Load the embedded controller without invoking its CLI, for deterministic clock tests.
controller = types.ModuleType("maven_bootstrap")
source = HELPER.read_text().split("<<'PYTHON'\n", 1)[1].rsplit("\nPYTHON\n", 1)[0]
exec(compile(source, str(HELPER), "exec"), controller.__dict__)
SECRET = "synthetic-Authorization-Bearer-and-proxy-secret"
DIST = "wrapper/dists/apache-maven-3.9.9/3477a4f1"

FAKE_CURL = r'''
import json, os, pathlib, shutil, sys
args = sys.argv[1:]
assert args[:2] == ["--disable", "--silent"] and "--location" not in args
assert args[-2:] == ["--", os.environ["F08_MAVEN_URL"]]
destination = args[args.index("--output") + 1]
assert not os.path.lexists(destination), "a partial cache copy survived"
record = pathlib.Path(os.environ["TEST_CALLS"])
homes = json.loads(record.read_text()) if record.exists() else []
if homes:
    assert not pathlib.Path(homes[-1]).exists(), "previous attempt home survived"
case = json.loads(os.environ["TEST_RESPONSES"])[len(homes)]
homes.append(os.environ["MAVEN_USER_HOME"])
record.write_text(json.dumps(homes))
status, code, detail, *headers = case
if status == "blocked":
    pathlib.Path(os.environ["TEST_DOWNLOAD_READY"]).touch()
    import time
    time.sleep(120)
if headers:
    pathlib.Path(args[args.index("--dump-header") + 1]).write_bytes(headers[0].encode("ascii"))
if status == "200":
    shutil.copyfile(os.environ["TEST_ARCHIVE"], destination)
print(status, end="")
print(detail, os.environ["TEST_SECRET"], file=sys.stderr)
sys.exit(code)
'''


class BootstrapTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.runner = self.root / "runner"
        self.runner.mkdir()
        self.backend = self.root / "backend"
        (self.backend / ".mvn/wrapper").mkdir(parents=True)
        self.wrapper = self.backend / "mvnw"
        shutil.copy2(REPO / "backend/mvnw", self.wrapper)
        self.properties = self.backend / ".mvn/wrapper/maven-wrapper.properties"
        self.archive = self.root / "maven.zip"
        self.bin = self.root / "bin"
        self.bin.mkdir()
        # No system PATH fallback. Include only the Wrapper's local utilities,
        # the selected interpreter, and fixture replacements for network paths.
        for tool in ("bash", "dirname", "basename", "uname", "tr", "mktemp", "mkdir",
                     "rm", "unzip", "mv", "grep", "sleep", "cat", "ls", "sha256sum", "shasum"):
            path = shutil.which(tool)
            if path:
                (self.bin / tool).symlink_to(path)
        (self.bin / "python3").symlink_to(sys.executable)
        self.executable(self.bin / "curl", f"#!{sys.executable} -I\n" + FAKE_CURL)
        self.executable(self.bin / "wget", "#!/bin/sh\nexit 97\n")
        self.executable(self.bin / "java", "#!/bin/sh\nexit 0\n")
        self.executable(self.bin / "javac", "#!/bin/sh\nexit 97\n")
        self.github_env = self.root / "github-env"
        self.github_env.touch()
        self.github_output = self.root / "github-output"
        self.github_output.touch()
        self.cached_archive = self.runner / controller.ARCHIVE_PATH
        self.calls = self.root / "calls"
        self.home = self.root / "user"
        for suffix in (".m2/repository", ".m2/wrapper/dists"):
            (self.home / suffix).mkdir(parents=True)
        (self.home / ".m2/settings.xml").write_text("<settings/>")
        (self.home / ".m2/repository/sentinel").write_text("library")
        self.env = {
            "PATH": str(self.bin),
            "HOME": str(self.home),
            "JAVA_HOME": str(self.root),
            "RUNNER_TEMP": str(self.runner),
            "GITHUB_ENV": str(self.github_env),
            "GITHUB_OUTPUT": str(self.github_output),
            "TEST_CALLS": str(self.calls),
            "TEST_ARCHIVE": str(self.archive),
            "TEST_SECRET": SECRET,
        }
        self.elapsed = 0
        self.now = 1780000000
        self.clock = types.SimpleNamespace(monotonic=lambda: time.monotonic() + self.elapsed,
                                           time=lambda: self.now, sleep=self.advance)
        self.make_archive()

    def advance(self, delay):
        self.elapsed += delay

    @staticmethod
    def executable(path, content):
        path.write_text(content)
        path.chmod(0o700)

    def make_archive(self, version="3.9.9"):
        launcher = (
            "#!/bin/sh\n"
            'test -f "$HOME/.m2/settings.xml" && test -f "$HOME/.m2/repository/sentinel" || exit 9\n'
            f"echo 'Apache Maven {version} (offline fixture)'\n"
        )
        with zipfile.ZipFile(self.archive, "w") as archive:
            entry = zipfile.ZipInfo("apache-maven-3.9.9/bin/mvn")
            entry.create_system = 3
            entry.external_attr = 0o100755 << 16
            archive.writestr(entry, launcher)
        pin = hashlib.sha256(self.archive.read_bytes()).hexdigest()
        source = (REPO / "backend/.mvn/wrapper/maven-wrapper.properties").read_text()
        self.properties.write_text(source.split("distributionSha256Sum=")[0] + f"distributionSha256Sum={pin}\n")

    def run_bootstrap(self, responses):
        self.env["TEST_RESPONSES"] = json.dumps(responses)
        signals = (signal.SIGHUP, signal.SIGINT, signal.SIGTERM)
        previous_handlers = [signal.getsignal(sig) for sig in signals]
        with patch.dict(os.environ, self.env, clear=True), patch.object(controller, "time", self.clock), \
                patch.object(controller.random, "uniform", side_effect=lambda low, high: (low + high) / 2), \
                patch.object(sys, "argv", [str(HELPER), str(self.backend)]), \
                contextlib.redirect_stdout(io.StringIO()) as stdout, contextlib.redirect_stderr(io.StringIO()) as stderr:
            exit_code = controller.main()
        self.assertEqual([signal.getsignal(sig) for sig in signals], previous_handlers)
        logs = stdout.getvalue() + stderr.getvalue()
        self.assertNotIn(SECRET, logs)
        if exit_code:
            self.assertEqual(self.github_env.read_text(), "")
            self.assertEqual([path for path in self.runner.iterdir() if path != self.cached_archive.parent], [])
            self.assertEqual(self.github_output.read_text(), "")
        self.assertEqual((self.home / ".m2/repository/sentinel").read_text(), "library")
        self.assertEqual((self.home / ".m2/settings.xml").read_text(), "<settings/>")
        return exit_code, logs

    def assert_attempts(self, count, delays):
        homes = json.loads(self.calls.read_text()) if self.calls.exists() else []
        self.assertEqual(len(homes), count)
        self.assertEqual(len(set(homes)), count)
        self.assertTrue(all(not Path(home).exists() for home in homes))
        self.assertAlmostEqual(self.elapsed, sum(delays), delta=0.05)

    def test_cold_warm_environment_and_untrusted_preexisting_installation(self):
        inherited = self.home / ".m2"
        untrusted = inherited / DIST / "bin/mvn"
        untrusted.parent.mkdir(parents=True)
        self.executable(untrusted, "#!/bin/sh\necho untrusted\nexit 42\n")
        self.env["MAVEN_USER_HOME"] = str(inherited)
        self.assertEqual(self.run_bootstrap([("200", 0, "")])[0], 0)
        key, verified_home = self.github_env.read_text().strip().split("=", 1)
        self.assertEqual(key, "MAVEN_USER_HOME")
        self.assertTrue((Path(verified_home) / DIST / "bin/mvn").is_file())
        self.assertTrue(untrusted.is_file())
        next_step = subprocess.run([str(self.wrapper), "--version"], cwd=self.backend,
                                   env={**self.env, key: verified_home}, capture_output=True, text=True)
        self.assertEqual(next_step.returncode, 0)
        self.assertIn("Apache Maven 3.9.9", next_step.stdout)
        self.assert_attempts(1, [])

    def test_transient_recovery_and_backoff(self):
        cases = [(str(code), 22, "", f"http-{code}") for code in (408, 500, 502, 503, 504)]
        cases.extend([
            ("000", 28, "", "download-timeout"),
            ("000", 56, "Connection reset by peer", "connection-reset"),
            ("000", 6, "Temporary failure in name resolution", "temporary-dns"),
        ])
        for http, exit_code, detail, reason in cases:
            with self.subTest(reason=reason):
                status, logs = self.run_bootstrap([(http, exit_code, detail), ("200", 0, "")])
                self.assertEqual(status, 0)
                self.assertIn(f"stage=download decision=retry in 2s reason={reason}", logs)
                self.assert_attempts(2, [2])
                self.reset_case()

    def reset_case(self):
        self.calls.unlink()
        self.github_env.write_text("")
        self.elapsed = 0
        for path in self.runner.iterdir():
            shutil.rmtree(path)

    def test_multiple_transient_failures(self):
        status, logs = self.run_bootstrap([("503", 22, ""), ("000", 56, "Connection reset by peer"), ("200", 0, "")])
        self.assertEqual(status, 0)
        self.assertIn("decision=retry in 5s reason=connection-reset", logs)
        self.assert_attempts(3, [2, 5])

    @staticmethod
    def throttled(headers=""):
        # A different Retry-After in an earlier response must have no effect.
        return "429", 22, SECRET, f"HTTP/1.1 103 Early Hints\r\nRetry-After: 999\r\n\r\nHTTP/2 429\r\n{headers}\r\n"

    def test_429_backoff_without_valid_retry_after(self):
        for headers in ("", "Retry-After: invalid\r\n", "Retry-After: -12\r\n",
                        "Retry-After: invalid, also invalid\r\n"):
            with self.subTest(headers=headers):
                response = self.throttled(headers)
                status, logs = self.run_bootstrap([response, response, ("200", 0, "")])
                self.assertEqual(status, 0, logs)
                self.assertIn("retry in 9s reason=http-429", logs)
                self.assertIn("retry in 18s reason=http-429", logs)
                self.assert_attempts(3, [9, 18])
                self.reset_case()

    def test_429_valid_retry_after_and_server_clock_skew(self):
        for headers, delay in (
            ("Retry-After: 00012\r\n", 12),
            ("Retry-After: 0\r\n", 8),
            (f"Retry-After: {formatdate(self.now - 5, usegmt=True)}\r\n", 8),
            (f"Retry-After: {formatdate(self.now + 11, usegmt=True)}\r\n", 11),
            (f"Retry-After: {formatdate(self.now + 11, usegmt=True)}\r\n"
             f"Date: {formatdate(self.now - 13, usegmt=True)}\r\n", 24),
        ):
            with self.subTest(delay=delay):
                status, logs = self.run_bootstrap([self.throttled(headers), ("200", 0, "")])
                self.assertEqual(status, 0, logs)
                self.assertIn(f"retry in {delay}s reason=http-429", logs)
                self.assert_attempts(2, [delay])
                self.reset_case()

    def test_429_duplicate_and_excessive_retry_after_stop(self):
        for headers, reason in (
            ("Retry-After: 8\r\nrEtRy-AfTeR: 10\r\n", "ambiguous Retry-After"),
            ("Retry-After: 8, 12\r\n", "ambiguous Retry-After"),
            ("Retry-After: 999999999999999999999\r\n", "insufficient time"),
            ("Retry-After: 70\r\n", "insufficient time"),
        ):
            with self.subTest(headers=headers):
                status, logs = self.run_bootstrap([self.throttled(headers)])
                self.assertEqual(status, 1, logs)
                self.assertIn(reason, logs)
                self.assert_attempts(1, [])
                self.reset_case()

    def test_combined_retry_after_dates_and_mixed_values_stop(self):
        first = formatdate(self.now + 25, usegmt=True)
        second = formatdate(self.now + 45, usegmt=True)
        for value in (f"{first}, {second}", f"{first}, 15", f"15, {second}", f"5, {first}, {second}"):
            with self.subTest(value=value):
                response = self.throttled(f"Retry-After: {value}\r\n")
                status, logs = self.run_bootstrap([response, ("200", 0, "")])
                self.assertEqual(status, 1, logs)
                self.assertIn("ambiguous Retry-After", logs)
                self.assertNotIn(value, logs)
                self.assert_attempts(1, [])
                self.reset_case()

    def test_backoff_overrun_prevents_a_second_wrapper_download(self):
        self.clock.monotonic = lambda: self.elapsed
        run_wrapper = controller.run_wrapper

        def finish_first_attempt(*args):
            result = run_wrapper(*args)
            self.elapsed = 55  # 35 seconds remain, enough for 8 + 25 + 1.
            return result

        def overrun(_delay):
            self.elapsed += 10  # Only 25 seconds remain after the wait.

        self.clock.sleep = Mock(side_effect=overrun)
        with patch.object(controller, "run_wrapper", side_effect=finish_first_attempt) as wrapper:
            status, logs = self.run_bootstrap([self.throttled("Retry-After: 8\r\n"), ("200", 0, "")])
        self.assertEqual(status, 1, logs)
        self.assertIn("retry in 8s", logs)
        self.assertIn("insufficient time for another Wrapper attempt", logs)
        self.clock.sleep.assert_called_once()
        wrapper.assert_called_once()
        self.assertEqual(len(json.loads(self.calls.read_text())), 1)

    def test_cancellation_during_429_backoff(self):
        def interrupt(delay):
            self.advance(delay)
            os.kill(os.getpid(), signal.SIGTERM)

        self.clock.sleep = interrupt
        status, logs = self.run_bootstrap([self.throttled("Retry-After: 12\r\n")])
        self.assertEqual(status, 1, logs)
        self.assertIn("bootstrap interrupted", logs)
        self.assert_attempts(1, [0.05])

    def test_cancellation_during_actual_wrapper_download(self):
        command, environment = self.cli_environment()
        marker = self.root / "download-ready"
        env = {**environment, "TEST_DOWNLOAD_READY": str(marker),
               "TEST_RESPONSES": json.dumps([("blocked", 0, "")])}
        with subprocess.Popen(command, cwd=self.runner, env=env, text=True,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE) as process:
            until = time.monotonic() + 10
            while not marker.exists() and time.monotonic() < until:
                time.sleep(0.01)
            process.send_signal(signal.SIGTERM)
            stdout, stderr = process.communicate(timeout=5)
        self.assertTrue(marker.exists())
        self.assertEqual(process.returncode, 1)
        self.assertIn("bootstrap interrupted", stdout)
        self.assertNotIn(SECRET, stdout + stderr)
        self.assertEqual(list(self.runner.iterdir()), [])
        self.assertEqual(self.github_env.read_text(), "")

    def seed_cache(self):
        self.cached_archive.parent.mkdir()
        shutil.copyfile(self.archive, self.cached_archive)
        self.env["F08_CACHE_HIT"] = "true"

    def test_exact_cache_hit_uses_wrapper_without_any_download(self):
        self.seed_cache()
        status, logs = self.run_bootstrap([])
        self.assertEqual(status, 0, logs)
        self.assertIn("source=verified-cache external-downloads=0", logs)
        self.assert_attempts(0, [])
        _, verified_home = self.github_env.read_text().strip().split("=", 1)
        self.assertTrue((Path(verified_home) / DIST / "bin/mvn").is_file())
        self.assertEqual(self.github_output.read_text(), "")

    def test_cold_cache_stages_only_verified_original_zip(self):
        self.env["F08_CACHE_STAGE"] = "true"
        status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 0, logs)
        self.assert_attempts(1, [])
        self.assertEqual(self.github_output.read_text(), "archive-ready=true\n")
        self.assertEqual(list(self.cached_archive.parent.iterdir()), [self.cached_archive])
        self.assertEqual(self.archive.read_bytes(), self.cached_archive.read_bytes())
        command, env = self.cli_environment()
        result = subprocess.run([*command, "--verify-cache"], cwd=self.runner, env=env,
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.cached_archive.write_bytes(b"tampered")
        result = subprocess.run([*command, "--verify-cache"], cwd=self.runner, env=env,
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 1)
        self.assertIn("staged Maven archive failed verification", result.stderr)

    def assert_verified_home(self):
        key, value = self.github_env.read_text().strip().split("=", 1)
        self.assertEqual(key, "MAVEN_USER_HOME")
        self.assertTrue((Path(value) / DIST / "bin/mvn").is_file())
        self.assertFalse(Path(value).with_name("verified.zip").exists())

    def test_partial_optional_copy_is_removed_before_wrapper_success(self):
        self.env["F08_CACHE_STAGE"] = "true"
        # Inject a write failure inside the private child after writing partial bytes.
        fault = """
def fail_copy(stream, expected, output):
    output.write(b"partial")
    output.flush()
    raise OSError(OPTIONAL_STORAGE_ERRORS[2], "synthetic")

verify = fail_copy
"""
        tool = controller.ARCHIVE_TOOL.replace('\nif __name__ == "__main__":', fault + '\nif __name__ == "__main__":')
        run_wrapper = controller.run_wrapper

        def inspect_attempt(wrapper, env, log, deadline, cancelled):
            status = run_wrapper(wrapper, env, log, deadline, cancelled)
            self.assertFalse((log.parent / "verified.zip").exists())
            return status

        with patch.object(controller, "ARCHIVE_TOOL", tool), \
                patch.object(controller, "run_wrapper", side_effect=inspect_attempt):
            status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 0, logs)
        self.assertIn("Skipping cache save", logs)
        self.assert_verified_home()
        self.assertFalse(self.cached_archive.exists())
        self.assertEqual(self.github_output.read_text(), "")

    def test_optional_staging_filesystem_errors_preserve_verified_home(self):
        self.env["F08_CACHE_STAGE"] = "true"
        mkdir, private_rename, final_rename = Path.mkdir, Path.rename, os.rename
        for failure, diagnostic in (
            ("private-move", "Could not stage Maven distribution ZIP"),
            ("mkdir", "Could not create Maven distribution cache directory"),
            ("final-move", "Could not move verified Maven distribution ZIP"),
        ):
            with self.subTest(failure=failure):
                def fail_mkdir(path, *args, **kwargs):
                    if failure == "mkdir" and path == self.cached_archive.resolve().parent:
                        raise OSError(errno.ENOSPC, SECRET)
                    return mkdir(path, *args, **kwargs)

                def fail_private_rename(path, target):
                    if failure == "private-move" and path.name == "verified.zip":
                        raise OSError(errno.EACCES, SECRET)
                    return private_rename(path, target)

                def fail_final_rename(src, dst, *args, **kwargs):
                    if failure == "final-move" and Path(src).name == "verified.zip" and "dst_dir_fd" in kwargs:
                        raise OSError(errno.EACCES, SECRET)
                    return final_rename(src, dst, *args, **kwargs)

                try:
                    with patch.object(Path, "mkdir", fail_mkdir), patch.object(Path, "rename", fail_private_rename), \
                            patch.object(os, "rename", fail_final_rename):
                        status, logs = self.run_bootstrap([("200", 0, "")])
                    self.assertEqual(status, 0, logs)
                    self.assertIn(diagnostic, logs)
                    self.assert_verified_home()
                    self.assertFalse(self.cached_archive.exists())
                    self.assertEqual(self.github_output.read_text(), "")
                finally:
                    self.reset_case()

    def test_failed_archive_ready_write_leaves_only_the_verified_zip(self):
        self.env["F08_CACHE_STAGE"] = "true"
        write = os.write

        def fail_output(fd, data):
            if data == b"archive-ready=true\n":
                write(fd, b"archive-ready=")
                raise OSError(errno.ENOSPC, SECRET)
            return write(fd, data)

        with patch.object(os, "write", side_effect=fail_output):
            status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 0, logs)
        self.assertIn("Could not confirm Maven archive-ready output", logs)
        self.assert_verified_home()
        self.assertEqual(self.cached_archive.read_bytes(), self.archive.read_bytes())
        self.assertNotIn("archive-ready=true", self.github_output.read_text())

    def test_existing_cache_is_preserved_when_optional_staging_is_skipped(self):
        self.seed_cache()
        self.env.update(F08_CACHE_HIT="", F08_CACHE_STAGE="true")
        self.cached_archive.write_bytes(b"pre-existing")
        status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 0, logs)
        self.assertIn("staging path already exists", logs)
        self.assert_verified_home()
        self.assertEqual(self.cached_archive.read_bytes(), b"pre-existing")
        self.assertEqual(self.github_output.read_text(), "")

    def test_unsafe_archive_ready_output_fails_closed(self):
        self.env["F08_CACHE_STAGE"] = "true"
        alias = self.root / "unsafe-output"
        alias.symlink_to(self.github_output)
        self.env["GITHUB_OUTPUT"] = str(alias)
        status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 1, logs)
        self.assertEqual(self.cached_archive.read_bytes(), self.archive.read_bytes())

    def test_new_download_checksum_or_version_failure_never_stages_zip(self):
        self.env["F08_CACHE_STAGE"] = "true"
        self.archive.write_bytes(self.archive.read_bytes() + b"tampered")
        status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 1)
        self.assertIn("checksum mismatch", logs)
        self.assertFalse(self.cached_archive.exists())
        self.reset_case()
        self.make_archive("3.9.90")
        status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 1)
        self.assertIn("unexpected Maven version", logs)
        self.assertFalse(self.cached_archive.exists())

    def test_invalid_archive_falls_back_without_leaving_a_partial_copy(self):
        original = self.archive.read_bytes()
        for content in (b"", original[:len(original) // 2], original + b"tampered"):
            with self.subTest(size=len(content)):
                self.seed_cache()
                self.cached_archive.write_bytes(content)
                status, logs = self.run_bootstrap([("200", 0, "")])
                self.assertEqual(status, 0, logs)
                self.assertIn("distribution cache rejected", logs)
                self.assert_attempts(1, [])
                self.assertEqual(self.cached_archive.read_bytes(), content)
                self.reset_case()

    def test_unsafe_cache_entries_fall_back_without_touching_the_target(self):
        outside = self.root / "outside"
        outside.mkdir()
        target = outside / self.cached_archive.name
        shutil.copyfile(self.archive, target)
        self.env["F08_CACHE_HIT"] = "true"
        for entry in ("file-symlink", "hard-link", "directory-symlink", "fifo", "directory"):
            with self.subTest(entry=entry):
                parent = self.cached_archive.parent
                if entry == "directory-symlink":
                    parent.symlink_to(outside, target_is_directory=True)
                else:
                    parent.mkdir()
                    if entry == "file-symlink":
                        self.cached_archive.symlink_to(target)
                    elif entry == "hard-link":
                        os.link(target, self.cached_archive)
                    elif entry == "fifo":
                        os.mkfifo(self.cached_archive)
                    else:
                        self.cached_archive.mkdir()
                status, logs = self.run_bootstrap([("200", 0, "")])
                self.assertEqual(status, 0, logs)
                self.assertIn("distribution cache rejected", logs)
                self.assert_attempts(1, [])
                self.assertEqual(target.read_bytes(), self.archive.read_bytes())
                if parent.is_symlink():
                    parent.unlink()
                self.reset_case()

    def test_unconfirmed_cache_hit_ignores_even_a_valid_zip(self):
        self.seed_cache()
        for hit in ("", "false"):
            with self.subTest(hit=hit):
                self.env["F08_CACHE_HIT"] = hit
                status, logs = self.run_bootstrap([("200", 0, "")])
                self.assertEqual(status, 0, logs)
                self.assertNotIn("source=verified-cache", logs)
                self.assert_attempts(1, [])
                self.reset_case()
                self.seed_cache()

    def test_persistent_failure_exhausts_retries(self):
        status, logs = self.run_bootstrap([("000", 28, "")] * 3)
        self.assertEqual(status, 1)
        self.assertIn("retry budget exhausted (download-timeout)", logs)
        self.assert_attempts(3, [2, 5])

    def test_permanent_and_unclassified_failures(self):
        for response, diagnostic in [
            (("404", 22, ""), "http-404"),
            (("302", 0, ""), "http-302"),
            (("000", 60, "certificate error HTTP 503"), "tls-failure"),
            (("000", 6, "Could not resolve host"), "unclassified-download"),
            (("000", 23, "Unexpected local write error"), "unclassified-download"),
            (("503", 23, "Temporary failure in name resolution; Connection reset by peer"), "unclassified-download"),
            (("000", 56, "Unrecognized transport error"), "unclassified-download"),
            (("50x", 22, "HTTP 503"), "invalid-download-status"),
            (("503\n302", 0, ""), "invalid-download-status"),
        ]:
            with self.subTest(diagnostic=diagnostic):
                status, logs = self.run_bootstrap([response])
                self.assertEqual(status, 1)
                self.assertIn(diagnostic, logs)
                self.assert_attempts(1, [])
                self.reset_case()

    def test_checksum_mismatch_is_terminal(self):
        self.archive.write_bytes(self.archive.read_bytes() + b"corruption")
        status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 1)
        self.assertIn("checksum mismatch", logs)
        self.assert_attempts(1, [])

    def test_extraction_failure_is_terminal(self):
        broken = b"not a ZIP"
        self.archive.write_bytes(broken)
        config = self.properties.read_text().split("distributionSha256Sum=")[0]
        self.properties.write_text(config + f"distributionSha256Sum={hashlib.sha256(broken).hexdigest()}\n")
        status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 1)
        self.assertIn("distribution extraction failed", logs)
        self.assert_attempts(1, [])

    def test_ambiguous_wrapper_configuration_never_starts_downloader(self):
        config = self.properties.read_text()
        for contents in (
            config + "distributionSha256Sum=" + "f" * 64 + "\n",
            config + "unexpectedProperty=anything\n",
            config.rstrip("\n"),
            config.replace("distributionUrl=", " distributionUrl="),
        ):
            with self.subTest(contents=contents.splitlines()[-1]):
                self.properties.write_text(contents)
                status, _ = self.run_bootstrap([])
                self.assertEqual(status, 1)
                self.assert_attempts(0, [])

    def test_adapter_restricts_output_to_new_file_in_attempt_subdirectory(self):
        attempt = self.runner / "adapter-attempt"
        download = attempt / "download"
        download.mkdir(parents=True)
        outside = self.root / "outside"
        outside.mkdir()
        filename = controller.URL.rsplit("/", 1)[-1]
        outside_file = outside / filename
        outside_file.write_text("unchanged")
        (attempt / "linked").symlink_to(outside, target_is_directory=True)
        (self.runner / "attempt-alias").symlink_to(attempt, target_is_directory=True)
        (download / filename).symlink_to(outside_file)
        adapter = self.bin / "adapter"
        self.executable(adapter, controller.DOWNLOADER)
        env = {**self.env, "F08_CURL": str(self.bin / "curl"), "F08_ATTEMPT": str(attempt),
               "F08_MAVEN_URL": controller.URL, "MAVEN_USER_HOME": str(attempt / "home"),
               "TEST_RESPONSES": json.dumps([("200", 0, "")])}

        def invoke(destination):
            return subprocess.run([str(adapter), "--quiet", controller.URL, "-O", str(destination)],
                                  env=env, capture_output=True, text=True)

        for destination in (outside_file, attempt / ".." / "outside" / filename,
                            download / ".." / filename, attempt / "linked" / filename,
                            self.runner / "attempt-alias" / "download" / filename,
                            f"{attempt}/./download/{filename}", f"{attempt}//download/{filename}",
                            f"{download}/{filename}/", download / filename, download / "other.zip"):
            with self.subTest(destination=destination):
                self.assertNotEqual(invoke(destination).returncode, 0)
                self.assertFalse(self.calls.exists())
                self.assertEqual(outside_file.read_text(), "unchanged")
        (download / filename).unlink()
        (download / filename).symlink_to(outside / "missing")
        self.assertNotEqual(invoke(download / filename).returncode, 0)
        self.assertFalse((outside / "missing").exists())
        (download / filename).unlink()
        os.link(outside_file, download / filename)
        self.assertNotEqual(invoke(download / filename).returncode, 0)
        self.assertFalse(self.calls.exists())
        self.assertEqual(outside_file.read_text(), "unchanged")
        (download / filename).unlink()
        self.assertEqual(invoke(download / filename).returncode, 0)
        self.assertEqual((download / filename).read_bytes(), self.archive.read_bytes())

    def test_downloader_accepts_macos_var_alias_for_private_attempt(self):
        if sys.platform != "darwin" or not Path("/var").samefile("/private/var"):
            self.skipTest("requires the macOS /var system alias")
        attempt = self.runner.resolve() / "adapter-attempt"
        if not str(attempt).startswith("/private/var/"):
            self.skipTest("requires a fixture directory under the macOS /var system alias")
        (attempt / "download").mkdir(parents=True)
        adapter = self.bin / "adapter"
        self.executable(adapter, controller.DOWNLOADER)
        filename = controller.URL.rsplit("/", 1)[-1]
        destination = str(attempt / "download" / filename)[len("/private"):]
        env = {**self.env, "F08_CURL": str(self.bin / "curl"), "F08_ATTEMPT": str(attempt),
               "F08_MAVEN_URL": controller.URL, "MAVEN_USER_HOME": str(attempt / "home"),
               "TEST_RESPONSES": json.dumps([("200", 0, "")])}
        result = subprocess.run([str(adapter), "--quiet", controller.URL, "-O", destination],
                                env=env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0)
        self.assertEqual(Path(destination).read_bytes(), self.archive.read_bytes())

    def test_wrapper_uses_explicit_child_when_system_mktemp_would_create_sibling(self):
        touched = self.root / "system-mktemp-called"
        self.env["TEST_MKTEMP_TOUCHED"] = str(touched)
        mktemp = self.bin / "mktemp"
        mktemp.unlink()
        self.executable(mktemp, r'''#!/bin/sh
: > "$TEST_MKTEMP_TOUCHED"
sibling="${TMPDIR%/*}/sibling-download"
mkdir "$sibling" || exit 97
printf '%s\n' "$sibling"
''')
        status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 0, logs)
        self.assertFalse(touched.exists())
        self.assertIn("verified Apache Maven 3.9.9", logs)
        self.assert_attempts(1, [])

    def test_private_mktemp_rejects_other_arguments_and_existing_destination(self):
        attempt = self.runner / "attempt"
        attempt.mkdir()
        adapter = self.bin / "adapter"
        self.executable(adapter, controller.DOWNLOAD_DIRECTORY)
        env = {**self.env, "F08_ATTEMPT": str(attempt)}

        def invoke(*args):
            return subprocess.run([str(adapter), *args], env=env, capture_output=True, text=True)

        self.assertNotEqual(invoke("-d", str(self.root / "outside")).returncode, 0)
        self.assertFalse((self.root / "outside").exists())
        child = attempt / "download"
        child.symlink_to(self.root, target_is_directory=True)
        self.assertNotEqual(invoke("-d").returncode, 0)
        self.assertTrue(child.is_symlink())
        child.unlink()
        result = invoke("-d")
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stdout.strip(), str(child))
        self.assertEqual(child.stat().st_mode & 0o777, 0o700)
        self.assertNotEqual(invoke("-d").returncode, 0)

    def test_missing_prerequisite_and_bad_version(self):
        (self.bin / "java").unlink()
        status, logs = self.run_bootstrap([])
        self.assertEqual(status, 1)
        self.assertIn("missing bootstrap prerequisite", logs)
        self.assert_attempts(0, [])
        self.executable(self.bin / "java", "#!/bin/sh\nexit 0\n")
        self.make_archive("3.9.90")
        status, logs = self.run_bootstrap([("200", 0, "")])
        self.assertEqual(status, 1)
        self.assertIn("unexpected Maven version", logs)
        self.assert_attempts(1, [])

    def test_budget_rejects_an_attempt_when_backoff_and_full_attempt_cannot_fit(self):
        now = Mock(side_effect=[60, 70, 70])
        self.clock.monotonic = now
        def failed_attempt(_wrapper, _env, log, _deadline, _cancelled):
            log.touch()
            (log.parent / "download-outcome").write_text("http-503")
            (log.parent / "home").mkdir()  # Simulate a partially installed distribution.
            return 1
        with patch.object(controller, "run_wrapper", side_effect=failed_attempt) as wrapper, \
                patch.dict(os.environ, self.env, clear=True), patch.object(controller, "time", self.clock), \
                contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaisesRegex(controller.BootstrapError, "insufficient time"):
                controller.bootstrap(self.backend, self.runner, self.github_env, 90)
        wrapper.assert_called_once()
        self.assertEqual(self.elapsed, 0)
        self.assertEqual(self.github_env.read_text(), "")
        self.assertEqual(list(self.runner.iterdir()), [])

    def test_retry_cleans_up_partial_installation_before_success(self):
        failed_home = None

        def run_with_partial_installation(wrapper, env, log, deadline, cancelled):
            nonlocal failed_home
            if failed_home is None:
                failed_home = Path(env["MAVEN_USER_HOME"])
                partial_launcher = failed_home / DIST / "bin/mvn"
                partial_launcher.parent.mkdir(parents=True)
                self.executable(partial_launcher, "#!/bin/sh\nexit 42\n")
                log.touch()
                (log.parent / "download-outcome").write_text("http-503")
                return 1
            self.assertFalse(failed_home.exists())
            return run_wrapper(wrapper, env, log, deadline, cancelled)

        run_wrapper = controller.run_wrapper
        with patch.object(controller, "run_wrapper", side_effect=run_with_partial_installation):
            self.assertEqual(self.run_bootstrap([("200", 0, "")])[0], 0)
        self.assert_attempts(1, [2])

    def check_child_cleanup(self, outcome):
        marker = self.root / f"{outcome}-pipe"
        ready_file = self.root / f"{outcome}-ready"
        os.mkfifo(marker)
        disposition = f"exit {outcome}\n" if isinstance(outcome, int) else "wait\n"
        self.executable(self.wrapper, "#!/usr/bin/env bash\n"
                        "bash -c 'trap \"\" TERM; exec 3> \"$1\"; printf 1 >&3; : > \"$2\"; exec sleep 120' "
                        "_ \"$MARKER\" \"$READY\" &\n"
                        'while [[ ! -f $READY ]]; do sleep 0.02; done\n' + disposition)
        reader = os.open(marker, os.O_RDONLY | os.O_NONBLOCK)
        self.addCleanup(os.close, reader)
        popen = subprocess.Popen
        ready = None

        def wait_until_child_is_ready(*args, **kwargs):
            nonlocal ready
            process = popen(*args, **kwargs)
            until = time.monotonic() + 10
            while ready != b"1" and time.monotonic() < until:
                try:
                    ready = os.read(reader, 1)
                except BlockingIOError:
                    pass
                if ready != b"1":
                    time.sleep(0.01)
            return process

        started = time.monotonic()
        with patch.object(controller.subprocess, "Popen", side_effect=wait_until_child_is_ready), \
                patch.object(controller, "ATTEMPT_SECONDS", 0.25):
            def run():
                return controller.run_wrapper(
                    self.wrapper, {**self.env, "MARKER": str(marker), "READY": str(ready_file)},
                    self.root / "log", started + 12, lambda: outcome == "interrupted" and ready == b"1",
                )
            if isinstance(outcome, int):
                self.assertEqual(run(), outcome)
            else:
                with self.assertRaisesRegex(controller.BootstrapError, outcome):
                    run()
        self.assertLess(time.monotonic() - started, 12.0)
        self.assertEqual(ready, b"1")
        # EOF proves the TERM-ignoring child no longer holds its open writer.
        self.assertTrue(select.select([reader], [], [], 1)[0])
        self.assertEqual(os.read(reader, 1), b"")

    def test_process_group_cleanup_on_all_exit_paths(self):
        for outcome in (0, 1, "timed out", "interrupted"):
            with self.subTest(outcome=outcome):
                self.check_child_cleanup(outcome)

    def cli_environment(self):
        scripts = self.root / "scripts/ci"
        scripts.mkdir(parents=True)
        entry = scripts / HELPER.name
        shutil.copyfile(HELPER, entry)
        injected = self.root / "sitecustomize.py"
        injected.write_text(f"open({str(self.root / 'injected')!r}, 'w').close()\n")
        env = {**self.env, "PYTHONPATH": str(self.root)}
        # An unrelated cwd proves that the shell uses the location of the script.
        return ["bash", str(entry)], env

    def test_shell_entry_point_success_and_failure(self):
        command, environment = self.cli_environment()
        for http, code, expected in (("404", 22, 1), ("200", 0, 0)):
            with self.subTest(code=code):
                env = {**environment, "TEST_RESPONSES": json.dumps([(http, code, "")])}
                result = subprocess.run(command, cwd=self.runner, env=env, capture_output=True, text=True, timeout=25)
                self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
                self.assertFalse((self.root / "injected").exists())
                self.assertNotIn(SECRET, result.stdout + result.stderr)
                self.assertRegex(result.stdout, r"attempt 1/3: elapsed=\d+\.\ds remaining=\d+\.\ds")
                if expected:
                    self.assertIn("stage=download decision=terminal reason=http-404", result.stdout)
                    self.assertEqual(self.github_env.read_text(), "")
                    self.assertEqual(list(self.runner.iterdir()), [])
                else:
                    key, home = self.github_env.read_text().strip().split("=", 1)
                    self.assertEqual(key, "MAVEN_USER_HOME")
                    warm = subprocess.run([str(self.wrapper), "--version"], cwd=self.runner,
                                          env={**env, key: home}, capture_output=True, text=True)
                    self.assertEqual(warm.returncode, 0)
                    self.assertIn("Apache Maven 3.9.9", warm.stdout)
                    self.assertEqual(len(json.loads(self.calls.read_text())), 1)
                self.calls.unlink()

    def test_shell_interruption_and_timeout_clean_attempt_and_skip_handoff(self):
        command, environment = self.cli_environment()
        marker = self.root / "wrapper-ready"
        self.executable(self.wrapper, '#!/bin/sh\nmkdir -p "$MAVEN_USER_HOME"\n: > "$READY"\nexec sleep 120\n')
        env = {**environment, "READY": str(marker)}
        with subprocess.Popen(command, cwd=self.runner, env=env, text=True,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE) as process:
            until = time.monotonic() + 10
            while not marker.exists() and time.monotonic() < until:
                time.sleep(0.01)
            process.send_signal(signal.SIGTERM)
            stdout, stderr = process.communicate(timeout=5)
        self.assertTrue(marker.exists())
        self.assertEqual(process.returncode, 1)
        self.assertIn("stage=supervision decision=terminal reason=bootstrap interrupted", stdout)
        self.assertNotIn(SECRET, stdout + stderr)
        self.assertEqual(self.github_env.read_text(), "")
        self.assertEqual(list(self.runner.iterdir()), [])
        # Shorten only the fixture's attempt cap to test the CLI timeout path.
        fixture = self.root / "scripts/ci" / HELPER.name
        fixture.write_text(fixture.read_text().replace("ATTEMPT_SECONDS = 25", "ATTEMPT_SECONDS = 2"))
        timeout = subprocess.run(command, cwd=self.runner, env=env,
                                 capture_output=True, text=True, timeout=10)
        self.assertEqual(timeout.returncode, 1)
        self.assertIn("stage=supervision decision=terminal reason=Wrapper attempt timed out", timeout.stdout)
        self.assertEqual(self.github_env.read_text(), "")
        self.assertEqual(list(self.runner.iterdir()), [])


class WorkflowTest(unittest.TestCase):
    @staticmethod
    def workflow(name):
        return (REPO / ".github/workflows" / name).read_text()

    @staticmethod
    def step(workflow, name):
        body = workflow.split(f"      - name: {name}\n", 1)[1]
        return re.split(r"\n      - name: |\n  [\w-]+:\n", body, maxsplit=1)[0]

    def test_distribution_cache_key_and_exact_hit_contract(self):
        key = ("maven-wrapper-zip-v1-${{ runner.os }}-${{ runner.arch }}-"
               "${{ hashFiles('backend/.mvn/wrapper/maven-wrapper.properties') }}")
        archive = "${{ runner.temp }}/" + str(controller.ARCHIVE_PATH)
        for filename, initializer in (
            ("ci.yml", "Verify Java and initialize Maven Wrapper"),
            ("dependency-check.yml", "Initialize Maven Wrapper"),
            ("dependency-submit-maven.yml", "Verify checkout and initialize Maven Wrapper"),
        ):
            with self.subTest(workflow=filename):
                workflow = self.workflow(filename)
                restore = self.step(workflow, "Restore Maven distribution ZIP")
                bootstrap = self.step(workflow, initializer)
                self.assertIn(f"path: {archive}\n", restore)
                self.assertIn(f"key: {key}", restore)
                self.assertNotIn("restore-keys", restore)
                self.assertIn("continue-on-error: true", restore)
                self.assertIn(
                    "F08_CACHE_HIT: ${{ steps.maven-archive-restore.outcome == 'success' && "
                    "steps.maven-archive-restore.outputs.cache-hit == 'true' }}", bootstrap,
                )
                self.assertNotIn("continue-on-error:", bootstrap)
                self.assertIn("21.0.13+9.0.LTS", workflow)
                self.assertIn("overwrite-settings: false", workflow)
                if filename != "dependency-submit-maven.yml":
                    dependencies = self.step(workflow, "Restore Maven dependencies")
                    self.assertIn("path: ~/.m2/repository", dependencies)
                    self.assertIn("key: backend-maven-", dependencies)
                if filename != "ci.yml":
                    self.assertNotIn("F08_CACHE_STAGE:", workflow)
                    self.assertNotIn("actions/cache/save@", workflow)

        properties = (REPO / "backend/.mvn/wrapper/maven-wrapper.properties").read_bytes()
        for prop in (b"distributionUrl", b"distributionSha256Sum", b"wrapperVersion"):
            changed = properties.replace(prop + b"=", prop + b"=changed-", 1)
            self.assertNotEqual(hashlib.sha256(properties).digest(), hashlib.sha256(changed).digest())

    def test_only_verified_main_push_can_save_and_cache_service_errors_are_local(self):
        workflow = self.workflow("ci.yml")
        bootstrap = self.step(workflow, "Verify Java and initialize Maven Wrapper")
        verify = self.step(workflow, "Revalidate Maven distribution ZIP before saving")
        save = self.step(workflow, "Save verified Maven distribution ZIP")
        guard = ("github.repository == 'cishocksr/NextSITREP' && github.event_name == 'push' && "
                 "github.ref == 'refs/heads/main'")
        normalized = lambda block: " ".join(block.split())
        self.assertIn("F08_CACHE_STAGE: >- ${{ " + guard +
                      " && steps.maven-archive-restore.outcome == 'success'"
                      " && steps.maven-archive-restore.outputs.cache-hit == '' }} run:", normalized(bootstrap))
        self.assertIn("if: >- success() && " + guard +
                      " && steps.maven-bootstrap.outputs.archive-ready == 'true' run:", normalized(verify))
        self.assertIn("if: >- success() && " + guard +
                      " && steps.maven-archive-verify.outcome == 'success' continue-on-error: true", normalized(save))
        self.assertIn("init-maven.sh --verify-cache", verify)
        self.assertLess(workflow.index("Verify reports were generated"),
                        workflow.index("Revalidate Maven distribution ZIP before saving"))
        self.assertLess(workflow.index("Revalidate Maven distribution ZIP before saving"),
                        workflow.index("Save verified Maven distribution ZIP"))
        restore = self.step(workflow, "Restore Maven distribution ZIP")
        for setting in ("path:", "key:"):
            self.assertEqual([line for line in restore.splitlines() if line.strip().startswith(setting)],
                             [line for line in save.splitlines() if line.strip().startswith(setting)])
        self.assertIn("path: ~/.m2/repository", self.step(workflow, "Save Maven dependencies"))

    def test_security_failure_propagation_and_snapshot_dry_run_contract(self):
        workflow = self.workflow("dependency-check.yml")
        inventory = self.step(workflow, "Resolve backend dependencies including test scope")
        frontend = self.step(workflow, "Scan frontend lockfile")
        backend = self.step(workflow, "Scan resolved Maven dependencies")
        self.assertNotRegex(inventory, r"(?m)^\s+(?:if|continue-on-error):")
        self.assertIn("if: ${{ !cancelled() && steps.install-osv.outcome == 'success' }}", frontend)
        self.assertIn("if: ${{ !cancelled() && steps.install-osv.outcome == 'success' && "
                      "steps.maven-inventory.outcome == 'success' }}", backend)
        self.assertNotIn("continue-on-error:", frontend + backend)
        ci = self.workflow("ci.yml")
        self.assertIn("needs: [backend, frontend, dependency-security]\n    if: always()", ci)
        gate = textwrap.dedent(self.step(ci, "Check job results").split("        run: |\n", 1)[1])
        for result, expected in (("success", 0), ("failure", 1), ("skipped", 1)):
            command = gate.replace("${{ needs.dependency-security.result }}", result)
            command = re.sub(r"\$\{\{ needs\.(backend|frontend)\.result \}\}", "success", command)
            process = subprocess.run(["bash", "-c", command], capture_output=True, text=True)
            self.assertEqual(process.returncode, expected, process.stderr)
        submission = self.workflow("dependency-submit-maven.yml")
        self.assertIn("default: false", submission.split("permissions: {}", 1)[0])
        self.assertIn("maven_snapshot.py generate", self.step(submission, "Resolve Maven dependencies and validate snapshot"))
        self.assertIn("name: maven-snapshot-", self.step(submission, "Upload validated snapshot"))
        self.assertIn("needs: generate", submission.split("\n  publish:\n")[1])
        self.assertIn("github.event_name == 'push' && vars.MAVEN_DEPENDENCY_SUBMISSION_ENABLED == 'true'", submission)
        self.assertIn("github.event_name == 'workflow_dispatch' && inputs.publish == true", submission)


unittest.main(argv=[sys.argv[0]], verbosity=2)
PYTHON
