#!/usr/bin/env python3
"""CI guardrail enforcing a line-count ceiling on production Kotlin source files.

Scans all production Kotlin source roots across the repository (`src/*Main/kotlin`
and `src/main/kotlin`, including multi-module layouts, while excluding `*Test`
source sets) for `.kt` files exceeding the configured line ceiling (default:
2,000 lines), enforces a shrinking ratchet allowlist in
`tools/ci/kotlin_file_size_allowlist.txt` for legacy oversized files, rejects
unlisted oversized files, rejects budget growth on allowlisted files, and rejects
stale allowlist entries once files drop to or below the ceiling.
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
from pathlib import Path

DEFAULT_MAX_LINES = 2000
ALLOWLIST_REL_PATH = Path("tools/ci/kotlin_file_size_allowlist.txt")
SKIP_DIR_NAMES: frozenset[str] = frozenset({"build", ".gradle", ".git"})

ALLOWLIST_HEADER = """# Shrinking ratchet allowlist of legacy production Kotlin source files exceeding
# 2,000 lines.
# Do NOT add new files or increase line budgets here; instead split new or
# growing declarations into cohesive same-package domain files under 2,000
# lines, and remove entries once a legacy file drops to <= 2,000 lines.
#
# Format: <repo-relative-path> <max_lines>
"""


def is_production_source_set(source_set: str) -> bool:
    """Return True if *source_set* is a production Kotlin source set (main or *Main)."""
    return source_set == "main" or source_set.endswith("Main")


def discover_production_kotlin_roots(repo_root: Path) -> list[Path]:
    """Return sorted repo-relative production Kotlin source roots under *repo_root*.

    Matches both single-module KMP roots (`src/<sourceSet>/kotlin`) and
    multi-module roots (`<module>/src/<sourceSet>/kotlin`) where `<sourceSet>`
    is `main` or ends with `Main` (e.g. `commonMain`, `androidMain`, `jvmMain`,
    `nativeMain`, `posixMain`, `appleMain`, `linuxMain`, `mingwMain`).
    Skips `build`, `.gradle`, and `.git` directories.
    """
    resolved_root = Path(repo_root).resolve()
    roots: list[Path] = []

    for dirpath, dirnames, _filenames in os.walk(resolved_root):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIR_NAMES)
        current = Path(dirpath)
        rel = current.relative_to(resolved_root)
        parts = rel.parts

        for dirname in dirnames:
            child = current / dirname
            if not child.is_symlink() or not child.is_dir():
                continue
            child_rel = rel / dirname
            child_parts = child_rel.parts
            if (
                len(child_parts) >= 3
                and child_parts[-3] == "src"
                and child_parts[-1] == "kotlin"
                and is_production_source_set(child_parts[-2])
            ):
                roots.append(child_rel)

        if (
            len(parts) >= 3
            and parts[-3] == "src"
            and parts[-1] == "kotlin"
        ):
            if is_production_source_set(parts[-2]):
                roots.append(rel)
            dirnames.clear()

    roots.sort(key=lambda p: p.as_posix())
    return roots


def count_file_lines(path: Path) -> int:
    """Count lines in a UTF-8 Kotlin source file using splitlines() semantics."""
    return len(path.read_text(encoding="utf-8").splitlines())


def iter_main_kotlin_files(repo_root: Path) -> list[Path]:
    """Return sorted repo-relative paths of all production `.kt` source files."""
    files: list[Path] = []
    for rel_root in discover_production_kotlin_roots(repo_root):
        abs_root = repo_root / rel_root
        if not abs_root.is_dir():
            continue
        for path in abs_root.rglob("*.kt"):
            if path.is_file():
                files.append(path.relative_to(repo_root))
    files.sort(key=lambda p: p.as_posix())
    return files


def parse_allowlist_text(
    text: str,
    source_label: str,
    max_lines: int,
) -> tuple[dict[str, int], list[str]]:
    """Parse `<repo-relative-path> <max_lines>` allowlist text."""
    entries: dict[str, int] = {}
    errors: list[str] = []

    for line_no, raw_line in enumerate(text.splitlines(), 1):
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split()
        if len(parts) != 2:
            errors.append(
                f"{source_label}:{line_no}: malformed allowlist line (expected '<path> <max_lines>'): {raw_line!r}"
            )
            continue
        rel_path, raw_budget = parts
        try:
            budget = int(raw_budget)
        except ValueError:
            errors.append(
                f"{source_label}:{line_no}: invalid integer line budget for '{rel_path}': {raw_budget!r}"
            )
            continue
        if budget <= max_lines:
            errors.append(
                f"{source_label}:{line_no}: allowlist budget {budget} for '{rel_path}' is <= ceiling {max_lines}; remove this entry."
            )
            continue
        if rel_path in entries:
            errors.append(f"{source_label}:{line_no}: duplicate allowlist entry for '{rel_path}'.")
            continue
        entries[rel_path] = budget

    return entries, errors


def load_allowlist(allowlist_path: Path, max_lines: int) -> tuple[dict[str, int], list[str]]:
    """Parse `<repo-relative-path> <max_lines>` allowlist entries from disk."""
    if not allowlist_path.is_file():
        return {}, [f"missing allowlist file: {allowlist_path}"]
    return parse_allowlist_text(
        allowlist_path.read_text(encoding="utf-8"),
        str(allowlist_path),
        max_lines,
    )


def load_allowlist_from_git_ref(
    repo_root: Path,
    base_ref: str,
    allowlist_rel_path: Path,
    max_lines: int,
) -> tuple[dict[str, int], list[str]]:
    """Load and parse the allowlist from a Git commit/ref via `git show`."""
    rel_posix = allowlist_rel_path.as_posix()
    verify = subprocess.run(
        ["git", "-C", str(repo_root), "cat-file", "-e", f"{base_ref}^{{commit}}"],
        capture_output=True,
        text=True,
        check=False,
    )
    if verify.returncode != 0:
        return {}, [
            f"unable to resolve base ref '{base_ref}' in {repo_root}: {verify.stderr.strip() or 'unknown commit'}"
        ]

    show = subprocess.run(
        ["git", "-C", str(repo_root), "show", f"{base_ref}:{rel_posix}"],
        capture_output=True,
        text=True,
        check=False,
    )
    if show.returncode != 0:
        stderr = show.stderr.strip()
        if "does not exist in" in stderr or "exists on disk, but not in" in stderr or "Path '" in stderr:
            return {}, []
        return {}, [f"failed to read '{rel_posix}' from base ref '{base_ref}': {stderr}"]

    return parse_allowlist_text(show.stdout, f"{base_ref}:{rel_posix}", max_lines)


def compare_allowlist_against_base(
    current_allowlist: dict[str, int],
    base_allowlist: dict[str, int],
    base_label: str = "base branch",
) -> list[str]:
    """Reject any newly added allowlist entry or any budget increase relative to `base_allowlist`."""
    violations: list[str] = []
    for rel_str, current_budget in sorted(current_allowlist.items()):
        base_budget = base_allowlist.get(rel_str)
        if base_budget is None:
            violations.append(
                f"{rel_str}: new allowlist entry (budget {current_budget}) is forbidden relative to {base_label}. "
                f"Split declarations into cohesive same-package files under the ceiling instead of adding allowlist entries."
            )
        elif current_budget > base_budget:
            violations.append(
                f"{rel_str}: allowlist budget increased from {base_budget} ({base_label}) to {current_budget} "
                f"(+{current_budget - base_budget}). Raising ratchet budgets is forbidden; split the file instead."
            )
    return violations


def check_kotlin_file_sizes(
    repo_root: Path,
    allowlist_path: Path | None = None,
    max_lines: int = DEFAULT_MAX_LINES,
    base_ref: str | None = None,
    base_allowlist_path: Path | None = None,
) -> tuple[list[str], int, int]:
    """Validate all production Kotlin files against `max_lines` and the ratchet allowlist.

    When `base_ref` or `base_allowlist_path` is provided, also validates that the
    current allowlist neither adds new entries nor increases any budget above the
    base allowlist.

    Returns `(violations, total_files_scanned, allowlisted_count)`.
    """
    resolved_allowlist = allowlist_path if allowlist_path is not None else repo_root / ALLOWLIST_REL_PATH
    allowlist, parse_errors = load_allowlist(resolved_allowlist, max_lines)
    violations: list[str] = list(parse_errors)

    if base_allowlist_path is not None:
        base_allowlist, base_errors = load_allowlist(base_allowlist_path, max_lines)
        violations.extend(base_errors)
        if not base_errors:
            violations.extend(
                compare_allowlist_against_base(allowlist, base_allowlist, base_label=str(base_allowlist_path))
            )
    elif base_ref:
        try:
            allowlist_rel = resolved_allowlist.resolve().relative_to(repo_root.resolve())
        except ValueError:
            allowlist_rel = ALLOWLIST_REL_PATH
        base_allowlist, base_errors = load_allowlist_from_git_ref(
            repo_root=repo_root,
            base_ref=base_ref,
            allowlist_rel_path=allowlist_rel,
            max_lines=max_lines,
        )
        violations.extend(base_errors)
        if not base_errors:
            violations.extend(
                compare_allowlist_against_base(allowlist, base_allowlist, base_label=f"base ref '{base_ref}'")
            )

    main_files = iter_main_kotlin_files(repo_root)
    actual_counts: dict[str, int] = {}
    for rel_path in main_files:
        rel_str = rel_path.as_posix()
        line_count = count_file_lines(repo_root / rel_path)
        actual_counts[rel_str] = line_count

        if line_count > max_lines:
            budget = allowlist.get(rel_str)
            if budget is None:
                violations.append(
                    f"{rel_str}: {line_count} lines exceeds the {max_lines}-line ceiling "
                    f"(not allowlisted). Split declarations into cohesive same-package domain files "
                    f"under {max_lines} lines."
                )
            elif line_count > budget:
                violations.append(
                    f"{rel_str}: {line_count} lines exceeds its ratchet budget of {budget} lines "
                    f"(+{line_count - budget}). Place new code in a cohesive same-package domain file "
                    f"instead of expanding this legacy file."
                )

    for rel_str, budget in sorted(allowlist.items()):
        actual = actual_counts.get(rel_str)
        if actual is None:
            violations.append(
                f"{rel_str}: stale allowlist entry (file no longer exists under production Kotlin source roots). "
                f"Remove it from {ALLOWLIST_REL_PATH.as_posix()}."
            )
        elif actual <= max_lines:
            violations.append(
                f"{rel_str}: stale allowlist entry ({actual} lines <= {max_lines}-line ceiling; budget was {budget}). "
                f"Remove it from {ALLOWLIST_REL_PATH.as_posix()} to lock in the improvement."
            )

    return violations, len(main_files), len(allowlist)


def write_allowlist_ratcheted(
    repo_root: Path,
    allowlist_path: Path,
    max_lines: int,
    allow_increase: bool = False,
) -> tuple[int, list[str]]:
    """Update the allowlist strictly downward (lowering budgets / removing stale entries).

    If `allowlist_path` already exists and `allow_increase` is False, any newly
    oversized file or file that grew past its existing budget is refused rather
    than written upward, and returned in `refused_errors`.
    """
    existing: dict[str, int] | None = None
    if allowlist_path.is_file() and not allow_increase:
        parsed, parse_errors = load_allowlist(allowlist_path, max_lines)
        if parse_errors:
            return 0, parse_errors
        existing = parsed

    rows: list[str] = []
    refused: list[str] = []
    for rel_path in iter_main_kotlin_files(repo_root):
        rel_str = rel_path.as_posix()
        line_count = count_file_lines(repo_root / rel_path)
        if line_count <= max_lines:
            continue

        if existing is None or allow_increase:
            rows.append(f"{rel_str} {line_count}\n")
        else:
            prev_budget = existing.get(rel_str)
            if prev_budget is None:
                refused.append(
                    f"{rel_str}: refusing to add new allowlist entry ({line_count} lines > {max_lines}-line ceiling). "
                    f"Split the file instead, or pass --allow-increase for an explicit emergency override."
                )
            elif line_count > prev_budget:
                rows.append(f"{rel_str} {prev_budget}\n")
                refused.append(
                    f"{rel_str}: refusing to increase allowlist budget from {prev_budget} to {line_count} "
                    f"(+{line_count - prev_budget}). Split the file instead, or pass --allow-increase for an explicit emergency override."
                )
            else:
                rows.append(f"{rel_str} {line_count}\n")

    allowlist_path.parent.mkdir(parents=True, exist_ok=True)
    allowlist_path.write_text(ALLOWLIST_HEADER + "".join(rows), encoding="utf-8")
    return len(rows), refused


def write_allowlist(
    repo_root: Path,
    allowlist_path: Path,
    max_lines: int,
    allow_increase: bool = False,
) -> int:
    """Write a sorted allowlist containing current production `.kt` files exceeding `max_lines`.

    When updating an existing allowlist with `allow_increase=False`, only budget
    reductions and stale entry removals are permitted; increases or new entries
    raise `ValueError`.
    """
    count, refused = write_allowlist_ratcheted(
        repo_root=repo_root,
        allowlist_path=allowlist_path,
        max_lines=max_lines,
        allow_increase=allow_increase,
    )
    if refused:
        raise ValueError("\n".join(refused))
    return count


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Enforce a line-count ceiling on production Kotlin source files with a shrinking ratchet allowlist."
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Path to the repository root (defaults to the repo containing this script).",
    )
    parser.add_argument(
        "--allowlist",
        type=Path,
        default=None,
        help="Optional override path to the ratchet allowlist file.",
    )
    parser.add_argument(
        "--base-ref",
        type=str,
        default=None,
        help="Optional Git ref/SHA to compare the allowlist against (forbids new entries and budget increases).",
    )
    parser.add_argument(
        "--base-allowlist",
        type=Path,
        default=None,
        help="Optional path to a base allowlist file to compare against (forbids new entries and budget increases).",
    )
    parser.add_argument(
        "--max-lines",
        type=int,
        default=DEFAULT_MAX_LINES,
        help=f"Maximum allowed lines for non-allowlisted production .kt files (default: {DEFAULT_MAX_LINES}).",
    )
    parser.add_argument(
        "--write-allowlist",
        action="store_true",
        help="Ratchet the allowlist downward (lower budgets and remove stale entries; refuses increases without --allow-increase).",
    )
    parser.add_argument(
        "--allow-increase",
        action="store_true",
        help="Emergency override for --write-allowlist allowing budget increases or new entries.",
    )
    args = parser.parse_args(argv)
    repo_root = args.repo_root.resolve()
    allowlist_path = args.allowlist.resolve() if args.allowlist is not None else repo_root / ALLOWLIST_REL_PATH
    base_allowlist_path = args.base_allowlist.resolve() if args.base_allowlist is not None else None

    if args.write_allowlist:
        count, refused = write_allowlist_ratcheted(
            repo_root=repo_root,
            allowlist_path=allowlist_path,
            max_lines=args.max_lines,
            allow_increase=args.allow_increase,
        )
        if refused:
            for err in refused:
                sys.stderr.write(f"check_kotlin_file_size error: {err}\n")
            return 1
        print(
            f"[check_kotlin_file_size] Wrote {count} allowlisted file(s) exceeding "
            f"{args.max_lines} lines to {allowlist_path}."
        )
        return 0

    violations, total_files, allowlisted_count = check_kotlin_file_sizes(
        repo_root=repo_root,
        allowlist_path=allowlist_path,
        max_lines=args.max_lines,
        base_ref=args.base_ref,
        base_allowlist_path=base_allowlist_path,
    )
    if violations:
        for violation in violations:
            sys.stderr.write(f"check_kotlin_file_size error: {violation}\n")
        return 1

    print(
        f"[check_kotlin_file_size] OK: {total_files} production Kotlin file(s) checked against "
        f"{args.max_lines}-line ceiling ({allowlisted_count} legacy allowlisted file(s) within budget, 0 stale)."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
