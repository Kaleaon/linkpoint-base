#!/usr/bin/env python3
"""Unit tests for tools/ci/check_kotlin_file_size.py."""

from __future__ import annotations

import io
import subprocess
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

from check_kotlin_file_size import (
    ALLOWLIST_HEADER,
    ALLOWLIST_REL_PATH,
    check_kotlin_file_sizes,
    compare_allowlist_against_base,
    discover_production_kotlin_roots,
    main,
    write_allowlist,
    write_allowlist_ratcheted,
)


def _write_kt(root: Path, rel_path: str, line_count: int) -> None:
    target = root / rel_path
    target.parent.mkdir(parents=True, exist_ok=True)
    body = "\n".join(f"// line {i}" for i in range(1, line_count + 1)) + "\n"
    target.write_text(body, encoding="utf-8")


def _write_allowlist_file(root: Path, entries: list[str]) -> Path:
    allowlist = root / ALLOWLIST_REL_PATH
    allowlist.parent.mkdir(parents=True, exist_ok=True)
    allowlist.write_text(ALLOWLIST_HEADER + "".join(f"{line}\n" for line in entries), encoding="utf-8")
    return allowlist


class CheckKotlinFileSizeTest(unittest.TestCase):
    def test_discovers_kmp_production_roots_and_ignores_test_roots(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/A.kt", 10)
            _write_kt(root, "src/androidMain/kotlin/app/linkpoint/core/B.kt", 10)
            _write_kt(root, "src/appleMain/kotlin/app/linkpoint/core/C.kt", 10)
            _write_kt(root, "src/linuxMain/kotlin/app/linkpoint/core/D.kt", 10)
            _write_kt(root, "src/commonTest/kotlin/app/linkpoint/core/ATest.kt", 500)
            _write_kt(root, "src/jvmTest/kotlin/app/linkpoint/core/BTest.kt", 500)
            _write_kt(root, "src/linuxX64Test/kotlin/app/linkpoint/core/CTest.kt", 500)

            discovered = [p.as_posix() for p in discover_production_kotlin_roots(root)]
            self.assertEqual(
                discovered,
                [
                    "src/androidMain/kotlin",
                    "src/appleMain/kotlin",
                    "src/commonMain/kotlin",
                    "src/linuxMain/kotlin",
                ],
            )

    def test_passes_when_all_files_within_ceiling_and_allowlist_budgets(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/Models.kt", 120)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/LegacyBig.kt", 250)
            _write_allowlist_file(
                root,
                ["src/commonMain/kotlin/app/linkpoint/core/LegacyBig.kt 250"],
            )

            violations, total_files, allowlisted = check_kotlin_file_sizes(root, max_lines=200)
            self.assertEqual(violations, [])
            self.assertEqual(total_files, 2)
            self.assertEqual(allowlisted, 1)

    def test_rejects_unlisted_oversized_main_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/NewBig.kt", 205)
            _write_allowlist_file(root, [])

            violations, _, _ = check_kotlin_file_sizes(root, max_lines=200)
            self.assertEqual(len(violations), 1)
            self.assertIn("NewBig.kt", violations[0])
            self.assertIn("exceeds the 200-line ceiling", violations[0])

    def test_rejects_allowlisted_file_growing_past_budget(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/ViewerSession.kt", 260)
            _write_allowlist_file(
                root,
                ["src/commonMain/kotlin/app/linkpoint/core/ViewerSession.kt 250"],
            )

            violations, _, _ = check_kotlin_file_sizes(root, max_lines=200)
            self.assertEqual(len(violations), 1)
            self.assertIn("ViewerSession.kt", violations[0])
            self.assertIn("ratchet budget of 250", violations[0])

    def test_rejects_stale_allowlist_entry_when_file_shrinks_below_ceiling(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/Models.kt", 180)
            _write_allowlist_file(
                root,
                ["src/commonMain/kotlin/app/linkpoint/core/Models.kt 300"],
            )

            violations, _, _ = check_kotlin_file_sizes(root, max_lines=200)
            self.assertEqual(len(violations), 1)
            self.assertIn("stale allowlist entry", violations[0])
            self.assertIn("Models.kt", violations[0])

    def test_rejects_stale_allowlist_entry_for_deleted_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_allowlist_file(
                root,
                ["src/commonMain/kotlin/app/linkpoint/core/Deleted.kt 300"],
            )

            violations, _, _ = check_kotlin_file_sizes(root, max_lines=200)
            self.assertEqual(len(violations), 1)
            self.assertIn("file no longer exists", violations[0])

    def test_ignores_test_source_sets(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_kt(root, "src/commonTest/kotlin/app/linkpoint/core/HugeTest.kt", 500)
            _write_kt(root, "src/jvmTest/kotlin/app/linkpoint/core/HugeJvmTest.kt", 500)
            _write_allowlist_file(root, [])

            violations, total_files, _ = check_kotlin_file_sizes(root, max_lines=200)
            self.assertEqual(violations, [])
            self.assertEqual(total_files, 0)

    def test_write_allowlist_and_cli_exit_codes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/Small.kt", 50)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/Big.kt", 240)
            allowlist = root / ALLOWLIST_REL_PATH
            allowlist.parent.mkdir(parents=True, exist_ok=True)

            written = write_allowlist(root, allowlist, max_lines=200)
            self.assertEqual(written, 1)

            out = io.StringIO()
            err = io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--repo-root", str(root), "--max-lines", "200"])
            self.assertEqual(code, 0)
            self.assertIn("OK:", out.getvalue())
            self.assertEqual(err.getvalue(), "")

    def test_compare_allowlist_against_base_rejects_increases_and_new_entries(self) -> None:
        base = {
            "src/commonMain/kotlin/app/linkpoint/core/LegacyA.kt": 250,
            "src/commonMain/kotlin/app/linkpoint/core/LegacyB.kt": 300,
        }
        current = {
            "src/commonMain/kotlin/app/linkpoint/core/LegacyA.kt": 260,
            "src/commonMain/kotlin/app/linkpoint/core/LegacyB.kt": 280,
            "src/commonMain/kotlin/app/linkpoint/core/NewBig.kt": 210,
        }
        violations = compare_allowlist_against_base(current, base, base_label="main")
        self.assertEqual(len(violations), 2)
        self.assertTrue(any("LegacyA.kt" in v and "increased from 250" in v for v in violations))
        self.assertTrue(any("NewBig.kt" in v and "new allowlist entry" in v for v in violations))

    def test_compare_allowlist_against_base_allows_shrinking_and_removal(self) -> None:
        base = {
            "src/commonMain/kotlin/app/linkpoint/core/LegacyA.kt": 250,
            "src/commonMain/kotlin/app/linkpoint/core/LegacyB.kt": 300,
        }
        current = {
            "src/commonMain/kotlin/app/linkpoint/core/LegacyA.kt": 220,
        }
        self.assertEqual(compare_allowlist_against_base(current, base, base_label="main"), [])

    def test_base_ref_git_comparison_blocks_budget_raise_and_new_entry_and_allows_shrink(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            subprocess.run(["git", "-C", str(root), "init"], check=True, capture_output=True)
            subprocess.run(["git", "-C", str(root), "config", "user.email", "test@example.com"], check=True)
            subprocess.run(["git", "-C", str(root), "config", "user.name", "Test"], check=True)

            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/BigA.kt", 250)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/BigB.kt", 240)
            _write_allowlist_file(
                root,
                [
                    "src/commonMain/kotlin/app/linkpoint/core/BigA.kt 250",
                    "src/commonMain/kotlin/app/linkpoint/core/BigB.kt 240",
                ],
            )
            subprocess.run(["git", "-C", str(root), "add", "."], check=True)
            subprocess.run(["git", "-C", str(root), "commit", "-m", "base"], check=True, capture_output=True)
            base_sha = subprocess.run(
                ["git", "-C", str(root), "rev-parse", "HEAD"],
                check=True,
                capture_output=True,
                text=True,
            ).stdout.strip()

            # 1. Lowering budget & removing shrunk file passes against base_sha
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/BigA.kt", 230)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/BigB.kt", 190)
            _write_allowlist_file(
                root,
                ["src/commonMain/kotlin/app/linkpoint/core/BigA.kt 230"],
            )
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--repo-root", str(root), "--max-lines", "200", "--base-ref", base_sha])
            self.assertEqual(code, 0, err.getvalue())

            # 2. Raising BigA budget above base_sha fails
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/BigA.kt", 265)
            _write_allowlist_file(
                root,
                ["src/commonMain/kotlin/app/linkpoint/core/BigA.kt 265"],
            )
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--repo-root", str(root), "--max-lines", "200", "--base-ref", base_sha])
            self.assertEqual(code, 1)
            self.assertIn("allowlist budget increased from 250", err.getvalue())

            # 3. Adding a brand-new allowlist entry fails
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/BigA.kt", 250)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/NewBig.kt", 220)
            _write_allowlist_file(
                root,
                [
                    "src/commonMain/kotlin/app/linkpoint/core/BigA.kt 250",
                    "src/commonMain/kotlin/app/linkpoint/core/NewBig.kt 220",
                ],
            )
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--repo-root", str(root), "--max-lines", "200", "--base-ref", base_sha])
            self.assertEqual(code, 1)
            self.assertIn("new allowlist entry", err.getvalue())
            self.assertIn("NewBig.kt", err.getvalue())

    def test_write_allowlist_only_lowers_and_removes_unless_override_passed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/Grew.kt", 270)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/Shrunk.kt", 220)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/NowSmall.kt", 180)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/NewBig.kt", 215)
            allowlist = _write_allowlist_file(
                root,
                [
                    "src/commonMain/kotlin/app/linkpoint/core/Grew.kt 250",
                    "src/commonMain/kotlin/app/linkpoint/core/NowSmall.kt 230",
                    "src/commonMain/kotlin/app/linkpoint/core/Shrunk.kt 260",
                ],
            )

            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--repo-root", str(root), "--max-lines", "200", "--write-allowlist"])
            self.assertEqual(code, 1)
            self.assertIn("refusing to increase allowlist budget from 250 to 270", err.getvalue())
            self.assertIn("refusing to add new allowlist entry", err.getvalue())

            content = allowlist.read_text(encoding="utf-8")
            self.assertIn("Grew.kt 250", content)
            self.assertNotIn("Grew.kt 270", content)
            self.assertIn("Shrunk.kt 220", content)
            self.assertNotIn("NowSmall.kt", content)
            self.assertNotIn("NewBig.kt", content)

            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/Grew.kt", 240)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/NewBig.kt", 150)
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--repo-root", str(root), "--max-lines", "200", "--write-allowlist"])
            self.assertEqual(code, 0, err.getvalue())
            self.assertIn("Grew.kt 240", allowlist.read_text(encoding="utf-8"))

            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/Grew.kt", 280)
            _write_kt(root, "src/commonMain/kotlin/app/linkpoint/core/NewBig.kt", 215)
            count, refused = write_allowlist_ratcheted(root, allowlist, max_lines=200, allow_increase=True)
            self.assertEqual(refused, [])
            self.assertEqual(count, 3)
            override_content = allowlist.read_text(encoding="utf-8")
            self.assertIn("Grew.kt 280", override_content)
            self.assertIn("NewBig.kt 215", override_content)


if __name__ == "__main__":
    unittest.main()
