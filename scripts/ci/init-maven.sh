#!/usr/bin/env bash
# CI only. A fresh Wrapper home is exported through GITHUB_ENV after success.
set +x
exec python3 -I -B - "$(dirname "$0")/../../backend" "$@" <<'PYTHON'
import os
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
import errno
from pathlib import Path
import random
import re
import select
import shutil
import signal
import subprocess
import stat
import sys
import tempfile
import time


VERSION = "3.9.9"
URL = f"https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/{VERSION}/apache-maven-{VERSION}-bin.zip"
ARCHIVE_PATH = Path("nextsitrep-maven-archive") / URL.rsplit("/", 1)[-1]
OPTIONAL_STORAGE_ERRORS = (errno.EACCES, errno.EPERM, errno.ENOSPC, errno.EDQUOT, errno.EROFS)
TOTAL_SECONDS = 90
ATTEMPT_SECONDS = 25
REAP_SECONDS = 1
BACKOFF = (2, 5)
RATE_LIMIT_BACKOFF = ((8, 10), (16, 20))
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
# The Wrapper independently verifies the ZIP before extracting it. No redirects or .curlrc.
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
if [[ ${F08_READ_ARCHIVE:-false} == true ]]; then
    cache_status=0
    "$F08_PYTHON" -I -B "$F08_ARCHIVE_TOOL" "$F08_RUNNER_TEMP" "$F08_SHA256" \
        "$F08_CACHE_ARCHIVE" "$F08_ATTEMPT/${directory##*/}/${destination##*/}" || cache_status=$?
    case "$cache_status" in
        0) printf '%s\n' verified-cache > "$F08_ATTEMPT/archive-source"; exit 0 ;;
        2) printf '%s\n' invalid-cache > "$F08_ATTEMPT/archive-source" ;;
        *) printf '%s\n' unsafe-cache-destination > "$F08_ATTEMPT/download-outcome"; exit 1 ;;
    esac
fi
curl_status=0
http=$(umask 077; "$F08_CURL" --disable --silent --show-error --fail --proto '=https' \
    --suppress-connect-headers --dump-header "$F08_ATTEMPT/response-headers" \
    --connect-timeout 8 --max-time 20 --output "$destination" --write-out '%{http_code}' \
    -- "$2" 2>"$F08_ATTEMPT/curl.log") || curl_status=$?
if [[ ! $http =~ ^[0-9]{3}$ ]]; then
    printf '%s\n' invalid-download-status > "$F08_ATTEMPT/download-outcome"
    exit 1
fi
case "$curl_status:$http" in
    0:200)
        if [[ ${F08_STAGE_ARCHIVE:-false} == true ]]; then
            cache_status=0
            "$F08_PYTHON" -I -B "$F08_ARCHIVE_TOOL" --stage "$F08_RUNNER_TEMP" "$F08_SHA256" \
                "$F08_ATTEMPT/${directory##*/}/${destination##*/}" "$F08_ATTEMPT/verified.zip" || cache_status=$?
            # On a digest mismatch let the Wrapper report its terminal checksum failure.
            if [[ $cache_status != 0 && $cache_status != 2 && $cache_status != 4 ]]; then
                printf '%s\n' unsafe-cache-destination > "$F08_ATTEMPT/download-outcome"
                exit 1
            fi
        fi
        exit 0 ;;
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

