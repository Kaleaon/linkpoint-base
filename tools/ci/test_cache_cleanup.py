#!/usr/bin/env python3
"""Unit and contract tests for Gradle cache controls and .github/workflows/cache-cleanup.yml."""

from __future__ import annotations

import http.server
import json
import os
import re
import subprocess
import sys
import textwrap
import threading
import types
import unittest
import urllib.parse
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS_DIR = REPO_ROOT / ".github/workflows"
CI_WORKFLOW = WORKFLOWS_DIR / "ci.yml"
LINT_WORKFLOW = WORKFLOWS_DIR / "lint.yml"
RELEASE_WORKFLOW = WORKFLOWS_DIR / "release.yml"
CLEANUP_WORKFLOW = WORKFLOWS_DIR / "cache-cleanup.yml"

GIB = 1024 * 1024 * 1024
MIB = 1024 * 1024


def extract_cleanup_script() -> str:
    content = CLEANUP_WORKFLOW.read_text(encoding="utf-8")
    begin_marker = "# BEGIN_CACHE_CLEANUP_SCRIPT"
    end_marker = "# END_CACHE_CLEANUP_SCRIPT"
    marker_pos = content.index(begin_marker)
    start = content.rfind("\n", 0, marker_pos) + 1
    end = content.index(end_marker) + len(end_marker)
    return textwrap.dedent(content[start:end])


def load_cleanup_module() -> types.ModuleType:
    module = types.ModuleType("cache_cleanup_inline")
    exec(compile(extract_cleanup_script(), str(CLEANUP_WORKFLOW), "exec"), module.__dict__)
    return module


class _MockGitHubState:
    def __init__(
        self,
        caches: list[dict[str, Any]],
        not_found_delete_ids: set[int] | None = None,
    ) -> None:
        self.caches = list(caches)
        self.not_found_delete_ids = set(not_found_delete_ids or ())
        self.deleted_ids: list[int] = []
        self.requests: list[tuple[str, str]] = []


class _MockGitHubServer:
    def __init__(self, state: _MockGitHubState) -> None:
        self.state = state
        self._server: http.server.ThreadingHTTPServer | None = None
        self._thread: threading.Thread | None = None

    def __enter__(self) -> str:
        state = self.state

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                pass

            def _send_json(self, status: int, payload: Any) -> None:
                body = json.dumps(payload).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self) -> None:  # noqa: N802
                state.requests.append(("GET", self.path))
                parsed = urllib.parse.urlsplit(self.path)
                if parsed.path == "/repos/Kaleaon/linkpoint-base/actions/cache/usage":
                    total_bytes = sum(int(c["size_in_bytes"]) for c in state.caches)
                    self._send_json(
                        200,
                        {
                            "full_name": "Kaleaon/linkpoint-base",
                            "active_caches_size_in_bytes": total_bytes,
                            "active_caches_count": len(state.caches),
                        },
                    )
                    return

                if parsed.path == "/repos/Kaleaon/linkpoint-base/actions/caches":
                    params = urllib.parse.parse_qs(parsed.query)
                    ref_filter = params.get("ref", [None])[0]
                    page = int(params.get("page", ["1"])[0])
                    per_page = int(params.get("per_page", ["100"])[0])

                    filtered = [
                        c for c in state.caches if ref_filter is None or c.get("ref") == ref_filter
                    ]
                    filtered.sort(key=lambda c: (c.get("last_accessed_at", ""), int(c["id"])))
                    start_idx = (page - 1) * per_page
                    page_items = filtered[start_idx : start_idx + per_page]
                    self._send_json(
                        200,
                        {
                            "total_count": len(filtered),
                            "actions_caches": page_items,
                        },
                    )
                    return

                self._send_json(404, {"message": "Not Found"})

            def do_DELETE(self) -> None:  # noqa: N802
                state.requests.append(("DELETE", self.path))
                prefix = "/repos/Kaleaon/linkpoint-base/actions/caches/"
                if self.path.startswith(prefix):
                    cache_id = int(self.path[len(prefix) :])
                    if cache_id in state.not_found_delete_ids:
                        self._send_json(404, {"message": "Not Found"})
                        return
                    state.deleted_ids.append(cache_id)
                    state.caches = [c for c in state.caches if int(c["id"]) != cache_id]
                    self.send_response(204)
                    self.end_headers()
                    return
                self._send_json(404, {"message": "Not Found"})

        self._server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        host, port = self._server.server_address
        return f"http://{host}:{port}"

    def __exit__(self, *args: Any) -> None:
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
        if self._thread is not None:
            self._thread.join(timeout=5)


