"""Convert a resolved Maven project tree and publish a verified GitHub snapshot."""

import argparse
from contextlib import closing
from datetime import datetime, timezone
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import sys
from urllib.parse import parse_qsl, quote, unquote


REPOSITORY = "cishocksr/NextSITREP"
REF = "refs/heads/main"
MANIFEST = "backend/pom.xml"
CORRELATOR = "nextsitrep-maven-main"
DETECTOR = {
    "name": "NextSITREP Maven dependency tree",
    "version": "1.0.0",
    "url": f"https://github.com/{REPOSITORY}",
}
SCOPES = {
    "compile": "runtime",
    "runtime": "runtime",
    "test": "development",
    # These can be supplied by the JDK, container, or host rather than bundled.
    "provided": "runtime",
    "system": "runtime",
}
COMPONENT = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_.-]*")
VERSION = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.+~-]*")
PURL = re.compile(r"pkg:maven/([^/]+)/([^/@]+)@([^?#]+)(?:\?([^#]+))?")


class SnapshotError(ValueError):
    """An application-defined diagnostic safe to print."""


def decode_json(data):
    def unique_object(pairs):
        result = dict(pairs)
        if len(result) != len(pairs):
            raise SnapshotError("Duplicate JSON key")
        return result

    return json.loads(data, object_pairs_hook=unique_object)


def package_url(group, artifact, version, kind, classifier=""):
    for part in (group, artifact, kind):
        if not isinstance(part, str) or not COMPONENT.fullmatch(part):
            raise SnapshotError("Invalid Maven coordinate component")
    if not isinstance(classifier, str) or (classifier and not COMPONENT.fullmatch(classifier)):
        raise SnapshotError("Invalid Maven classifier")
    if (
        not isinstance(version, str)
        or not VERSION.fullmatch(version)
        or version.upper() in {"LATEST", "RELEASE"}
        or version.upper().endswith("-SNAPSHOT")
    ):
        raise SnapshotError("Expected an exact Maven release version")
    qualifiers = []
    if classifier:
        qualifiers.append(f"classifier={classifier}")
    if kind != "jar":
        qualifiers.append(f"type={kind}")
    purl = f"pkg:maven/{group}/{artifact}@{quote(version, safe='')}"
    return purl + ("?" + "&".join(qualifiers) if qualifiers else "")


def package_identity(purl):
    match = PURL.fullmatch(purl)
    if not match:
        raise SnapshotError("Invalid Maven package URL")
    group, artifact, version, query = match.groups()
    qualifiers = dict(parse_qsl(query, strict_parsing=True)) if query else {}
    identity = (
        group, artifact, unquote(version), qualifiers.get("type", "jar"), qualifiers.get("classifier", "")
    )
    if purl != package_url(*identity):
        raise SnapshotError("Noncanonical Maven package URL")
    return identity


def resolved_dependencies(tree):
    if not isinstance(tree, dict) or (tree.get("groupId"), tree.get("artifactId")) != (
        "com.veteransconnect", "backend"
    ):
        raise SnapshotError("Expected the NextSITREP backend Maven tree")
    resolved = {}

    def visit(node, parent=None):
        if not isinstance(node, dict):
            raise SnapshotError("Invalid Maven tree node")
        children = node.get("children", [])
        if not isinstance(children, list):
            raise SnapshotError("Invalid Maven tree children")
        for child in children:
            if not isinstance(child, dict) or child.get("scope") not in SCOPES:
                raise SnapshotError("Invalid resolved Maven dependency scope")
            purl = package_url(
                child.get("groupId"), child.get("artifactId"), child.get("version"),
                child.get("type"), child.get("classifier", ""),
            )
            scope = SCOPES[child["scope"]]
            entry = resolved.setdefault(purl, {
                "package_url": purl,
                "relationship": "indirect",
                "scope": scope,
                "dependencies": set(),
            })
            if parent is None:
                entry["relationship"] = "direct"
            else:
                resolved[parent]["dependencies"].add(purl)
            if scope == "runtime":
                entry["scope"] = scope
            visit(child, purl)

    visit(tree)
    for entry in resolved.values():
        entry["dependencies"] = sorted(entry["dependencies"])
    return resolved


