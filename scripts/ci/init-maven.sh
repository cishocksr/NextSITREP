#!/usr/bin/env bash
# CI only. A fresh Wrapper home is exported through GITHUB_ENV after success.
set +x
exec python3 -I -B - "$(dirname "$0")/../../backend" <<'PYTHON'
import os
from pathlib import Path
import re
import select
import shutil
import signal
import subprocess
import sys
import tempfile
import time


VERSION = "3.9.9"
URL = f"https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/{VERSION}/apache-maven-{VERSION}-bin.zip"
TOTAL_SECONDS = 90
ATTEMPT_SECONDS = 25
REAP_SECONDS = 1
BACKOFF = (2, 5)
TRANSIENT = {"http-408", "http-429", "http-500", "http-502", "http-503", "http-504",
             "download-timeout", "connection-reset", "temporary-dns"}

# The Wrapper's bare `mktemp -d` does not reliably honor TMPDIR. Create the
# download directory explicitly inside the fresh, private attempt instead.
DOWNLOAD_DIRECTORY = r'''#!/usr/bin/env bash
set +x
set -eu
[[ $# == 1 && $1 == -d && -d $F08_ATTEMPT && ! -L $F08_ATTEMPT ]] || exit 1
directory="$F08_ATTEMPT/download"
mkdir -m 700 -- "$directory"
printf '%s\n' "$directory"
'''

# The 3.3.4 only-script Wrapper invokes wget with precisely these arguments.
# curl gives us a machine-readable HTTP status and a distinct transport exit code.
# Only the Wrapper may verify/extract the resulting file. No redirects or .curlrc.
DOWNLOADER = r'''#!/usr/bin/env bash
set +x
set -eu
[[ $# == 4 && $1 == --quiet && $2 == "$F08_MAVEN_URL" && $3 == -O ]] || exit 1
destination=$4
directory=${destination%/*}
parent=${directory%/*}
# macOS can spell the same temporary directory under /var or /private/var.
# Accept that system alias only if it is the same directory as the attempt.
if [[ $parent == /var/* && /private$parent == "$F08_ATTEMPT" && $parent -ef $F08_ATTEMPT ]]; then
    parent=$F08_ATTEMPT
fi
# The private mktemp adapter creates a direct child of the attempt directory.
# Reject an existing file, even if it is a dangling symlink or a hard link.
if [[ ${destination##*/} != "${F08_MAVEN_URL##*/}" ||
      $parent != "$F08_ATTEMPT" ||
      ${directory##*/} == . || ${directory##*/} == .. ||
      -L $F08_ATTEMPT || ! -d $directory || -L $directory ||
      -e $destination || -L $destination ]]; then
    printf '%s\n' unsafe-download-destination > "$F08_ATTEMPT/download-outcome"
    exit 1
fi
curl_status=0
http=$("$F08_CURL" --disable --silent --show-error --fail --proto '=https' \
    --connect-timeout 8 --max-time 20 --output "$destination" --write-out '%{http_code}' \
    -- "$2" 2>"$F08_ATTEMPT/curl.log") || curl_status=$?
if [[ ! $http =~ ^[0-9]{3}$ ]]; then
    printf '%s\n' invalid-download-status > "$F08_ATTEMPT/download-outcome"
    exit 1
fi
case "$curl_status:$http" in
    0:200) exit 0 ;;
    0:[1-5][0-9][0-9]|22:[45][0-9][0-9]) outcome="http-$http" ;;
    28:*) outcome=download-timeout ;;
    35:*|51:*|58:*|59:*|60:*|77:*|82:*|83:*|90:*|91:*) outcome=tls-failure ;;
    *)
        outcome=unclassified-download
        if [[ $curl_status == 56 ]] && grep -Fq 'Connection reset by peer' "$F08_ATTEMPT/curl.log"; then
            outcome=connection-reset
        elif [[ $curl_status == 6 ]] && grep -Fq 'Temporary failure in name resolution' "$F08_ATTEMPT/curl.log"; then
            outcome=temporary-dns
        fi
        ;;
esac
printf '%s\n' "$outcome" > "$F08_ATTEMPT/download-outcome"
exit 1
'''

# This group leader reports the Wrapper status, then stays alive so its parent
# can kill the entire group before reaping the leader. The Wrapper cannot inherit
# the status pipe because subprocess.run closes nonstandard descriptors.
GROUP_LEADER = """
import os, signal, subprocess, sys
status = subprocess.run([sys.argv[2], "-B", "-ntp", "--version"]).returncode
os.write(int(sys.argv[1]), str(status).encode("ascii"))
while True:
    signal.pause()
"""