class WorkflowContractTest(unittest.TestCase):
    def test_ci_workflow_sets_gradle_cache_controls_and_preserves_ci_gate(self) -> None:
        content = CI_WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("name: CI Gate", content)
        self.assertEqual(content.count("uses: gradle/actions/setup-gradle@v4"), 2)
        self.assertEqual(
            content.count("cache-read-only: ${{ github.ref != 'refs/heads/main' }}"),
            2,
        )
        self.assertEqual(
            content.count("cache-overwrite-existing: ${{ github.ref == 'refs/heads/main' }}"),
            2,
        )
        self.assertEqual(content.count("cache-cleanup: on-success"), 2)

    def test_lint_workflow_sets_gradle_cache_controls_and_preserves_check_name(self) -> None:
        content = LINT_WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("name: Pre-commit, Spotless & Detekt", content)
        self.assertEqual(content.count("uses: gradle/actions/setup-gradle@v4"), 1)
        self.assertIn("cache-read-only: ${{ github.ref != 'refs/heads/main' }}", content)
        self.assertIn("cache-overwrite-existing: ${{ github.ref == 'refs/heads/main' }}", content)
        self.assertIn("cache-cleanup: on-success", content)

    def test_release_workflow_sets_cache_read_only_on_all_five_gradle_jobs(self) -> None:
        content = RELEASE_WORKFLOW.read_text(encoding="utf-8")
        self.assertEqual(content.count("uses: gradle/actions/setup-gradle@"), 5)
        self.assertEqual(content.count("cache-read-only: true"), 5)

    def test_cache_cleanup_workflow_permissions_triggers_concurrency_and_no_shell_injection(self) -> None:
        self.assertTrue(CLEANUP_WORKFLOW.is_file(), f"Missing {CLEANUP_WORKFLOW}")
        content = CLEANUP_WORKFLOW.read_text(encoding="utf-8")

        self.assertIn("schedule:", content)
        self.assertIn("cron:", content)
        self.assertIn("workflow_dispatch:", content)
        self.assertIn("dry_run:", content)
        self.assertIn("type: boolean", content)
        self.assertIn("pull_request:", content)
        self.assertIn("types: [closed]", content)

        # Minimal permissions: actions: write only (no contents: read or contents: write).
        self.assertIn("permissions:\n  actions: write", content)
        self.assertNotIn("contents: write", content)
        self.assertNotIn("contents: read", content)
        self.assertNotIn("actions/checkout", content)

        # Concurrency group configured.
        self.assertIn("concurrency:", content)
        self.assertIn("cancel-in-progress: false", content)

        # Verify no ${{ ... }} interpolation appears inside the run: block.
        run_idx = content.index("run: |")
        run_block = content[run_idx:]
        self.assertNotIn("${{", run_block, "run: block must not interpolate GitHub expressions directly")


class CacheCleanupLogicTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.mod = load_cleanup_module()

    def test_classify_gradle_group_handles_prefixes_and_os_buckets(self) -> None:
        self.assertEqual(
            self.mod.classify_gradle_group("gradle-home-v1|Linux-X64|ubuntu-abc123"),
            ("gradle-home-v1", "linux"),
        )
        self.assertEqual(
            self.mod.classify_gradle_group("gradle-home-v1|macOS-ARM64|cross-os-def456"),
            ("gradle-home-v1", "macos"),
        )
        self.assertEqual(
            self.mod.classify_gradle_group("gradle-home-v1|Windows-X64|cross-os-ghi789"),
            ("gradle-home-v1", "windows"),
        )
        self.assertEqual(
            self.mod.classify_gradle_group("gradle-dependencies-v1-43c804005935c1e68c2c76529dac4dfd"),
            ("gradle-dependencies-v1", "shared"),
        )
        self.assertEqual(
            self.mod.classify_gradle_group("gradle-transforms-v1-99887766554433221100"),
            ("gradle-transforms-v1", "shared"),
        )
        self.assertEqual(
            self.mod.classify_gradle_group("gradle-generated-gradle-jars-v1-deadbeef"),
            ("gradle-generated-gradle-jars-v1", "shared"),
        )
        self.assertIsNone(self.mod.classify_gradle_group("pre-commit-Linux-py3.12-abcdef"))

    def test_pr_closed_deletes_only_target_pr_caches(self) -> None:
        caches = [
            {
                "id": 10,
                "ref": "refs/pull/42/merge",
                "key": "gradle-home-v1|Linux-X64|ubuntu-pr42",
                "size_in_bytes": 50 * MIB,
                "last_accessed_at": "2027-01-01T10:00:00Z",
            },
            {
                "id": 11,
                "ref": "refs/pull/42/merge",
                "key": "pre-commit-Linux-py3.12-pr42",
                "size_in_bytes": 20 * MIB,
                "last_accessed_at": "2027-01-01T10:05:00Z",
            },
            {
                "id": 12,
                "ref": "refs/pull/99/merge",
                "key": "gradle-home-v1|Linux-X64|ubuntu-pr99",
                "size_in_bytes": 50 * MIB,
                "last_accessed_at": "2027-01-01T10:10:00Z",
            },
            {
                "id": 13,
                "ref": "refs/heads/main",
                "key": "gradle-home-v1|Linux-X64|ubuntu-main",
                "size_in_bytes": 100 * MIB,
                "last_accessed_at": "2027-01-01T10:15:00Z",
            },
        ]
        state = _MockGitHubState(caches)
        with _MockGitHubServer(state) as api_url:
            proc = self._run_inline_script(
                api_url=api_url,
                event_name="pull_request",
                pr_number="42",
                dry_run="false",
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertEqual(sorted(state.deleted_ids), [10, 11])
            self.assertEqual([c["id"] for c in state.caches], [12, 13])

    def test_pr_closed_rejects_non_numeric_pr_number(self) -> None:
        state = _MockGitHubState([])
        with _MockGitHubServer(state) as api_url:
            proc = self._run_inline_script(
                api_url=api_url,
                event_name="pull_request",
                pr_number="42; rm -rf /",
                dry_run="false",
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertEqual(state.deleted_ids, [])

    def test_main_budget_prunes_oldest_while_preserving_newest_per_prefix_and_os(self) -> None:
        # Total = 8.5 GiB across main caches; budget = 6.0 GiB.
        caches = [
            # Oldest Linux gradle-home (deletable)
            {
                "id": 1,
                "ref": "refs/heads/main",
                "key": "gradle-home-v1|Linux-X64|ubuntu-old",
                "size_in_bytes": 1 * GIB,
                "last_accessed_at": "2026-12-25T00:00:00Z",
            },
            # Oldest dependencies (deletable)
            {
                "id": 2,
                "ref": "refs/heads/main",
                "key": "gradle-dependencies-v1-aaaa1111",
                "size_in_bytes": 2 * GIB,
                "last_accessed_at": "2026-12-26T00:00:00Z",
            },
            # Newest macOS gradle-home (protected, even though older than newer entries!)
            {
                "id": 3,
                "ref": "refs/heads/main",
                "key": "gradle-home-v1|macOS-ARM64|cross-os-latest",
                "size_in_bytes": 1 * GIB,
                "last_accessed_at": "2026-12-27T00:00:00Z",
            },
            # Newest Windows gradle-home (protected)
            {
                "id": 4,
                "ref": "refs/heads/main",
                "key": "gradle-home-v1|Windows-X64|cross-os-latest",
                "size_in_bytes": 1 * GIB,
                "last_accessed_at": "2026-12-28T00:00:00Z",
            },
            # Newer dependencies (deletable, but not needed once 1 & 2 free 3 GiB -> 5.5 GiB <= 6 GiB)
            {
                "id": 5,
                "ref": "refs/heads/main",
                "key": "gradle-dependencies-v1-bbbb2222",
                "size_in_bytes": 1 * GIB,
                "last_accessed_at": "2026-12-29T00:00:00Z",
            },
            # Newest Linux gradle-home (protected)
            {
                "id": 6,
                "ref": "refs/heads/main",
                "key": "gradle-home-v1|Linux-X64|ubuntu-latest",
                "size_in_bytes": 1 * GIB,
                "last_accessed_at": "2026-12-30T00:00:00Z",
            },
            # Newest dependencies (protected)
            {
                "id": 7,
                "ref": "refs/heads/main",
                "key": "gradle-dependencies-v1-cccc3333",
                "size_in_bytes": 1 * GIB,
                "last_accessed_at": "2026-12-31T00:00:00Z",
            },
            # Non-main ref (must not be deleted by main budget pruning)
            {
                "id": 8,
                "ref": "refs/pull/7/merge",
                "key": "gradle-dependencies-v1-dddd4444",
                "size_in_bytes": 512 * MIB,
                "last_accessed_at": "2026-12-20T00:00:00Z",
            },
        ]

        # Dry run must delete nothing.
        dry_state = _MockGitHubState(caches)
        with _MockGitHubServer(dry_state) as api_url:
            proc = self._run_inline_script(
                api_url=api_url,
                event_name="workflow_dispatch",
                dry_run="true",
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertEqual(dry_state.deleted_ids, [])
            self.assertIn("[DRY RUN] Would delete id=1", proc.stdout)
            self.assertIn("[DRY RUN] Would delete id=2", proc.stdout)
            self.assertNotIn("Would delete id=3", proc.stdout)

        # Live run must delete ids 1 and 2 (bringing 8.5 GiB -> 5.5 GiB <= 6.0 GiB),
        # preserving protected ids 3, 4, 6, 7, unneeded id 5, and non-main id 8.
        live_state = _MockGitHubState(caches, not_found_delete_ids={1})
        with _MockGitHubServer(live_state) as api_url:
            proc = self._run_inline_script(
                api_url=api_url,
                event_name="schedule",
                dry_run="false",
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            # id=1 returned 404 (handled gracefully), id=2 was deleted.
            self.assertEqual(live_state.deleted_ids, [2])
            self.assertIn("Already deleted id=1", proc.stdout)
            self.assertIn("Deleted id=2", proc.stdout)
            remaining_ids = {c["id"] for c in live_state.caches}
            self.assertTrue({3, 4, 5, 6, 7, 8}.issubset(remaining_ids))

    def test_under_budget_performs_no_deletions(self) -> None:
        caches = [
            {
                "id": 100,
                "ref": "refs/heads/main",
                "key": "gradle-dependencies-v1-aaaa",
                "size_in_bytes": 2 * GIB,
                "last_accessed_at": "2027-01-01T00:00:00Z",
            },
            {
                "id": 101,
                "ref": "refs/heads/main",
                "key": "gradle-dependencies-v1-bbbb",
                "size_in_bytes": 2 * GIB,
                "last_accessed_at": "2027-01-01T01:00:00Z",
            },
        ]
        state = _MockGitHubState(caches)
        with _MockGitHubServer(state) as api_url:
            proc = self._run_inline_script(
                api_url=api_url,
                event_name="schedule",
                dry_run="false",
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertEqual(state.deleted_ids, [])
            self.assertIn("within the 6.00 GiB budget", proc.stdout)

    def _run_inline_script(
        self,
        *,
        api_url: str,
        event_name: str,
        pr_number: str = "",
        dry_run: str = "false",
    ) -> subprocess.CompletedProcess[str]:
        env = os.environ.copy()
        env.update(
            {
                "GITHUB_TOKEN": "test-token",
                "GITHUB_REPOSITORY": "Kaleaon/linkpoint-base",
                "GITHUB_API_URL": api_url,
                "EVENT_NAME": event_name,
                "PR_NUMBER": pr_number,
                "DRY_RUN": dry_run,
            }
        )
        return subprocess.run(
            [sys.executable, "-"],
            input=extract_cleanup_script(),
            text=True,
            capture_output=True,
            env=env,
            timeout=30,
            check=False,
        )


if __name__ == "__main__":
    unittest.main()
