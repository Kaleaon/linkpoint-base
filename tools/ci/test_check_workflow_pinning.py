#!/usr/bin/env python3
"""Unit tests for tools/ci/check_workflow_pinning.py."""

from __future__ import annotations

import io
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

from check_workflow_pinning import (
    check_workflow_text,
    check_workflows,
    main,
    validate_uses_reference,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
CHECKOUT_SHA = "11d5960a326750d5838078e36cf38b85af677262"
SETUP_JAVA_SHA = "cf277c60eb25467037889841efdb72551f06f6c3"
DOCKER_DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"


class CheckWorkflowPinningTest(unittest.TestCase):
    def test_accepts_pinned_40_char_sha_with_or_without_comment_and_quotes(self) -> None:
        self.assertIsNone(validate_uses_reference(f"actions/checkout@{CHECKOUT_SHA}"))
        self.assertIsNone(validate_uses_reference(f"actions/checkout@{CHECKOUT_SHA} # v4.4.0"))
        self.assertIsNone(validate_uses_reference(f"'actions/checkout@{CHECKOUT_SHA}' # v4.4.0"))
        self.assertIsNone(validate_uses_reference(f'"gradle/actions/setup-gradle@{CHECKOUT_SHA}"'))
        self.assertIsNone(
            validate_uses_reference(f"org/repo/.github/workflows/reusable.yml@{CHECKOUT_SHA} # v1.0.0")
        )

    def test_rejects_mutable_tags_branches_short_and_uppercase_shas(self) -> None:
        bad_refs = [
            "actions/checkout@v4",
            "actions/checkout@v4.4.0",
            "actions/checkout@main",
            "actions/checkout@11d5960",
            f"actions/checkout@{CHECKOUT_SHA.upper()}",
            "actions/checkout",
            "",
        ]
        for ref in bad_refs:
            with self.subTest(ref=ref):
                self.assertIsNotNone(validate_uses_reference(ref))

    def test_allows_local_actions(self) -> None:
        self.assertIsNone(validate_uses_reference("./.github/actions/my-action"))
        self.assertIsNone(validate_uses_reference("'./local-action' # local composite"))

    def test_docker_references_require_sha256_digest(self) -> None:
        self.assertIsNone(validate_uses_reference(f"docker://alpine@sha256:{DOCKER_DIGEST}"))
        self.assertIsNone(
            validate_uses_reference(f"docker://ghcr.io/org/image@sha256:{DOCKER_DIGEST} # v1")
        )
        self.assertIsNotNone(validate_uses_reference("docker://alpine:3.19"))
        self.assertIsNotNone(validate_uses_reference("docker://alpine:latest"))
        self.assertIsNotNone(validate_uses_reference("docker://alpine"))
        self.assertIsNotNone(validate_uses_reference("docker://alpine@sha256:deadbeef"))

    def test_checkout_with_persist_credentials_false_passes(self) -> None:
        workflow = f"""\
name: Test
on: [push]
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@{CHECKOUT_SHA} # v4.4.0
        with:
          fetch-depth: 0
          persist-credentials: false

      - uses: actions/checkout@{CHECKOUT_SHA} # v4.4.0
        with:
          persist-credentials: false # inline comment

      - name: Setup Java
        uses: actions/setup-java@{SETUP_JAVA_SHA} # v4.9.1
        with:
          distribution: temurin
          java-version: "17"
"""
        violations, uses_checked, checkouts_checked = check_workflow_text(workflow, "test.yml")
        self.assertEqual(violations, [])
        self.assertEqual(uses_checked, 3)
        self.assertEqual(checkouts_checked, 2)

    def test_checkout_missing_or_true_persist_credentials_fails(self) -> None:
        workflow = f"""\
name: Test
on: [push]
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@{CHECKOUT_SHA} # v4.4.0

      - name: Checkout with true
        uses: actions/checkout@{CHECKOUT_SHA} # v4.4.0
        with:
          persist-credentials: true

      - name: Checkout with commented false
        uses: actions/checkout@{CHECKOUT_SHA} # v4.4.0
        with:
          # persist-credentials: false
          fetch-depth: 1

      - name: Checkout with persist-credentials outside with
        uses: actions/checkout@{CHECKOUT_SHA} # v4.4.0
        with:
          fetch-depth: 1
        env:
          persist-credentials: false
"""
        violations, uses_checked, checkouts_checked = check_workflow_text(workflow, "bad.yml")
        self.assertEqual(uses_checked, 4)
        self.assertEqual(checkouts_checked, 4)
        self.assertEqual(len(violations), 4)
        for violation in violations:
            self.assertIn("persist-credentials: false", violation)

    def test_ignores_uses_inside_run_block_scalar(self) -> None:
        workflow = f"""\
name: Test
on: [push]
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - name: Print example
        run: |
          echo "uses: actions/checkout@v4"
          cat <<'EOF'
          uses: some/action@v1
          EOF
      - uses: actions/checkout@{CHECKOUT_SHA} # v4.4.0
        with:
          persist-credentials: false
"""
        violations, uses_checked, checkouts_checked = check_workflow_text(workflow, "scalar.yml")
        self.assertEqual(violations, [])
        self.assertEqual(uses_checked, 1)
        self.assertEqual(checkouts_checked, 1)

    def test_reports_both_unpinned_and_missing_persist_credentials(self) -> None:
        workflow = """\
name: Test
on: [push]
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
"""
        violations, uses_checked, checkouts_checked = check_workflow_text(workflow, "both.yml")
        self.assertEqual(uses_checked, 1)
        self.assertEqual(checkouts_checked, 1)
        self.assertEqual(len(violations), 2)
        self.assertTrue(any("40-character lowercase hex commit SHA" in v for v in violations))
        self.assertTrue(any("persist-credentials: false" in v for v in violations))

    def test_cli_exit_codes_for_temp_repo_with_yml_and_yaml(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            wf_dir = root / ".github" / "workflows"
            wf_dir.mkdir(parents=True)
            (wf_dir / "good.yml").write_text(
                f"jobs:\n  j:\n    steps:\n      - uses: actions/checkout@{CHECKOUT_SHA} # v4.4.0\n"
                "        with:\n          persist-credentials: false\n",
                encoding="utf-8",
            )
            (wf_dir / "local.yaml").write_text(
                "jobs:\n  j:\n    steps:\n      - uses: ./.github/actions/local\n",
                encoding="utf-8",
            )

            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--repo-root", str(root)])
            self.assertEqual(code, 0, err.getvalue())
            self.assertIn("OK: 2 workflow file(s) checked", out.getvalue())
            self.assertEqual(err.getvalue(), "")

            (wf_dir / "bad.yaml").write_text(
                "jobs:\n  j:\n    steps:\n      - uses: actions/setup-python@v5\n",
                encoding="utf-8",
            )
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--repo-root", str(root)])
            self.assertEqual(code, 1)
            self.assertIn(".github/workflows/bad.yaml:4:", err.getvalue())
            self.assertIn("actions/setup-python@v5", err.getvalue())

    def test_live_repository_workflows_pass(self) -> None:
        violations, files_checked, uses_checked, checkouts_checked = check_workflows(REPO_ROOT)
        self.assertEqual(violations, [], "\n".join(violations))
        self.assertGreaterEqual(files_checked, 4)
        self.assertGreaterEqual(uses_checked, 50)
        self.assertGreaterEqual(checkouts_checked, 10)


if __name__ == "__main__":
    unittest.main()
