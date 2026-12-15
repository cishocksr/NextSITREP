#!/usr/bin/env bash
set +x
exec python3 -I -B - "$(dirname "$0")/../.." <<'PYTHON'
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import select
import shutil
import signal
import subprocess
import sys
import tempfile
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
record = pathlib.Path(os.environ["TEST_CALLS"])
homes = json.loads(record.read_text()) if record.exists() else []
if homes:
    assert not pathlib.Path(homes[-1]).exists(), "previous attempt home survived"
case = json.loads(os.environ["TEST_RESPONSES"])[len(homes)]
homes.append(os.environ["MAVEN_USER_HOME"])
record.write_text(json.dumps(homes))
status, code, detail = case
if status == "200":
    shutil.copyfile(os.environ["TEST_ARCHIVE"], args[args.index("--output") + 1])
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
            "TEST_CALLS": str(self.calls),
            "TEST_ARCHIVE": str(self.archive),
            "TEST_SECRET": SECRET,
        }
        self.clock = types.SimpleNamespace(monotonic=time.monotonic, sleep=Mock())
        self.make_archive()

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
                patch.object(sys, "argv", [str(HELPER), str(self.backend)]), \
                contextlib.redirect_stdout(io.StringIO()) as stdout, contextlib.redirect_stderr(io.StringIO()) as stderr:
            exit_code = controller.main()
        self.assertEqual([signal.getsignal(sig) for sig in signals], previous_handlers)
        logs = stdout.getvalue() + stderr.getvalue()
        self.assertNotIn(SECRET, logs)
        if exit_code:
            self.assertEqual(self.github_env.read_text(), "")
            self.assertEqual(list(self.runner.iterdir()), [])
        self.assertEqual((self.home / ".m2/repository/sentinel").read_text(), "library")
        self.assertEqual((self.home / ".m2/settings.xml").read_text(), "<settings/>")
        return exit_code, logs

    def assert_attempts(self, count, delays):
        homes = json.loads(self.calls.read_text()) if self.calls.exists() else []
        self.assertEqual(len(homes), count)
        self.assertEqual(len(set(homes)), count)
        self.assertTrue(all(not Path(home).exists() for home in homes))
        self.assertEqual([call.args[0] for call in self.clock.sleep.call_args_list], delays)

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
        cases = [(str(code), 22, "", f"http-{code}") for code in (408, 429, 500, 502, 503, 504)]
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
        self.clock.sleep.reset_mock()
        for path in self.runner.iterdir():
            shutil.rmtree(path)

    def test_multiple_transient_failures(self):
        status, logs = self.run_bootstrap([("503", 22, ""), ("000", 56, "Connection reset by peer"), ("200", 0, "")])
        self.assertEqual(status, 0)
        self.assertIn("decision=retry in 5s reason=connection-reset", logs)
        self.assert_attempts(3, [2, 5])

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
        self.clock.sleep.assert_not_called()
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


unittest.main(argv=[sys.argv[0]], verbosity=2)
PYTHON