class BootstrapError(Exception):
    """A fixed diagnostic safe to log in Actions."""

    def __init__(self, message, stage="bootstrap"):
        super().__init__(message)
        self.stage = stage


def check_interruption(cancelled):
    if cancelled():
        raise BootstrapError("bootstrap interrupted", "supervision")


def run_wrapper(wrapper, env, log, deadline, cancelled):
    attempt_end = min(time.monotonic() + ATTEMPT_SECONDS, deadline - REAP_SECONDS)
    check_interruption(cancelled)
    if attempt_end <= time.monotonic():
        raise BootstrapError("bootstrap deadline exhausted", "supervision")
    with log.open("wb") as output:
        reader, writer = os.pipe()
        process = None
        try:
            process = subprocess.Popen(
                [sys.executable, "-I", "-B", "-c", GROUP_LEADER, str(writer), str(wrapper)],
                cwd=wrapper.parent, env=env, stdin=subprocess.DEVNULL, pass_fds=(writer,),
                stdout=output, stderr=subprocess.STDOUT, start_new_session=True,
            )
            os.close(writer)
            writer = None
            while True:
                check_interruption(cancelled)
                remaining = attempt_end - time.monotonic()
                if remaining <= 0:
                    raise BootstrapError("Wrapper attempt timed out", "supervision")
                if select.select([reader], [], [], min(0.05, remaining))[0]:
                    check_interruption(cancelled)
                    result = os.read(reader, 16)
                    if not re.fullmatch(rb"-?[0-9]{1,3}", result):
                        raise BootstrapError("Wrapper status unavailable", "supervision")
                    return int(result)
        finally:
            os.close(reader)
            if writer is not None:
                os.close(writer)
            if process is not None:
                # No poll()/wait() before signaling. Even if the leader exited
                # unexpectedly, its unreaped PID cannot be recycled by the OS.
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                try:
                    process.wait(timeout=max(0, min(REAP_SECONDS, deadline - time.monotonic())))
                except subprocess.TimeoutExpired:
                    raise BootstrapError("Wrapper process group did not reap within budget", "supervision") from None


def failure_reason(attempt, log, exit_code):
    if b"Failed to validate Maven distribution SHA-256" in log:
        return "checksum mismatch", "checksum"
    if any(message in log for message in (b"failed to unzip", b"Could not find Maven distribution directory")):
        return "distribution extraction failed", "extraction"
    outcome = attempt / "download-outcome"
    if exit_code == 1 and outcome.is_file():
        reason = outcome.read_bytes().decode("ascii", errors="replace").strip()
        if reason in TRANSIENT or reason in {
            "tls-failure", "unclassified-download", "unsafe-download-destination", "invalid-download-status",
        }:
            return reason, "download"
        if re.fullmatch(r"http-[1-5][0-9]{2}", reason):
            return reason, "download"
    return "unclassified Wrapper failure", "unknown"


def wrapper_properties(path):
    raw = path.read_bytes()
    properties = {}
    allowed = {"wrapperVersion", "distributionType", "distributionUrl", "distributionSha256Sum"}
    # Match the shell Wrapper's line handling without accepting ambiguous keys
    # or a final property that its read loop would silently skip.
    if not raw.endswith(b"\n"):
        raise BootstrapError("unterminated Maven Wrapper properties", "configuration")
    for line in raw.decode("ascii").split("\n"):
        if not line or line.startswith("#"):
            continue
        key, separator, value = line.partition("=")
        if not separator or key not in allowed or key in properties:
            raise BootstrapError("duplicate or unexpected Maven Wrapper property", "configuration")
        properties[key] = value
    return properties


def log_attempt(index, deadline, stage, decision, reason):
    remaining = max(0, deadline - time.monotonic())
    elapsed = TOTAL_SECONDS - remaining
    print(f"Maven Wrapper bootstrap attempt {index + 1}/3: elapsed={elapsed:.1f}s "
          f"remaining={remaining:.1f}s stage={stage} decision={decision} reason={reason}", flush=True)


