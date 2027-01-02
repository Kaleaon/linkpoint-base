#!/usr/bin/env python3
"""Unit and contract tests for .github/workflows/ci.yml label filtering and cancelled gate skipping."""

from __future__ import annotations

import re
import unittest
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
CI_WORKFLOW = REPO_ROOT / ".github/workflows/ci.yml"
AGENTS_DOC = REPO_ROOT / "AGENTS.md"


def _extract_top_level_block(content: str, key: str) -> str:
    """Extract a top-level YAML mapping block starting at `key:`."""
    lines = content.splitlines()
    header = f"{key}:"
    start_idx: int | None = None
    for idx, line in enumerate(lines):
        if line == header:
            start_idx = idx + 1
            break
    if start_idx is None:
        raise AssertionError(f"Top-level key {key!r} not found")

    block_lines: list[str] = []
    for line in lines[start_idx:]:
        if line and not line.startswith(" "):
            break
        block_lines.append(line)
    return "\n".join(block_lines)


def _extract_job_block(content: str, job_name: str) -> str:
    """Extract a job block under `jobs:` from a workflow YAML file."""
    jobs_block = _extract_top_level_block(content, "jobs")
    lines = jobs_block.splitlines()
    header = f"  {job_name}:"
    start_idx: int | None = None
    for idx, line in enumerate(lines):
        if line == header:
            start_idx = idx + 1
            break
    if start_idx is None:
        raise AssertionError(f"Job {job_name!r} not found under jobs:")

    block_lines: list[str] = []
    for line in lines[start_idx:]:
        if re.match(r"^  [A-Za-z0-9_-]+:\s*$", line):
            break
        block_lines.append(line)
    return "\n".join(block_lines)


def _extract_mapping_value(block: str, key: str, indent: int) -> str:
    """Extract a scalar (inline or folded `>-`) value for `key:` at a given indentation."""
    lines = block.splitlines()
    prefix = " " * indent + f"{key}:"
    for idx, line in enumerate(lines):
        if not line.startswith(prefix):
            continue
        rest = line[len(prefix) :].strip()
        if rest in (">-", ">", "|-", "|"):
            folded: list[str] = []
            for cont in lines[idx + 1 :]:
                if cont.strip() == "":
                    if folded:
                        break
                    continue
                leading_spaces = len(cont) - len(cont.lstrip(" "))
                if leading_spaces <= indent:
                    break
                folded.append(cont.strip())
            return " ".join(folded)
        return rest
    raise AssertionError(f"Key {key!r} at indent {indent} not found in block:\n{block}")


def _unwrap_expression(raw: str) -> str:
    text = raw.strip()
    if text.startswith("${{") and text.endswith("}}"):
        return text[3:-2].strip()
    return text


_TOKEN_RE = re.compile(
    r"""
    \s*(?:
        (?P<OP>==|!=|&&|\|\||!)
        | (?P<LPAREN>\()
        | (?P<RPAREN>\))
        | (?P<COMMA>,)
        | (?P<STRING>'[^']*')
        | (?P<IDENT>[A-Za-z_][A-Za-z0-9_.-]*)
    )
    """,
    re.VERBOSE,
)


def _tokenize_expr(expr: str) -> list[tuple[str, str]]:
    tokens: list[tuple[str, str]] = []
    pos = 0
    while pos < len(expr):
        if expr[pos].isspace():
            pos += 1
            continue
        match = _TOKEN_RE.match(expr, pos)
        if match is None:
            raise ValueError(f"Unexpected token at offset {pos}: {expr[pos:]!r}")
        kind = match.lastgroup
        assert kind is not None
        tokens.append((kind, match.group(kind)))
        pos = match.end()
    return tokens