def snapshot_context(environ):
    repo, ref, sha = (environ[key] for key in ("GITHUB_REPOSITORY", "GITHUB_REF", "GITHUB_SHA"))
    run, attempt = (environ[key] for key in ("GITHUB_RUN_ID", "GITHUB_RUN_ATTEMPT"))
    if (
        repo != REPOSITORY
        or ref != REF
        or environ["GITHUB_EVENT_NAME"] not in {"push", "workflow_dispatch"}
        or not re.fullmatch(r"[0-9a-f]{40}", sha)
        or not all(re.fullmatch(r"[1-9][0-9]*", value) for value in (run, attempt))
    ):
        raise SnapshotError("Unexpected repository, ref, event, commit, or run")
    return {
        "version": 0,
        "sha": sha,
        "ref": ref,
        "job": {"id": f"{run}-{attempt}", "correlator": CORRELATOR},
        "detector": DETECTOR,
        "metadata": {"repository": repo},
    }


def build_snapshot(tree, context):
    snapshot = {
        **context,
        "scanned": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "manifests": {
            MANIFEST: {
                "name": MANIFEST,
                "file": {"source_location": MANIFEST},
                "resolved": resolved_dependencies(tree),
            }
        },
    }
    validate_snapshot(snapshot, context)
    validate_completeness(snapshot, tree)
    return snapshot


def validate_completeness(snapshot, tree):
    # Generation alone uses the existing OSV converter. The publisher checks out only this file.
    from maven_inventory import inventory

    resolved = snapshot["manifests"][MANIFEST]["resolved"]
    entries = {package_identity(purl): entry for purl, entry in resolved.items()}
    expected_gavs = {
        (item["package"]["name"], item["package"]["version"])
        for item in inventory(tree)["results"][0]["packages"]
    }
    if {(f"{g}:{a}", v) for g, a, v, _, _ in entries} != expected_gavs:
        raise SnapshotError("Snapshot differs from the OSV Maven coordinate inventory")

    # The OSV inventory drops hierarchy, types and classifiers. Independently walk
    # raw occurrences and compare their decoded identities, root edges and scopes.
    pending = [(None, child) for child in tree["children"]]
    occurrences = []
    while pending:
        parent, node = pending.pop()
        identity = (node["groupId"], node["artifactId"], node["version"], node["type"], node.get("classifier", ""))
        occurrences.append((parent, identity, node["scope"]))
        pending.extend((identity, child) for child in node.get("children", []))

    expected_edges = {identity: set() for _, identity, _ in occurrences}
    if entries.keys() != expected_edges.keys():
        raise SnapshotError("Snapshot differs from Maven artifact types or classifiers")
    direct = {identity for parent, identity, _ in occurrences if parent is None}
    runtime = {identity for _, identity, scope in occurrences if scope != "test"}
    for parent, identity, _ in occurrences:
        if parent is not None:
            expected_edges[parent].add(identity)
    for identity, entry in entries.items():
        if entry["relationship"] != ("direct" if identity in direct else "indirect"):
            raise SnapshotError("Snapshot relationship differs from the Maven tree")
        if entry["scope"] != ("runtime" if identity in runtime else "development"):
            raise SnapshotError("Snapshot scope differs from the Maven tree")
        if {package_identity(child) for child in entry["dependencies"]} != expected_edges[identity]:
            raise SnapshotError("Snapshot edges differ from the Maven tree")