def bootstrap(backend, runner_temp, github_env, deadline, cancelled=lambda: False):
    wrapper = backend / "mvnw"
    curl = shutil.which("curl")
    if not (curl and os.access(wrapper, os.X_OK)
            and os.access(Path(os.environ["JAVA_HOME"], "bin/java"), os.X_OK)
            and all(shutil.which(tool) for tool in ("bash", "grep", "mkdir", "unzip"))
            and (shutil.which("sha256sum") or shutil.which("shasum"))):
        raise BootstrapError("missing bootstrap prerequisite")
    properties = wrapper_properties(backend / ".mvn/wrapper/maven-wrapper.properties")
    if (properties.get("wrapperVersion") != "3.3.4" or properties.get("distributionType") != "only-script"
            or properties.get("distributionUrl") != URL
            or not re.fullmatch(r"[0-9a-f]{64}", properties.get("distributionSha256Sum", ""))):
        raise BootstrapError("unexpected or unverified Maven Wrapper configuration", "configuration")

    root = Path(tempfile.mkdtemp(prefix="nextsitrep-maven-", dir=runner_temp))
    keep_home = False
    try:
        if "\n" in str(root) or "\r" in str(root):
            raise BootstrapError("invalid Wrapper home path")
        bin_dir = root / "bin"
        bin_dir.mkdir()
        for name, script in (("mktemp", DOWNLOAD_DIRECTORY), ("wget", DOWNLOADER)):
            adapter = bin_dir / name
            adapter.write_text(script, encoding="utf-8")
            adapter.chmod(0o700)
        env = os.environ.copy()
        for key in ("MVNW_VERBOSE", "MVNW_REPOURL", "MVNW_USERNAME", "MVNW_PASSWORD"):
            env.pop(key, None)
        env.update(PATH=f"{bin_dir}{os.pathsep}{env['PATH']}", LC_ALL="C",
                   F08_CURL=curl, F08_MAVEN_URL=URL)

        for index in range(len(BACKOFF) + 1):
            check_interruption(cancelled)
            if deadline - time.monotonic() < ATTEMPT_SECONDS + REAP_SECONDS:
                raise BootstrapError("insufficient time for another Wrapper attempt", "supervision")
            with tempfile.TemporaryDirectory(prefix="attempt-", dir=root) as directory:
                attempt = Path(directory)
                log = attempt / "wrapper.log"
                env.update(MAVEN_USER_HOME=str(attempt / "home"), TMPDIR=str(attempt), F08_ATTEMPT=str(attempt))
                try:
                    exit_code = run_wrapper(wrapper, env, log, deadline, cancelled)
                    output = log.read_bytes()
                    if exit_code == 0:
                        plain = re.sub(rb"\x1b\[[0-9;]*m", b"", output)
                        if not re.search(rb"(?m)^Apache Maven 3\.9\.9(?:[ (\r]|$)", plain):
                            raise BootstrapError("unexpected Maven version", "version")
                        (attempt / "home").rename(root / "home")
                        log_attempt(index, deadline, "version", "success", f"verified Apache Maven {VERSION}")
                        break
                    reason, stage = failure_reason(attempt, output, exit_code)
                except BootstrapError as error:
                    log_attempt(index, deadline, error.stage, "terminal", error)
                    raise
            if reason not in TRANSIENT:
                terminal = reason
            elif index == len(BACKOFF):
                terminal = f"retry budget exhausted ({reason})"
            elif deadline - time.monotonic() < BACKOFF[index] + ATTEMPT_SECONDS + REAP_SECONDS:
                terminal = f"insufficient time for another Wrapper attempt ({reason})"
            else:
                delay = BACKOFF[index]
                log_attempt(index, deadline, stage, f"retry in {delay}s", reason)
                time.sleep(delay)
                continue
            log_attempt(index, deadline, stage, "terminal", terminal)
            raise BootstrapError(terminal, stage)

        shutil.rmtree(bin_dir)
        check_interruption(cancelled)
        if time.monotonic() >= deadline:
            raise BootstrapError("bootstrap deadline exhausted")
        with github_env.open("a", encoding="utf-8") as env_file:
            env_file.write(f"MAVEN_USER_HOME={root / 'home'}\n")
        keep_home = True
        print(f"Maven Wrapper bootstrap verified Apache Maven {VERSION}", flush=True)
    finally:
        if not keep_home:
            shutil.rmtree(root)


def main():
    deadline = time.monotonic() + TOTAL_SECONDS
    stopping = False

    def interrupted(_signal, _frame):
        nonlocal stopping
        stopping = True

    previous = {sig: signal.signal(sig, interrupted) for sig in (signal.SIGHUP, signal.SIGINT, signal.SIGTERM)}
    try:
        bootstrap(Path(sys.argv[1]).resolve(), Path(os.environ["RUNNER_TEMP"]).resolve(),
                  Path(os.environ["GITHUB_ENV"]), deadline, lambda: stopping)
    except BootstrapError as error:
        print(f"Maven Wrapper bootstrap failed: {error}", file=sys.stderr)
        return 1
    except Exception:
        print("Maven Wrapper bootstrap failed: prerequisite, process, or filesystem error", file=sys.stderr)
        return 1
    finally:
        for sig, handler in previous.items():
            signal.signal(sig, handler)
    return 0


if __name__ == "__main__":
    sys.exit(main())
PYTHON