def _eval_gha_expr(raw_expr: str, ctx: dict[str, Any], *, is_cancelled: bool = False) -> Any:
    """Minimal evaluator for GitHub Actions expressions used in ci.yml concurrency/if guards."""
    tokens = _tokenize_expr(_unwrap_expression(raw_expr))
    idx = 0

    def peek() -> tuple[str, str] | None:
        return tokens[idx] if idx < len(tokens) else None

    def consume(expected_kind: str | None = None, expected_val: str | None = None) -> tuple[str, str]:
        nonlocal idx
        tok = peek()
        if tok is None:
            raise ValueError("Unexpected end of expression")
        if expected_kind is not None and tok[0] != expected_kind:
            raise ValueError(f"Expected {expected_kind}, got {tok}")
        if expected_val is not None and tok[1] != expected_val:
            raise ValueError(f"Expected {expected_val!r}, got {tok}")
        idx += 1
        return tok

    def lookup(path: str) -> Any:
        cur: Any = ctx
        for part in path.split("."):
            if isinstance(cur, dict) and part in cur:
                cur = cur[part]
            else:
                return None
        return cur

    def parse_or() -> Any:
        val = parse_and()
        while peek() == ("OP", "||"):
            consume("OP", "||")
            rhs = parse_and()
            val = val if val else rhs
        return val

    def parse_and() -> Any:
        val = parse_eq()
        while peek() == ("OP", "&&"):
            consume("OP", "&&")
            rhs = parse_eq()
            val = rhs if val else val
        return val

    def parse_eq() -> Any:
        val = parse_unary()
        while peek() in (("OP", "=="), ("OP", "!=")):
            _, op = consume("OP")
            rhs = parse_unary()
            val = (val == rhs) if op == "==" else (val != rhs)
        return val

    def parse_unary() -> Any:
        if peek() == ("OP", "!"):
            consume("OP", "!")
            return not bool(parse_unary())
        return parse_primary()

    def parse_primary() -> Any:
        tok = peek()
        if tok is None:
            raise ValueError("Unexpected end of expression")
        kind, text = tok
        if kind == "LPAREN":
            consume("LPAREN")
            val = parse_or()
            consume("RPAREN")
            return val
        if kind == "STRING":
            consume("STRING")
            return text[1:-1]
        if kind == "IDENT":
            consume("IDENT")
            if peek() == ("LPAREN", "("):
                consume("LPAREN")
                args: list[Any] = []
                if peek() != ("RPAREN", ")"):
                    args.append(parse_or())
                    while peek() == ("COMMA", ","):
                        consume("COMMA")
                        args.append(parse_or())
                consume("RPAREN")
                if text == "always":
                    return True
                if text == "cancelled":
                    return is_cancelled
                if text == "format":
                    fmt = str(args[0])
                    for arg_idx, arg_val in enumerate(args[1:]):
                        fmt = fmt.replace(f"{{{arg_idx}}}", "" if arg_val is None else str(arg_val))
                    return fmt
                raise ValueError(f"Unsupported function call: {text}()")
            if text == "true":
                return True
            if text == "false":
                return False
            return lookup(text)
        raise ValueError(f"Unexpected token: {tok}")

    result = parse_or()
    if idx != len(tokens):
        raise ValueError(f"Unconsumed tokens: {tokens[idx:]}")
    return result


class CiWorkflowTriggersTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.ci_content = CI_WORKFLOW.read_text(encoding="utf-8")
        cls.concurrency_block = _extract_top_level_block(cls.ci_content, "concurrency")
        cls.group_expr = _extract_mapping_value(cls.concurrency_block, "group", indent=2)
        cls.cancel_expr = _extract_mapping_value(cls.concurrency_block, "cancel-in-progress", indent=2)

        cls.changes_block = _extract_job_block(cls.ci_content, "changes")
        cls.ubuntu_block = _extract_job_block(cls.ci_content, "ubuntu")
        cls.cross_os_block = _extract_job_block(cls.ci_content, "cross-os")
        cls.ci_gate_block = _extract_job_block(cls.ci_content, "ci-gate")

        cls.changes_if = _extract_mapping_value(cls.changes_block, "if", indent=4)
        cls.ubuntu_if = _extract_mapping_value(cls.ubuntu_block, "if", indent=4)
        cls.cross_os_if = _extract_mapping_value(cls.cross_os_block, "if", indent=4)
        cls.ci_gate_if = _extract_mapping_value(cls.ci_gate_block, "if", indent=4)

    @staticmethod
    def _make_context(
        *,
        event_name: str,
        ref: str = "refs/pull/101/merge",
        run_id: str = "53204550992",
        action: str | None = None,
        label_name: str | None = None,
    ) -> dict[str, Any]:
        event: dict[str, Any] = {}
        if action is not None:
            event["action"] = action
        if label_name is not None:
            event["label"] = {"name": label_name}
        return {
            "github": {
                "workflow": "Continuous Integration",
                "ref": ref,
                "run_id": run_id,
                "event_name": event_name,
                "event": event,
            }
        }

    def test_unrelated_pr_labels_are_isolated_from_pr_concurrency_and_do_not_cancel(self) -> None:
        sync_ctx = self._make_context(event_name="pull_request", action="synchronize", run_id="1001")
        sync_group = _eval_gha_expr(self.group_expr, sync_ctx)
        self.assertEqual(sync_group, "Continuous Integration-refs/pull/101/merge")
        self.assertTrue(_eval_gha_expr(self.cancel_expr, sync_ctx))

        seen_groups: set[str] = {sync_group}
        for run_id, label in (
            ("2001", "dependencies"),
            ("2002", "github_actions"),
            ("2003", "duplicate-pr"),
        ):
            ctx = self._make_context(
                event_name="pull_request",
                action="labeled",
                label_name=label,
                run_id=run_id,
            )
            group = _eval_gha_expr(self.group_expr, ctx)
            self.assertIn(run_id, group)
            self.assertNotIn(group, seen_groups)
            seen_groups.add(group)
            self.assertFalse(_eval_gha_expr(self.cancel_expr, ctx))

    def test_run_all_os_label_shares_pr_concurrency_group_and_cancels_in_progress(self) -> None:
        sync_ctx = self._make_context(event_name="pull_request", action="synchronize", run_id="1001")
        label_ctx = self._make_context(
            event_name="pull_request",
            action="labeled",
            label_name="run-all-os",
            run_id="1002",
        )
        self.assertEqual(
            _eval_gha_expr(self.group_expr, label_ctx),
            _eval_gha_expr(self.group_expr, sync_ctx),
        )
        self.assertTrue(_eval_gha_expr(self.cancel_expr, label_ctx))

    def test_non_pr_events_preserve_shared_group_without_cancellation(self) -> None:
        for event_name in ("push", "schedule", "workflow_dispatch"):
            ctx = self._make_context(event_name=event_name, ref="refs/heads/main", run_id="3001")
            self.assertEqual(
                _eval_gha_expr(self.group_expr, ctx),
                "Continuous Integration-refs/heads/main",
            )
            self.assertFalse(_eval_gha_expr(self.cancel_expr, ctx))

    def test_changes_and_ubuntu_skip_only_unrelated_pr_label_events(self) -> None:
        eligible_contexts = [
            self._make_context(event_name="push", ref="refs/heads/main"),
            self._make_context(event_name="schedule", ref="refs/heads/main"),
            self._make_context(event_name="workflow_dispatch", ref="refs/heads/main"),
            self._make_context(event_name="pull_request", action="opened"),
            self._make_context(event_name="pull_request", action="synchronize"),
            self._make_context(event_name="pull_request", action="reopened"),
            self._make_context(event_name="pull_request", action="labeled", label_name="run-all-os"),
        ]
        for ctx in eligible_contexts:
            self.assertTrue(_eval_gha_expr(self.changes_if, ctx), f"changes skipped for {ctx}")
            self.assertTrue(_eval_gha_expr(self.ubuntu_if, ctx), f"ubuntu skipped for {ctx}")

        for label in ("dependencies", "github_actions", "duplicate-pr", "documentation"):
            ctx = self._make_context(event_name="pull_request", action="labeled", label_name=label)
            self.assertFalse(_eval_gha_expr(self.changes_if, ctx), f"changes ran for label {label}")
            self.assertFalse(_eval_gha_expr(self.ubuntu_if, ctx), f"ubuntu ran for label {label}")

    def test_cross_os_remains_gated_on_run_native_output(self) -> None:
        self.assertEqual(
            _unwrap_expression(self.cross_os_if),
            "needs.changes.outputs.run_native == 'true'",
        )

    def test_ci_gate_skips_cancelled_runs_and_unrelated_labels_while_preserving_strict_checks(self) -> None:
        self.assertIn("always()", self.ci_gate_if)
        self.assertIn("!cancelled()", self.ci_gate_if)
        self.assertNotEqual(self.ci_gate_if.strip(), "always()")

        sync_ctx = self._make_context(event_name="pull_request", action="synchronize")
        run_all_os_ctx = self._make_context(
            event_name="pull_request",
            action="labeled",
            label_name="run-all-os",
        )
        unrelated_label_ctx = self._make_context(
            event_name="pull_request",
            action="labeled",
            label_name="duplicate-pr",
        )
        push_ctx = self._make_context(event_name="push", ref="refs/heads/main")

        # Eligible non-cancelled runs must still execute ci-gate (including on upstream job failure/timeout).
        self.assertTrue(_eval_gha_expr(self.ci_gate_if, sync_ctx, is_cancelled=False))
        self.assertTrue(_eval_gha_expr(self.ci_gate_if, run_all_os_ctx, is_cancelled=False))
        self.assertTrue(_eval_gha_expr(self.ci_gate_if, push_ctx, is_cancelled=False))

        # Cancelled workflow runs must skip ci-gate so they do not emit false failures.
        self.assertFalse(_eval_gha_expr(self.ci_gate_if, sync_ctx, is_cancelled=True))
        self.assertFalse(_eval_gha_expr(self.ci_gate_if, run_all_os_ctx, is_cancelled=True))
        self.assertFalse(_eval_gha_expr(self.ci_gate_if, push_ctx, is_cancelled=True))

        # Unrelated PR label events must skip ci-gate even when not cancelled.
        self.assertFalse(_eval_gha_expr(self.ci_gate_if, unrelated_label_ctx, is_cancelled=False))

        # Strict upstream result checks inside ci-gate must remain intact.
        self.assertIn('if [ "${CHANGES_RESULT}" != "success" ]; then', self.ci_gate_block)
        self.assertIn('if [ "${UBUNTU_RESULT}" != "success" ]; then', self.ci_gate_block)
        self.assertIn('if [ "${RUN_NATIVE}" = "true" ]; then', self.ci_gate_block)
        self.assertIn('if [ "${CROSS_OS_RESULT}" != "success" ]; then', self.ci_gate_block)

    def test_agents_md_documents_updated_ci_gate_condition(self) -> None:
        agents_text = AGENTS_DOC.read_text(encoding="utf-8")
        self.assertNotIn("`if: always()`", agents_text)
        self.assertIn("!cancelled()", agents_text)
        self.assertIn("run-all-os", agents_text)


if __name__ == "__main__":
    unittest.main()