def validate_snapshot(snapshot, context):
    if (
        not isinstance(snapshot, dict)
        or set(snapshot) != {*context, "scanned", "manifests"}
        or any(snapshot[key] != value for key, value in context.items())
        or type(snapshot["version"]) is not int
    ):
        raise SnapshotError("Snapshot does not match the trusted repository, commit, ref, or run")
    datetime.strptime(snapshot["scanned"], "%Y-%m-%dT%H:%M:%SZ")
    manifests = snapshot["manifests"]
    if not isinstance(manifests, dict) or set(manifests) != {MANIFEST}:
        raise SnapshotError("Unexpected Maven manifest")
    manifest = manifests[MANIFEST]
    if (
        not isinstance(manifest, dict)
        or set(manifest) != {"name", "file", "resolved"}
        or manifest["name"] != MANIFEST
        or manifest["file"] != {"source_location": MANIFEST}
    ):
        raise SnapshotError("Incorrect Maven manifest attribution")
    resolved = manifest["resolved"]
    if not isinstance(resolved, dict) or not resolved:
        raise SnapshotError("Empty or malformed Maven dependency inventory")

    roots = []
    for purl, entry in resolved.items():
        package_identity(purl)
        if (
            not isinstance(entry, dict)
            or set(entry) != {"package_url", "relationship", "scope", "dependencies"}
            or entry["package_url"] != purl
            or entry["relationship"] not in ("direct", "indirect")
            or entry["scope"] not in ("runtime", "development")
        ):
            raise SnapshotError("Invalid Maven snapshot dependency")
        children = entry["dependencies"]
        if (
            not isinstance(children, list)
            or any(not isinstance(child, str) or child not in resolved for child in children)
            or len(children) != len(set(children))
        ):
            raise SnapshotError("Invalid child dependency references")
        if entry["relationship"] == "direct":
            roots.append(purl)

    reachable = set()
    while roots:
        purl = roots.pop()
        if purl not in reachable:
            reachable.add(purl)
            roots.extend(resolved[purl]["dependencies"])
    if len(reachable) != len(resolved):
        raise SnapshotError("Snapshot contains dependencies without a path from the manifest")


def github_request(token, method, path, expected_status, body=None):
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "Content-Type": "application/json",
        "X-GitHub-Api-Version": "2026-03-10",
        "User-Agent": "NextSITREP-Maven-dependency-submission",
    }
    # A fixed HTTPS host and no redirect handling keep the token on the GitHub API.
    try:
        with closing(http.client.HTTPSConnection("api.github.com", timeout=30)) as connection:
            connection.request(method, path, body=body, headers=headers)
            response = connection.getresponse()
            status = response.status
            if status == expected_status:
                return decode_json(response.read())
    except Exception:
        # Transport errors can include headers. Decoder errors can carry response data.
        raise SnapshotError(f"GitHub {method} transport or response failed") from None
    raise SnapshotError(f"GitHub {method} returned HTTP {status}, expected {expected_status}")


def publish_snapshot(payload, digest, context, token):
    if not digest or hashlib.sha256(payload).hexdigest() != digest:
        raise SnapshotError("Snapshot SHA-256 does not match the generator output")
    validate_snapshot(decode_json(payload), context)
    repo_path = f"/repos/{REPOSITORY}"
    latest = github_request(token, "GET", f"{repo_path}/git/ref/heads/main", 200)
    if not isinstance(latest, dict) or latest.get("ref") != REF or not isinstance(latest.get("object"), dict):
        raise SnapshotError("GitHub GET returned an invalid main reference")
    if latest["object"].get("sha") != context["sha"]:
        raise SnapshotError("Snapshot is stale or main could not be verified")
    receipt = github_request(token, "POST", f"{repo_path}/dependency-graph/snapshots", 201, payload)
    if (not isinstance(receipt, dict) or receipt.get("result") != "SUCCESS"
            or type(receipt.get("id")) is not int or receipt["id"] < 1):
        raise SnapshotError("GitHub returned an invalid dependency submission receipt")
    return receipt["id"]


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    generate = commands.add_parser("generate")
    generate.add_argument("tree", type=Path)
    generate.add_argument("snapshot", type=Path)
    publish = commands.add_parser("publish")
    publish.add_argument("snapshot", type=Path)
    args = parser.parse_args(argv)
    operation = "verify execution context"
    try:
        context = snapshot_context(os.environ)
        if args.command == "generate":
            operation = "read, convert, or write Maven dependency data"
            snapshot = build_snapshot(decode_json(args.tree.read_bytes()), context)
            args.snapshot.write_text(json.dumps(snapshot, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        else:
            operation = "validate or publish Maven dependency snapshot"
            receipt = publish_snapshot(
                args.snapshot.read_bytes(), os.environ["EXPECTED_SNAPSHOT_SHA256"], context, os.environ["GH_TOKEN"]
            )
            message = f"GitHub accepted Maven dependency snapshot {receipt} for {context['sha']}."
            with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
                summary.write(message + "\n")
            print(message)
    except SnapshotError as error:
        print(f"Maven dependency submission failed: {error}", file=sys.stderr)
        return 1
    except Exception:
        print(f"Maven dependency submission failed: could not {operation}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
