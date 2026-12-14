"""Offline checks for the dedicated Maven submission workflow."""

import copy
from contextlib import redirect_stderr, redirect_stdout
import hashlib
import io
import json
from pathlib import Path
import socket
import tempfile
import unittest
from unittest.mock import patch

import maven_snapshot as submission


SHA = "a" * 40
ENV = {
    "GITHUB_REPOSITORY": "cishocksr/NextSITREP",
    "GITHUB_REF": "refs/heads/main",
    "GITHUB_EVENT_NAME": "push",
    "GITHUB_SHA": SHA,
    "GITHUB_RUN_ID": "123",
    "GITHUB_RUN_ATTEMPT": "2",
}


def node(artifact, version="1.0", scope="compile", children=(), **fields):
    return {
        "groupId": "example",
        "artifactId": artifact,
        "version": version,
        "type": "jar",
        "scope": scope,
        "children": list(children),
        **fields,
    }


def tree(*children):
    return {
        "groupId": "com.veteransconnect",
        "artifactId": "backend",
        "children": list(children),
    }


class MavenSnapshotTests(unittest.TestCase):
    def setUp(self):
        for name in ("socket", "create_connection", "getaddrinfo"):
            guard = patch.object(socket, name, side_effect=AssertionError("Offline test attempted networking"))
            guard.start()
            self.addCleanup(guard.stop)
        self.context = submission.snapshot_context(ENV)
        self.snapshot = submission.build_snapshot(tree(
            node("starter", children=[node("runtime-lib", scope="runtime")]),
            node("test-lib", scope="test", children=[node("test-child", scope="test")]),
        ), self.context)

    def test_project_tree_preserves_edges_and_effective_scopes(self):
        manifest = self.snapshot["manifests"]["backend/pom.xml"]
        self.assertEqual(manifest["file"], {"source_location": "backend/pom.xml"})
        resolved = manifest["resolved"]
        self.assertEqual(resolved["pkg:maven/example/starter@1.0"], {
            "package_url": "pkg:maven/example/starter@1.0",
            "scope": "runtime",
            "relationship": "direct",
            "dependencies": ["pkg:maven/example/runtime-lib@1.0"],
        })
        self.assertEqual(resolved["pkg:maven/example/runtime-lib@1.0"]["scope"], "runtime")
        self.assertEqual(resolved["pkg:maven/example/runtime-lib@1.0"]["relationship"], "indirect")
        self.assertEqual(resolved["pkg:maven/example/test-lib@1.0"]["scope"], "development")
        self.assertEqual(resolved["pkg:maven/example/test-child@1.0"]["scope"], "development")
        self.assertEqual(resolved["pkg:maven/example/test-child@1.0"]["relationship"], "indirect")

    def test_duplicate_coordinates_merge_without_losing_versions_or_children(self):
        snapshot = submission.build_snapshot(tree(
            node("parent", scope="test", children=[
                node("shared", "1.0", "test", [node("test-child", scope="test")]),
                node("shared", "2.0", "test"),
            ]),
            node("shared", "1.0", "compile", [node("runtime-child")]),
            node("shared", "1.0", "compile", [node("runtime-child")]),
            node("shared", "1.0+9", "test", classifier="tests", type="test-jar"),
        ), self.context)
        resolved = snapshot["manifests"]["backend/pom.xml"]["resolved"]
        shared = resolved["pkg:maven/example/shared@1.0"]
        self.assertEqual((shared["relationship"], shared["scope"]), ("direct", "runtime"))
        self.assertEqual(shared["dependencies"], [
            "pkg:maven/example/runtime-child@1.0", "pkg:maven/example/test-child@1.0",
        ])
        self.assertIn("pkg:maven/example/shared@2.0", resolved)
        self.assertIn("pkg:maven/example/shared@1.0%2B9?classifier=tests&type=test-jar", resolved)

    def test_incomplete_or_unresolved_trees_fail(self):
        invalid = [None, {}, tree(), tree({"artifactId": "missing-scope"}), tree(node("x", scope="bad"))]
        invalid.extend(tree(node("x", version=version)) for version in (
            None, "", "[1,2)", "${managed.version}", "LATEST", "RELEASE", "1-SNAPSHOT",
        ))
        missing_version = node("x")
        del missing_version["version"]
        invalid.append(tree(missing_version))
        for value in invalid:
            with self.subTest(value=value), self.assertRaises(ValueError):
                submission.build_snapshot(value, self.context)

    def test_invalid_package_urls_are_rejected(self):
        for purl in ("pkg:npm/starter@1.0", "pkg:maven/example/starter",
                     "pkg:maven/example/starter@%31.0", "pkg:maven/example/starter@1.0?type=jar",
                     "pkg:maven/example/starter@1.0?extra=unknown"):
            with self.subTest(purl=purl), self.assertRaises(ValueError):
                snapshot = copy.deepcopy(self.snapshot)
                resolved = snapshot["manifests"]["backend/pom.xml"]["resolved"]
                resolved[purl] = resolved.pop("pkg:maven/example/starter@1.0")
                resolved[purl]["package_url"] = purl
                submission.validate_snapshot(snapshot, self.context)

    def test_missing_child_and_unreachable_node_are_rejected(self):
        for children in ([], ["pkg:maven/example/absent@1.0"], ["pkg:maven/example/runtime-lib@1.0"] * 2):
            with self.subTest(children=children), self.assertRaises(ValueError):
                snapshot = copy.deepcopy(self.snapshot)
                resolved = snapshot["manifests"]["backend/pom.xml"]["resolved"]
                resolved["pkg:maven/example/starter@1.0"]["dependencies"] = children
                submission.validate_snapshot(snapshot, self.context)

    def test_untrusted_contexts_and_incorrect_snapshot_bindings_are_rejected(self):
        for fields in ({"GITHUB_REF": "refs/heads/feature"}, {"GITHUB_REPOSITORY": "fork/NextSITREP"},
                       {"GITHUB_EVENT_NAME": "pull_request"}, {"GITHUB_EVENT_NAME": "pull_request_target"},
                       {"GITHUB_SHA": "HEAD"}):
            with self.subTest(fields=fields), self.assertRaises(ValueError):
                submission.snapshot_context({**ENV, **fields})
        for fields in ({"sha": "b" * 40}, {"ref": "refs/heads/other"}, {"metadata": {"repository": "fork/repo"}},
                       {"job": {**self.context["job"], "id": "123-1"}}):
            with self.subTest(fields=fields), self.assertRaises(ValueError):
                submission.validate_snapshot({**self.snapshot, **fields}, self.context)
        dispatch = submission.snapshot_context({**ENV, "GITHUB_EVENT_NAME": "workflow_dispatch"})
        self.assertEqual(dispatch, self.context)

    def test_malformed_payloads_and_bad_digest_never_contact_api(self):
        malformed = (b"{", b'{"version":0,"version":0}', b"{}")
        cases = [(payload, hashlib.sha256(payload).hexdigest()) for payload in malformed]
        cases.append((json.dumps(self.snapshot).encode(), "bad"))
        for payload, digest in cases:
            with self.subTest(payload=payload[:20], digest=digest), patch.object(submission, "github_request") as api:
                with self.assertRaises(ValueError):
                    submission.publish_snapshot(payload, digest, self.context, "test-token")
                api.assert_not_called()

    def test_stale_snapshot_never_posts(self):
        payload = json.dumps(self.snapshot).encode()
        with patch.object(submission, "github_request", return_value={
            "ref": submission.REF, "object": {"sha": "b" * 40},
        }) as api:
            with self.assertRaisesRegex(ValueError, "stale"):
                submission.publish_snapshot(payload, hashlib.sha256(payload).hexdigest(), self.context, "test-token")
            api.assert_called_once_with("test-token", "GET", "/repos/cishocksr/NextSITREP/git/ref/heads/main", 200)

    def test_publish_checks_current_head_and_requires_a_success_receipt(self):
        payload = json.dumps(self.snapshot).encode()
        digest = hashlib.sha256(payload).hexdigest()
        head = {"ref": submission.REF, "object": {"sha": SHA}}
        with patch.object(submission, "github_request", side_effect=[head, {"result": "SUCCESS", "id": 42}]) as api:
            self.assertEqual(submission.publish_snapshot(payload, digest, self.context, "test-token"), 42)
            api.assert_called_with("test-token", "POST",
                                   "/repos/cishocksr/NextSITREP/dependency-graph/snapshots", 201, payload)
        for receipt in ({"result": "FAILURE", "id": 42}, {"result": "SUCCESS", "id": True}, {}):
            with self.subTest(receipt=receipt), patch.object(submission, "github_request", side_effect=[head, receipt]):
                with self.assertRaisesRegex(ValueError, "receipt"):
                    submission.publish_snapshot(payload, digest, self.context, "test-token")

    def test_api_errors_and_redirects_fail_without_retry(self):
        for status in (200, 302, 403, 429, 500):
            with self.subTest(status=status), patch.object(submission.http.client, "HTTPSConnection") as https:
                connection = https.return_value
                response = connection.getresponse.return_value
                response.status = status
                with self.assertRaisesRegex(ValueError, f"HTTP {status}, expected 201"):
                    submission.github_request("test-token", "POST", "/example", 201, b"{}")
                https.assert_called_once_with("api.github.com", timeout=30)
                connection.request.assert_called_once()
                connection.close.assert_called_once()
                response.read.assert_not_called()

    def test_offline_guard_blocks_unmocked_network_access(self):
        with self.assertRaisesRegex(AssertionError, "Offline test"):
            socket.create_connection(("api.github.com", 443))

    def test_provided_and_system_dependencies_are_classified_for_runtime_monitoring(self):
        source = tree(node("container-api", scope="provided"), node("host-api", scope="system"))
        resolved = submission.build_snapshot(source, self.context)["manifests"][submission.MANIFEST]["resolved"]
        self.assertEqual({entry["scope"] for entry in resolved.values()}, {"runtime"})

    def test_structurally_valid_but_incomplete_snapshot_is_rejected_before_generation_succeeds(self):
        source = tree(node("root", children=[node("leaf")]))
        snapshot = submission.build_snapshot(source, self.context)
        resolved = snapshot["manifests"][submission.MANIFEST]["resolved"]
        del resolved["pkg:maven/example/leaf@1.0"]
        resolved["pkg:maven/example/root@1.0"]["dependencies"].clear()
        submission.validate_snapshot(snapshot, self.context)
        with patch.object(submission, "resolved_dependencies", return_value=resolved):
            with self.assertRaisesRegex(submission.SnapshotError, "coordinate inventory"):
                submission.build_snapshot(source, self.context)

    def test_extra_and_incorrect_coordinates_are_rejected(self):
        source = tree(node("root"))
        for wrong_tree in (tree(node("root"), node("extra")),
                           tree(node("root", "2.0")),
                           tree(node("root"), node("root", classifier="tests")),
                           tree(node("root", type="test-jar"))):
            with self.subTest(tree=wrong_tree):
                snapshot = submission.build_snapshot(wrong_tree, self.context)
                submission.validate_snapshot(snapshot, self.context)
                with self.assertRaisesRegex(submission.SnapshotError, "coordinate inventory|types or classifiers"):
                    submission.validate_completeness(snapshot, source)

    def test_wrong_relationship_scope_and_edges_are_rejected_even_when_reachable(self):
        source = tree(node("root", children=[node("leaf")]), node("second", children=[node("leaf")]))
        for artifact, fields, diagnostic in (
            ("root", {"scope": "development"}, "scope"),
            ("leaf", {"relationship": "direct"}, "relationship"),
            ("root", {"dependencies": []}, "edges"),
            ("root", {"dependencies": ["pkg:maven/example/second@1.0"]}, "edges"),
        ):
            with self.subTest(fields=fields):
                snapshot = submission.build_snapshot(source, self.context)
                resolved = snapshot["manifests"][submission.MANIFEST]["resolved"]
                resolved[f"pkg:maven/example/{artifact}@1.0"].update(fields)
                submission.validate_snapshot(snapshot, self.context)
                with self.assertRaisesRegex(submission.SnapshotError, diagnostic):
                    submission.validate_completeness(snapshot, source)

    def test_cli_generation_success_and_malformed_input(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(submission.os.environ, ENV, clear=True):
            source = Path(tmp) / "tree.json"
            output = Path(tmp) / "snapshot.json"
            args = ["generate", str(source), str(output)]
            source.write_text("{", encoding="utf-8")
            with redirect_stderr(io.StringIO()) as stderr:
                self.assertEqual(submission.main(args), 1)
            self.assertIn("Maven dependency data", stderr.getvalue())
            self.assertFalse(output.exists())
            source.write_text(json.dumps(tree(node("example"))), encoding="utf-8")
            self.assertEqual(submission.main(args), 0)
            submission.validate_snapshot(json.loads(output.read_text()), self.context)

    def test_cli_missing_and_untrusted_context_fail(self):
        for env, expected in (({}, "execution context"),
                              ({**ENV, "GITHUB_REF": "refs/heads/feature"}, "Unexpected repository")):
            with self.subTest(env=env), patch.dict(submission.os.environ, env, clear=True):
                with redirect_stderr(io.StringIO()) as stderr:
                    self.assertEqual(submission.main(["generate", "absent", "unused"]), 1)
                self.assertIn(expected, stderr.getvalue())

    def test_cli_publication_failures_keep_credentials_and_response_bodies_out_of_logs(self):
        secret = "synthetic-secret-abcdef"
        sensitive = f"Authorization: Bearer {secret}"
        private_body = "private response body"
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "snapshot.json"
            payload = json.dumps(self.snapshot).encode()
            path.write_bytes(payload)
            digest = hashlib.sha256(payload).hexdigest()
            for failure, expected in (
                ("digest", "SHA-256"),
                ("header", "GitHub GET transport or response failed"),
                ("status", "GitHub POST returned HTTP 403, expected 201"),
                ("body", "GitHub POST transport or response failed"),
            ):
                env = {
                    **ENV,
                    "EXPECTED_SNAPSHOT_SHA256": "wrong" if failure == "digest" else digest,
                    "GH_TOKEN": secret,
                }
                with self.subTest(failure=failure), patch.dict(submission.os.environ, env, clear=True):
                    with patch.object(submission.http.client, "HTTPSConnection") as https:
                        get, post = unittest.mock.Mock(), unittest.mock.Mock()
                        https.return_value.getresponse.side_effect = [get, post]
                        get.status = 200
                        get.read.return_value = json.dumps({"ref": submission.REF, "object": {"sha": SHA}}).encode()
                        post.status = 403 if failure == "status" else 201
                        post.read.return_value = f"{private_body}: {sensitive}".encode()
                        if failure == "header":
                            https.return_value.request.side_effect = ValueError(sensitive)
                        with redirect_stdout(io.StringIO()) as stdout, redirect_stderr(io.StringIO()) as stderr:
                            self.assertEqual(submission.main(["publish", str(path)]), 1)
                        logs = stdout.getvalue() + stderr.getvalue()
                        self.assertIn(expected, logs)
                        for value in (secret, "Authorization", private_body):
                            self.assertNotIn(value, logs)
                        if failure == "digest":
                            https.assert_not_called()
                        if failure == "status":
                            post.read.assert_not_called()

    def test_cli_publication_success_records_receipt_without_credentials(self):
        with tempfile.TemporaryDirectory() as tmp:
            snapshot = Path(tmp) / "snapshot.json"
            summary = Path(tmp) / "summary"
            payload = json.dumps(self.snapshot).encode()
            snapshot.write_bytes(payload)
            secret = "synthetic-secret-xyz"
            env = {
                **ENV,
                "EXPECTED_SNAPSHOT_SHA256": hashlib.sha256(payload).hexdigest(),
                "GITHUB_STEP_SUMMARY": str(summary),
                "GH_TOKEN": secret,
            }
            with patch.dict(submission.os.environ, env, clear=True):
                with patch.object(submission, "github_request", side_effect=[
                    {"ref": submission.REF, "object": {"sha": SHA}}, {"result": "SUCCESS", "id": 42},
                ]):
                    with redirect_stdout(io.StringIO()) as stdout, redirect_stderr(io.StringIO()) as stderr:
                        self.assertEqual(submission.main(["publish", str(snapshot)]), 0)
            self.assertIn(f"snapshot 42 for {SHA}", summary.read_text())
            self.assertEqual(stdout.getvalue(), summary.read_text())
            self.assertEqual(stderr.getvalue(), "")
            self.assertNotIn(secret, stdout.getvalue())
