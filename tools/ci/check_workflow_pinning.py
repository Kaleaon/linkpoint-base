#!/usr/bin/env python3
"""CI guardrail enforcing commit-SHA pinning and checkout hardening in GitHub Actions workflows.

Scans `.github/workflows/*.yml` and `.github/workflows/*.yaml` using only the Python
standard library and rejects:
1. External `uses:` references not pinned to a 40-character lowercase hex commit SHA
   (local `./` actions are allowed; `docker://` actions must be pinned to a
   `@sha256:<64-lowercase-hex>` digest).
2. `actions/checkout` steps that do not explicitly set `persist-credentials: false`
   under `with:`.
"""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass
from pathlib import Path

WORKFLOWS_REL_DIR = Path(".github/workflows")
SHA_40_RE = re.compile(r"^[0-9a-f]{40}$")
DOCKER_DIGEST_RE = re.compile(r"@sha256:[0-9a-f]{64}$")
BLOCK_SCALAR_RE = re.compile(r":\s*[|>](?:[+-][0-9]?|[0-9][+-]?)?(?:\s+#.*)?\s*$")
KEY_VALUE_RE = re.compile(r"^([A-Za-z0-9_.-]+)\s*:(?:\s*(.*))?$")
INLINE_PERSIST_FALSE_RE = re.compile(
    r"(?:^|[{,\s])['\"]?persist-credentials['\"]?\s*:\s*['\"]?false['\"]?(?:[\s,}]|$)",
    re.IGNORECASE,
)


@dataclass
class _StepState:
    dash_indent: int
    key_indent: int | None
    uses_line_no: int | None = None
    uses_action: str | None = None
    in_with: bool = False
    with_indent: int | None = None
    persist_credentials_false: bool = False


def _strip_inline_comment(value: str) -> str:
    """Strip an unquoted `# ...` YAML inline comment from *value*."""
    in_single = False
    in_double = False
    escaped = False
    for idx, ch in enumerate(value):
        if escaped:
            escaped = False
            continue
        if in_double and ch == "\\":
            escaped = True
            continue
        if ch == "'" and not in_double:
            in_single = not in_single
            continue
        if ch == '"' and not in_single:
            in_double = not in_double
            continue
        if ch == "#" and not in_single and not in_double:
            if idx == 0 or value[idx - 1].isspace():
                return value[:idx].strip()
    return value.strip()


def _unquote(value: str) -> str:
    """Remove matching outer single or double quotes from a YAML scalar."""
    if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
        return value[1:-1].strip()
    return value


def _normalize_uses_ref(raw_value: str) -> str:
    return _unquote(_strip_inline_comment(raw_value))


def validate_uses_reference(raw_value: str) -> str | None:
    """Validate a single `uses:` value; return an error message or None if valid."""
    ref = _normalize_uses_ref(raw_value)
    if not ref:
        return "empty 'uses:' reference"
    if ref.startswith("./"):
        return None
    if ref.startswith("docker://"):
        if DOCKER_DIGEST_RE.search(ref):
            return None
        return (
            f"Docker action '{ref}' must be pinned to an immutable '@sha256:<64-lowercase-hex>' digest"
        )
    if "@" not in ref:
        return f"action '{ref}' is missing an '@<40-char-sha>' commit pin"
    _action_name, _, pinned_ref = ref.rpartition("@")
    if not SHA_40_RE.match(pinned_ref):
        return (
            f"action '{ref}' is not pinned to a 40-character lowercase hex commit SHA "
            f"(found '{pinned_ref}')"
        )
    return None


def _extract_action_name(raw_value: str) -> str:
    ref = _normalize_uses_ref(raw_value)
    if "@" in ref:
        return ref.rpartition("@")[0]
    return ref


def _finalize_step(step: _StepState | None, source_label: str, violations: list[str]) -> None:
    if step is None:
        return
    if step.uses_action == "actions/checkout" and not step.persist_credentials_false:
        line_no = step.uses_line_no if step.uses_line_no is not None else 1
        violations.append(
            f"{source_label}:{line_no}: 'actions/checkout' step is missing 'persist-credentials: false' under 'with:'"
        )


def _apply_step_key_value(step: _StepState, line_no: int, key: str, raw_val: str, key_indent: int) -> None:
    if key == "uses":
        step.uses_line_no = line_no
        step.uses_action = _extract_action_name(raw_val)
    elif key == "with":
        step.in_with = True
        step.with_indent = key_indent
        val = _strip_inline_comment(raw_val)
        if val.startswith("{") and INLINE_PERSIST_FALSE_RE.search(val):
            step.persist_credentials_false = True