# Run archive I/O inside the supervised process group during bootstrap. The
# same implementation revalidates the staged file immediately before save.
ARCHIVE_TOOL = f"OPTIONAL_STORAGE_ERRORS = {OPTIONAL_STORAGE_ERRORS!r}\n" + r'''
from contextlib import contextmanager
import hashlib
import os
from pathlib import Path
import stat
import sys


MAX_ZIP_BYTES = 32 * 1024 * 1024  # The pinned Maven 3.9.9 ZIP is under 10 MiB.
DIRECTORY = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
FILE = os.O_NOFOLLOW | os.O_NONBLOCK


class InvalidSource(Exception):
    pass


class ChecksumMismatch(InvalidSource):
    pass


class UnsafeCleanup(Exception):
    pass


class OptionalStagingError(Exception):
    pass


@contextmanager
def parent_fd(root, path):
    parts = path.relative_to(root).parts
    if not parts or ".." in parts:
        raise ValueError("unsafe archive path")
    fd = os.open(root, DIRECTORY)
    try:
        for part in parts[:-1]:
            child = os.open(part, DIRECTORY, dir_fd=fd)
            os.close(fd)
            fd = child
        yield fd, parts[-1]
    finally:
        os.close(fd)


@contextmanager
def source_stream(root, source):
    try:
        with parent_fd(root, source) as (directory, name):
            fd = os.open(name, os.O_RDONLY | FILE, dir_fd=directory)
    except (OSError, ValueError) as error:
        raise InvalidSource from error
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > MAX_ZIP_BYTES:
            raise InvalidSource
        with os.fdopen(fd, "rb", closefd=False) as stream:
            yield stream
    finally:
        os.close(fd)


def verify(stream, expected, output=None):
    digest = hashlib.sha256()
    total = 0
    while True:
        try:
            block = stream.read(128 * 1024)
        except OSError as error:
            raise InvalidSource from error
        if not block:
            break
        total += len(block)
        if total > MAX_ZIP_BYTES:
            raise InvalidSource
        if output is not None:
            output.write(block)
        digest.update(block)
    if digest.hexdigest() != expected:
        raise ChecksumMismatch


def copy_verified(root, source, destination, expected, staging):
    if destination is None:
        with source_stream(root, source) as stream:
            verify(stream, expected)
        return
    # Open the output relative to the exact validated directory descriptor.
    # Only remove an output created by this invocation.
    with parent_fd(root, destination) as (directory, name):
        created = False
        try:
            with source_stream(root, source) as stream:
                try:
                    fd = os.open(name, os.O_WRONLY | os.O_CREAT | os.O_EXCL | FILE, 0o600, dir_fd=directory)
                    created = True
                    with os.fdopen(fd, "wb") as output:
                        verify(stream, expected, output)
                except OSError as error:
                    if staging and error.errno in OPTIONAL_STORAGE_ERRORS:
                        raise OptionalStagingError from error
                    raise
        except (InvalidSource, OptionalStagingError, OSError, ValueError):
            if created:
                try:
                    os.unlink(name, dir_fd=directory)
                except OSError as error:
                    raise UnsafeCleanup from error
            raise


if __name__ == "__main__":
    staging = sys.argv[1] == "--stage"
    root, expected, source, *target = sys.argv[2 if staging else 1:]
    try:
        copy_verified(Path(root), Path(source), Path(target[0]) if target else None, expected, staging)
    except ChecksumMismatch:
        sys.exit(2)
    except InvalidSource:
        sys.exit(3 if staging else 2)
    except OptionalStagingError:
        sys.exit(4)
    except (UnsafeCleanup, OSError, ValueError):
        sys.exit(3)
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


def http_date(value, now):
    # HTTP-date accepts IMF-fixdate and the two obsolete HTTP date formats.
    if not re.fullmatch(
        rb"(?:[A-Z][a-z]{2}, [0-9]{2} [A-Z][a-z]{2} [0-9]{4} [0-9:]{8} GMT"
        rb"|[A-Z][a-z]+, [0-9]{2}-[A-Z][a-z]{2}-[0-9]{2} [0-9:]{8} GMT"
        rb"|[A-Z][a-z]{2} [A-Z][a-z]{2} (?: [0-9]|[0-9]{2}) [0-9:]{8} [0-9]{4})",
        value,
    ):
        return None
    try:
        text = value.decode("ascii")
        obsolete = re.search(r"-([0-9]{2}) ", text)
        if obsolete:
            reference = datetime.fromtimestamp(now, timezone.utc)
            limit = reference.replace(year=reference.year + 50, day=min(reference.day, 28)) \
                if reference.month == 2 and reference.day == 29 else reference.replace(year=reference.year + 50)
            year = limit.year // 100 * 100 + int(obsolete[1])
            if year > limit.year:
                year -= 100
            text = text[:obsolete.start(1)] + str(year) + text[obsolete.end(1):]
            parsed = parsedate_to_datetime(text).replace(tzinfo=timezone.utc)
            if parsed > limit:
                parsed = parsed.replace(year=year - 100)
        else:
            parsed = parsedate_to_datetime(text).replace(tzinfo=timezone.utc)
        return parsed.timestamp()
    except (ValueError, OverflowError, OSError):
        return None


def retry_after(attempt, now):
    headers = attempt / "response-headers"
    if not headers.exists():
        return None
    with headers.open("rb") as stream:
        data = stream.read(128 * 1024 + 1)
    if len(data) > 128 * 1024:
        raise BootstrapError("oversized rate-limit headers", "download")
    blocks = re.split(rb"\r?\n\r?\n", data)
    responses = [block for block in blocks if block.startswith(b"HTTP/")]
    if not responses or not re.match(rb"HTTP/[0-9.]+ 429(?:[ \r\n]|$)", responses[-1]):
        return None
    fields = {}
    name = None
    for line in responses[-1].splitlines()[1:]:
        if line.startswith((b" ", b"\t")) and name in fields:
            fields[name][-1] += b" " + line.strip(b" \t")
            continue
        name, _, value = line.partition(b":")
        name = name.lower()
        if name in {b"retry-after", b"date"}:
            fields.setdefault(name, []).append(value.strip(b" \t"))
    values = fields.get(b"retry-after", [])
    if len(values) > 1:
        raise BootstrapError("ambiguous Retry-After", "download")
    if not values:
        return None
    value = values[0]
    if re.fullmatch(rb"[0-9]+", value):
        digits = value.lstrip(b"0") or b"0"
        return int(digits) if len(digits) <= 2 else float("inf")
    target = http_date(value, now)
    if target is None:
        # A weekday comma is followed by the day and month in both date forms
        # that use commas. Other commas can separate coalesced field values.
        parts = re.split(rb",(?![ \t]*[0-9]{2}[ -][A-Z][a-z]{2}[ -])", value)
        if len(parts) > 1 and any(
            re.fullmatch(rb"[0-9]+", part) or http_date(part, now) is not None
            for item in parts if (part := item.strip(b" \t"))
        ):
            raise BootstrapError("ambiguous Retry-After", "download")
        return None
    return max([0, target - now] + [
        target - date for value in fields.get(b"date", [])
        if (date := http_date(value, now)) is not None
    ])


def wait_for_retry(delay, cancelled):
    wake = time.monotonic() + delay
    while True:
        check_interruption(cancelled)
        remaining = wake - time.monotonic()
        if remaining <= 0:
            return
        time.sleep(min(0.05, remaining))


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
            "unsafe-cache-destination",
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


def pinned_checksum(backend):
    properties = wrapper_properties(backend / ".mvn/wrapper/maven-wrapper.properties")
    checksum = properties.get("distributionSha256Sum", "")
    if (properties.get("wrapperVersion") != "3.3.4" or properties.get("distributionType") != "only-script"
            or properties.get("distributionUrl") != URL or not re.fullmatch(r"[0-9a-f]{64}", checksum)):
        raise BootstrapError("unexpected or unverified Maven Wrapper configuration", "configuration")
    return checksum


def log_attempt(index, deadline, stage, decision, reason):
    remaining = max(0, deadline - time.monotonic())
    elapsed = TOTAL_SECONDS - remaining
    print(f"Maven Wrapper bootstrap attempt {index + 1}/3: elapsed={elapsed:.1f}s "
          f"remaining={remaining:.1f}s stage={stage} decision={decision} reason={reason}", flush=True)


def stage_verified_archive(source, destination):
    try:
        try:
            info = source.lstat()
        except FileNotFoundError:
            info = None  # The adapter skipped the optional copy.
        if info is not None:
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
                raise BootstrapError("unsafe cache staging source", "download")
            source.rename(destination)
            return True
    except OSError as error:
        if error.errno not in OPTIONAL_STORAGE_ERRORS + (errno.EXDEV,):
            raise
    print("Could not stage Maven distribution ZIP. Skipping cache save.", flush=True)
    return False


def publish_staged_archive(candidate, archive):
    try:
        archive.parent.mkdir(mode=0o700)
    except FileExistsError:
        # Leave an existing cache tree alone, even after a partial restore.
        print("Maven distribution cache staging path already exists. Skipping save.", flush=True)
        return
    except OSError as error:
        if error.errno not in OPTIONAL_STORAGE_ERRORS:
            raise
        print("Could not create Maven distribution cache directory. Skipping save.", flush=True)
        return

    try:
        directory = os.open(archive.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            try:
                os.stat(archive.name, dir_fd=directory, follow_symlinks=False)
            except FileNotFoundError:
                pass
            else:
                raise BootstrapError("unexpected Maven cache destination", "download")
            os.rename(candidate, archive.name, dst_dir_fd=directory)
        finally:
            os.close(directory)
    except OSError as error:
        if error.errno not in OPTIONAL_STORAGE_ERRORS + (errno.EXDEV,):
            raise
        print("Could not move verified Maven distribution ZIP. Skipping cache save.", flush=True)
        return

    # A write can fail after appending bytes. Keep the complete verified ZIP
    # available even when the output cannot be confirmed.
    try:
        output = os.open(os.environ["GITHUB_OUTPUT"], os.O_WRONLY | os.O_APPEND | os.O_NOFOLLOW | os.O_NONBLOCK)
        try:
            info = os.fstat(output)
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
                raise BootstrapError("unsafe Maven cache output file", "download")
            ready = b"archive-ready=true\n"
            if os.write(output, ready) == len(ready):
                return
        finally:
            os.close(output)
    except (KeyError, FileNotFoundError):
        pass  # The optional output channel is unavailable.
    except OSError as error:
        if error.errno not in OPTIONAL_STORAGE_ERRORS:
            raise
    print("Could not confirm Maven archive-ready output.", flush=True)


def bootstrap(backend, runner_temp, github_env, deadline, cancelled=lambda: False):
    wrapper = backend / "mvnw"
    curl = shutil.which("curl")
    if not (curl and os.access(wrapper, os.X_OK)
            and os.access(Path(os.environ["JAVA_HOME"], "bin/java"), os.X_OK)
            and all(shutil.which(tool) for tool in ("bash", "grep", "mkdir", "unzip"))
            and (shutil.which("sha256sum") or shutil.which("shasum"))):
        raise BootstrapError("missing bootstrap prerequisite")
    checksum = pinned_checksum(backend)
    cache_archive = runner_temp / ARCHIVE_PATH
    stage_archive = (os.environ.get("F08_CACHE_STAGE") == "true"
                     and os.environ.get("F08_CACHE_HIT") != "true")

    root = Path(tempfile.mkdtemp(prefix="nextsitrep-maven-", dir=runner_temp))
    keep_home = False
    staged = False
    try:
        if "\n" in str(root) or "\r" in str(root):
            raise BootstrapError("invalid Wrapper home path")
        bin_dir = root / "bin"
        bin_dir.mkdir()
        for name, script in (("mktemp", DOWNLOAD_DIRECTORY), ("wget", DOWNLOADER)):
            adapter = bin_dir / name
            adapter.write_text(script, encoding="utf-8")
            adapter.chmod(0o700)
        archive_tool = bin_dir / "archive.py"
        archive_tool.write_text(ARCHIVE_TOOL, encoding="utf-8")
        env = os.environ.copy()
        for key in ("MVNW_VERBOSE", "MVNW_REPOURL", "MVNW_USERNAME", "MVNW_PASSWORD"):
            env.pop(key, None)
        env.update(PATH=f"{bin_dir}{os.pathsep}{env['PATH']}", LC_ALL="C",
                   F08_CURL=curl, F08_MAVEN_URL=URL, F08_PYTHON=sys.executable,
                   F08_RUNNER_TEMP=str(runner_temp), F08_ARCHIVE_TOOL=str(archive_tool),
                   F08_CACHE_ARCHIVE=str(cache_archive), F08_SHA256=checksum,
                   F08_READ_ARCHIVE="true" if os.environ.get("F08_CACHE_HIT") == "true" else "false",
                   F08_STAGE_ARCHIVE="true" if stage_archive else "false")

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
                    source = attempt / "archive-source"
                    archive_source = source.read_text(encoding="ascii").strip() if source.is_file() else ""
                    if archive_source == "invalid-cache":
                        print("Maven distribution cache rejected. Using pinned HTTPS download.", flush=True)
                        env["F08_READ_ARCHIVE"] = "false"
                    if exit_code == 0:
                        plain = re.sub(rb"\x1b\[[0-9;]*m", b"", output)
                        if not re.search(rb"(?m)^Apache Maven 3\.9\.9(?:[ (\r]|$)", plain):
                            raise BootstrapError("unexpected Maven version", "version")
                        (attempt / "home").rename(root / "home")
                        if archive_source == "verified-cache":
                            print("Maven distribution source=verified-cache external-downloads=0", flush=True)
                        if stage_archive:
                            staged = stage_verified_archive(attempt / "verified.zip", root / "verified.zip")
                        log_attempt(index, deadline, "version", "success", f"verified Apache Maven {VERSION}")
                        break
                    reason, stage = failure_reason(attempt, output, exit_code)
                    delay = BACKOFF[min(index, len(BACKOFF) - 1)]
                    if reason == "http-429" and index < len(BACKOFF):
                        requested = retry_after(attempt, time.time())
                        low, high = RATE_LIMIT_BACKOFF[index]
                        delay = random.uniform(low, high) if requested is None else max(low, requested)
                except BootstrapError as error:
                    log_attempt(index, deadline, error.stage, "terminal", error)
                    raise
            if reason not in TRANSIENT:
                terminal = reason
            elif index == len(BACKOFF):
                terminal = f"retry budget exhausted ({reason})"
            elif deadline - time.monotonic() < delay + ATTEMPT_SECONDS + REAP_SECONDS:
                terminal = f"insufficient time for another Wrapper attempt ({reason})"
            else:
                log_attempt(index, deadline, stage, f"retry in {delay:g}s", reason)
                try:
                    wait_for_retry(delay, cancelled)
                except BootstrapError as error:
                    log_attempt(index, deadline, error.stage, "terminal", error)
                    raise
                continue
            log_attempt(index, deadline, stage, "terminal", terminal)
            raise BootstrapError(terminal, stage)

        shutil.rmtree(bin_dir)
        check_interruption(cancelled)
        if time.monotonic() >= deadline:
            raise BootstrapError("bootstrap deadline exhausted")
        candidate = root / "verified.zip"
        if staged:
            try:
                publish_staged_archive(candidate, cache_archive)
            finally:
                candidate.unlink(missing_ok=True)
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
        backend = Path(sys.argv[1]).resolve()
        runner_temp = Path(os.environ["RUNNER_TEMP"]).resolve()
        if sys.argv[2:] == ["--verify-cache"]:
            result = subprocess.run(
                [sys.executable, "-I", "-B", "-c", ARCHIVE_TOOL, str(runner_temp),
                 pinned_checksum(backend), str(runner_temp / ARCHIVE_PATH)],
                capture_output=True, timeout=ATTEMPT_SECONDS,
            )
            if result.returncode:
                raise BootstrapError("staged Maven archive failed verification", "download")
        else:
            bootstrap(backend, runner_temp, Path(os.environ["GITHUB_ENV"]), deadline, lambda: stopping)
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