def check_workflow_text(text: str, source_label: str) -> tuple[list[str], int, int]:
    """Validate workflow YAML text.

    Returns `(violations, uses_checked, checkouts_checked)`.
    """
    violations: list[str] = []
    uses_checked = 0
    checkouts_checked = 0

    block_scalar_indent: int | None = None
    current_step: _StepState | None = None

    for line_no, raw_line in enumerate(text.splitlines(), 1):
        stripped = raw_line.strip()
        if not stripped:
            continue

        indent = len(raw_line) - len(raw_line.lstrip(" "))

        if block_scalar_indent is not None:
            if indent > block_scalar_indent:
                continue
            block_scalar_indent = None

        if stripped.startswith("#"):
            continue

        # Close current step when indentation returns to or left of the step's dash.
        if current_step is not None and indent <= current_step.dash_indent:
            if current_step.uses_action == "actions/checkout":
                checkouts_checked += 1
            _finalize_step(current_step, source_label, violations)
            current_step = None

        after_indent = raw_line[indent:]
        is_seq_item = after_indent.startswith("- ") or after_indent == "-"

        if is_seq_item:
            rest = after_indent[1:]
            leading_ws = len(rest) - len(rest.lstrip(" "))
            item_text = rest.lstrip(" ")
            item_indent = indent + 1 + leading_ws if item_text else None

            if current_step is None:
                current_step = _StepState(dash_indent=indent, key_indent=item_indent)

            if item_text:
                match = KEY_VALUE_RE.match(item_text)
                if match:
                    key, raw_val = match.group(1), match.group(2) or ""
                    if key == "uses":
                        uses_checked += 1
                        err = validate_uses_reference(raw_val)
                        if err is not None:
                            violations.append(f"{source_label}:{line_no}: {err}")
                    if current_step.dash_indent == indent and item_indent is not None:
                        _apply_step_key_value(current_step, line_no, key, raw_val, item_indent)
                if BLOCK_SCALAR_RE.search(item_text) and item_indent is not None:
                    block_scalar_indent = item_indent
            continue

        match = KEY_VALUE_RE.match(after_indent)
        if match:
            key, raw_val = match.group(1), match.group(2) or ""
            if key == "uses":
                uses_checked += 1
                err = validate_uses_reference(raw_val)
                if err is not None:
                    violations.append(f"{source_label}:{line_no}: {err}")

            if current_step is not None:
                if current_step.key_indent is None:
                    current_step.key_indent = indent

                if current_step.in_with and current_step.with_indent is not None:
                    if indent <= current_step.with_indent:
                        current_step.in_with = False
                        current_step.with_indent = None
                    elif key == "persist-credentials":
                        val = _unquote(_strip_inline_comment(raw_val)).lower()
                        if val == "false":
                            current_step.persist_credentials_false = True

                if not current_step.in_with and indent == current_step.key_indent:
                    _apply_step_key_value(current_step, line_no, key, raw_val, indent)

        if BLOCK_SCALAR_RE.search(after_indent):
            block_scalar_indent = indent

    if current_step is not None:
        if current_step.uses_action == "actions/checkout":
            checkouts_checked += 1
        _finalize_step(current_step, source_label, violations)

    return violations, uses_checked, checkouts_checked


def discover_workflow_files(repo_root: Path) -> list[Path]:
    """Return sorted workflow files matching `.github/workflows/*.yml` and `*.yaml`."""
    workflows_dir = repo_root / WORKFLOWS_REL_DIR
    if not workflows_dir.is_dir():
        return []
    files = [
        path
        for path in workflows_dir.iterdir()
        if path.is_file() and path.suffix in (".yml", ".yaml")
    ]
    files.sort(key=lambda p: p.as_posix())
    return files


def check_workflows(
    repo_root: Path,
    workflow_files: list[Path] | None = None,
) -> tuple[list[str], int, int, int]:
    """Validate workflow files under *repo_root* (or explicit *workflow_files*).

    Returns `(violations, files_checked, uses_checked, checkouts_checked)`.
    """
    resolved_root = repo_root.resolve()
    files = workflow_files if workflow_files is not None else discover_workflow_files(resolved_root)

    violations: list[str] = []
    total_uses = 0
    total_checkouts = 0

    for path in files:
        try:
            rel_label = path.resolve().relative_to(resolved_root).as_posix()
        except ValueError:
            rel_label = path.as_posix()
        text = path.read_text(encoding="utf-8")
        file_violations, uses_count, checkouts_count = check_workflow_text(text, rel_label)
        violations.extend(file_violations)
        total_uses += uses_count
        total_checkouts += checkouts_count

    return violations, len(files), total_uses, total_checkouts


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=(
            "Enforce 40-character commit SHA pinning for GitHub Actions 'uses:' references "
            "and 'persist-credentials: false' on 'actions/checkout' steps."
        )
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Path to the repository root (defaults to the repo containing this script).",
    )
    parser.add_argument(
        "files",
        nargs="*",
        type=Path,
        help="Optional explicit workflow files to check instead of scanning .github/workflows/.",
    )
    args = parser.parse_args(argv)
    repo_root = args.repo_root.resolve()
    explicit_files = [p.resolve() for p in args.files] if args.files else None

    violations, files_checked, uses_checked, checkouts_checked = check_workflows(
        repo_root=repo_root,
        workflow_files=explicit_files,
    )
    if violations:
        for violation in violations:
            sys.stderr.write(f"check_workflow_pinning error: {violation}\n")
        return 1

    print(
        f"[check_workflow_pinning] OK: {files_checked} workflow file(s) checked "
        f"({uses_checked} 'uses:' reference(s) pinned, {checkouts_checked} checkout(s) hardened)."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
