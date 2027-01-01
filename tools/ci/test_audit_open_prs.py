#!/usr/bin/env python3
"""Unit tests for tools/ci/audit_open_prs.py and .github/workflows/pr-audit.yml."""

from __future__ import annotations

import io
import json
import os
import re
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

from audit_open_prs import (
    AUTO_CLOSE_COMMENT_MARKER,
    COMMENT_MARKER,
    LABEL_DUPLICATE_PR,
    OPEN_PRS_QUERY,
    PR_COMMENTS_PAGE_QUERY,
    PR_REVIEWS_PAGE_QUERY,
    CommentRecord,
    PullRequestSnapshot,
    ReviewRecord,
    compute_file_jaccard,
    detect_duplicate_prs,
    evaluate_zero_diff_closure,
    execute_action_plans,
    has_human_activity,
    is_bot_author,
    main,
    parse_pr_node,
    plan_pr_actions,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
WORKFLOW_PATH = REPO_ROOT / ".github" / "workflows" / "pr-audit.yml"


def _make_pr(
    number: int,
    *,
    title: str = "Update protocol codec",
    base_ref_name: str = "main",
    head_ref_name: str | None = None,
    is_draft: bool = False,
    is_cross_repository: bool = False,
    mergeable: str = "MERGEABLE",
    merge_state_status: str = "CLEAN",
    review_decision: str = "",
    in_merge_queue: bool = False,
    labels: tuple[str, ...] = (),
    changed_files: tuple[str, ...] = ("src/commonMain/kotlin/A.kt",),
    files_complete: bool = True,
    comments: tuple[CommentRecord, ...] = (),
    comments_complete: bool = True,
    latest_reviews: tuple[ReviewRecord, ...] = (),
    reviews_complete: bool = True,
) -> PullRequestSnapshot:
    return PullRequestSnapshot(
        number=number,
        title=title,
        url=f"https://github.com/Kaleaon/linkpoint-base/pull/{number}",
        base_ref_name=base_ref_name,
        head_ref_name=head_ref_name or f"feature/pr-{number}",
        is_draft=is_draft,
        is_cross_repository=is_cross_repository,
        mergeable=mergeable,
        merge_state_status=merge_state_status,
        review_decision=review_decision,
        in_merge_queue=in_merge_queue,
        labels=frozenset(labels),
        changed_files=changed_files,
        files_complete=files_complete,
        comments=comments,
        comments_complete=comments_complete,
        latest_reviews=latest_reviews,
        reviews_complete=reviews_complete,
    )


class BotDetectionTest(unittest.TestCase):
    def test_graphql_queries_request_author_typename_and_login(self) -> None:
        for query_name, query in (
            ("OPEN_PRS_QUERY", OPEN_PRS_QUERY),
            ("PR_COMMENTS_PAGE_QUERY", PR_COMMENTS_PAGE_QUERY),
            ("PR_REVIEWS_PAGE_QUERY", PR_REVIEWS_PAGE_QUERY),
        ):
            with self.subTest(query=query_name):
                self.assertRegex(
                    query,
                    r"author\s*\{\s*__typename\s+login\s*\}",
                    f"{query_name} must query author {{ __typename login }}",
                )

    def test_bot_typename_detects_github_apps_without_bot_suffix(self) -> None:
        for login in ("coderabbitai", "revyl", "google-labs-stitch", "custom-ci-app"):
            with self.subTest(login=login):
                self.assertTrue(is_bot_author(login, "Bot"))

    def test_bot_suffix_and_known_logins_detected_without_typename(self) -> None:
        self.assertTrue(is_bot_author("dependabot[bot]", ""))
        self.assertTrue(is_bot_author("github-actions", ""))
        self.assertTrue(is_bot_author("coderabbitai", ""))
        self.assertTrue(is_bot_author("revyl", ""))
        self.assertTrue(is_bot_author("google-labs-stitch", ""))

    def test_human_and_unknown_authors_fail_closed(self) -> None:
        self.assertFalse(is_bot_author("Kaleaon", "User"))
        self.assertFalse(is_bot_author("octocat", ""))
        self.assertFalse(is_bot_author("", ""))
        self.assertFalse(is_bot_author("deleted-user", "Mannequin"))

    def test_has_human_activity_ignores_bot_comments_and_reviews(self) -> None:
        pr = _make_pr(
            91,
            changed_files=(),
            comments=(
                CommentRecord(1, "Summary by CodeRabbit", "coderabbitai", "Bot"),
                CommentRecord(2, "Revyl preview ready", "revyl", "Bot"),
                CommentRecord(3, "Stitch update", "google-labs-stitch", "Bot"),
            ),
            latest_reviews=(
                ReviewRecord("COMMENTED", "coderabbitai", "Bot"),
            ),
        )
        self.assertFalse(has_human_activity(pr))

    def test_has_human_activity_detects_human_comment_review_or_truncation(self) -> None:
        pr_human_comment = _make_pr(
            91,
            changed_files=(),
            comments=(CommentRecord(1, "Hold on, let's check this", "Kaleaon", "User"),),
        )
        self.assertTrue(has_human_activity(pr_human_comment))

        pr_human_review = _make_pr(
            92,
            changed_files=(),
            latest_reviews=(ReviewRecord("COMMENTED", "Kaleaon", "User"),),
        )
        self.assertTrue(has_human_activity(pr_human_review))

        pr_truncated_comments = _make_pr(93, changed_files=(), comments_complete=False)
        self.assertTrue(has_human_activity(pr_truncated_comments))

        pr_truncated_reviews = _make_pr(94, changed_files=(), reviews_complete=False)
        self.assertTrue(has_human_activity(pr_truncated_reviews))


class ZeroDiffClosureTest(unittest.TestCase):
    def test_closes_non_draft_zero_diff_pr_with_only_bot_comments(self) -> None:
        pr91 = _make_pr(
            91,
            title="Migrate Apple HTTP to NSURLSession",
            changed_files=(),
            comments=(
                CommentRecord(101, "CodeRabbit walkthrough", "coderabbitai", "Bot"),
                CommentRecord(102, "Stitch run complete", "google-labs-stitch", "Bot"),
            ),
        )
        reason = evaluate_zero_diff_closure(pr91)
        self.assertIsNotNone(reason)
        self.assertIn("0 changed files", reason or "")

        plans = plan_pr_actions([pr91])
        self.assertEqual(len(plans), 1)
        self.assertTrue(plans[0].should_close)
        self.assertEqual(plans[0].comment_action, "create")
        self.assertIn(COMMENT_MARKER, plans[0].comment_body or "")
        self.assertIn(AUTO_CLOSE_COMMENT_MARKER, plans[0].comment_body or "")

    def test_blocks_zero_diff_closure_on_human_comment_draft_fork_opt_out_or_reopen(self) -> None:
        cases = [
            (
                "human comment",
                _make_pr(
                    10,
                    changed_files=(),
                    comments=(CommentRecord(1, "Keep for reference", "Kaleaon", "User"),),
                ),
            ),
            ("draft PR", _make_pr(11, changed_files=(), is_draft=True)),
            ("cross-repo fork", _make_pr(12, changed_files=(), is_cross_repository=True)),
            ("opt-out label", _make_pr(13, changed_files=(), labels=("keep-open",))),
            ("truncated files", _make_pr(14, changed_files=(), files_complete=False)),
            ("non-main base", _make_pr(15, changed_files=(), base_ref_name="release/0.1")),
            (
                "reopened after bot closure",
                _make_pr(
                    16,
                    changed_files=(),
                    comments=(
                        CommentRecord(
                            55,
                            f"{COMMENT_MARKER}\n{AUTO_CLOSE_COMMENT_MARKER}\nClosed.",
                            "github-actions",
                            "Bot",
                        ),
                    ),
                ),
            ),
        ]
        for label, pr in cases:
            with self.subTest(case=label):
                self.assertIsNone(evaluate_zero_diff_closure(pr))


class DuplicateDetectionTest(unittest.TestCase):
    def test_jaccard_threshold_flags_high_overlap_in_label_and_comment_mode(self) -> None:
        files_a = ("src/a.kt", "src/b.kt", "src/c.kt", "src/d.kt")
        files_b = ("src/a.kt", "src/b.kt", "src/c.kt", "src/d.kt", "src/e.kt")
        jaccard, overlap = compute_file_jaccard(frozenset(files_a), frozenset(files_b))
        self.assertAlmostEqual(jaccard, 0.80)
        self.assertEqual(overlap, 4)

        pr_canon = _make_pr(88, title="Fix Apple HTTP", changed_files=files_a)
        pr_dup = _make_pr(89, title="Refactor Apple HTTP transport", changed_files=files_b)

        plans = plan_pr_actions([pr_canon, pr_dup])
        by_num = {p.pr_number: p for p in plans}

        self.assertIsNone(by_num[88].duplicate_info)
        self.assertEqual(by_num[88].labels_to_add, ())
        self.assertEqual(by_num[88].comment_action, "none")
        self.assertFalse(by_num[88].should_close)

        self.assertIsNotNone(by_num[89].duplicate_info)
        assert by_num[89].duplicate_info is not None
        self.assertEqual(by_num[89].duplicate_info.canonical_pr_number, 88)
        self.assertEqual(by_num[89].labels_to_add, (LABEL_DUPLICATE_PR,))
        self.assertEqual(by_num[89].comment_action, "create")
        self.assertIn("#88", by_num[89].comment_body or "")
        self.assertIn("Jaccard 0.80", by_num[89].comment_body or "")
        # Label-and-comment mode MUST NOT auto-close non-empty overlaps.
        self.assertFalse(by_num[89].should_close)

    def test_single_file_exact_overlap_flagged_while_partial_below_threshold_not_flagged(self) -> None:
        pr1 = _make_pr(101, title="Update A", changed_files=("src/One.kt",))
        pr2 = _make_pr(102, title="Update B", changed_files=("src/One.kt",))
        pr3 = _make_pr(103, title="Update C", changed_files=("src/One.kt", "src/Two.kt"))

        dup_map = detect_duplicate_prs([pr1, pr2, pr3], jaccard_threshold=0.80)
        self.assertIn(102, dup_map)
        self.assertEqual(dup_map[102].canonical_pr_number, 101)
        self.assertNotIn(103, dup_map)

    def test_idempotent_comment_update_and_label_cleanup(self) -> None:
        pr1 = _make_pr(201, title="Feature X", changed_files=("src/X.kt",))
        pr2 = _make_pr(202, title="Feature X copy", changed_files=("src/X.kt",))

        first_plans = {p.pr_number: p for p in plan_pr_actions([pr1, pr2])}
        posted_body = first_plans[202].comment_body or ""
        self.assertEqual(first_plans[202].comment_action, "create")

        # Second run with identical comment and label already present -> complete no-op.
        pr2_existing = _make_pr(
            202,
            title="Feature X copy",
            changed_files=("src/X.kt",),
            labels=(LABEL_DUPLICATE_PR,),
            comments=(CommentRecord(777, posted_body, "github-actions", "Bot"),),
        )
        second_plans = {p.pr_number: p for p in plan_pr_actions([pr1, pr2_existing])}
        self.assertEqual(second_plans[202].labels_to_add, ())
        self.assertEqual(second_plans[202].comment_action, "none")

        # When overlap resolves, remove bot-managed duplicate-pr label.
        pr2_diverged = _make_pr(
            202,
            title="Unrelated Y",
            changed_files=("src/Y.kt",),
            labels=(LABEL_DUPLICATE_PR,),
            comments=(CommentRecord(777, posted_body, "github-actions", "Bot"),),
        )
        third_plans = {p.pr_number: p for p in plan_pr_actions([pr1, pr2_diverged])}
        self.assertEqual(third_plans[202].labels_to_remove, (LABEL_DUPLICATE_PR,))

    def test_fork_isolation_and_excluded_branch_prefixes(self) -> None:
        same_repo_pr = _make_pr(301, title="Fix bug", changed_files=("src/A.kt",))
        fork_pr = _make_pr(
            302,
            title="Fix bug",
            changed_files=("src/A.kt",),
            is_cross_repository=True,
        )
        self.assertEqual(detect_duplicate_prs([same_repo_pr, fork_pr]), {})

        sync_pr = _make_pr(
            303,
            title="Sync contracts",
            head_ref_name="sync-android-contracts",
            changed_files=("src/A.kt",),
        )
        self.assertEqual(
            detect_duplicate_prs(
                [same_repo_pr, sync_pr],
                excluded_branch_prefixes=("sync-android-contracts",),
            ),
            {},
        )

    def test_single_pr_mode_compares_against_all_open_prs(self) -> None:
        pr1 = _make_pr(401, title="First", changed_files=("src/Shared.kt",))
        pr2 = _make_pr(402, title="Second", changed_files=("src/Shared.kt",))

        plans = plan_pr_actions([pr1, pr2], target_pr_number=402)
        self.assertEqual([p.pr_number for p in plans], [402])
        self.assertIsNotNone(plans[0].duplicate_info)
        assert plans[0].duplicate_info is not None
        self.assertEqual(plans[0].duplicate_info.canonical_pr_number, 401)


class CliAndFixtureDryRunTest(unittest.TestCase):
    def test_dry_run_fixture_flags_linkpoint_base_91_and_92_without_mutating(self) -> None:
        fixture = {
            "pullRequests": [
                {
                    "number": 91,
                    "title": "Migrate Apple HTTP to NSURLSession",
                    "url": "https://github.com/Kaleaon/linkpoint-base/pull/91",
                    "baseRefName": "main",
                    "headRefName": "stitch/migrate-apple-http-jm0-11111111-1111-1111-1111-111111111111",
                    "isDraft": False,
                    "isCrossRepository": False,
                    "files": {"pageInfo": {"hasNextPage": False}, "nodes": []},
                    "comments": {
                        "pageInfo": {"hasNextPage": False},
                        "nodes": [
                            {
                                "databaseId": 1,
                                "body": "CodeRabbit summary",
                                "author": {"__typename": "Bot", "login": "coderabbitai"},
                            }
                        ],
                    },
                    "latestReviews": {"pageInfo": {"hasNextPage": False}, "nodes": []},
                },
                {
                    "number": 92,
                    "title": "Migrate Apple HTTP to NSURLSession",
                    "url": "https://github.com/Kaleaon/linkpoint-base/pull/92",
                    "baseRefName": "main",
                    "headRefName": "stitch/migrate-apple-http-jm0-22222222-2222-2222-2222-222222222222",
                    "isDraft": False,
                    "isCrossRepository": False,
                    "files": {"pageInfo": {"hasNextPage": False}, "nodes": []},
                    "comments": {
                        "pageInfo": {"hasNextPage": False},
                        "nodes": [
                            {
                                "databaseId": 2,
                                "body": "Automated check",
                                "author": {"__typename": "Bot", "login": "google-labs-stitch"},
                            }
                        ],
                    },
                    "latestReviews": {"pageInfo": {"hasNextPage": False}, "nodes": []},
                },
            ]
        }
        with tempfile.TemporaryDirectory() as tmp:
            fixture_path = Path(tmp) / "prs.json"
            summary_path = Path(tmp) / "summary.md"
            fixture_path.write_text(json.dumps(fixture), encoding="utf-8")

            stdout = io.StringIO()
            with (
                mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(summary_path)}),
                redirect_stdout(stdout),
            ):
                rc = main(
                    [
                        "--repo",
                        "Kaleaon/linkpoint-base",
                        "--input-json",
                        str(fixture_path),
                        "--dry-run",
                    ]
                )
            self.assertEqual(rc, 0)
            out_text = stdout.getvalue()
            self.assertIn("[DRY-RUN] [PR #91] Auto-close zero-diff PR", out_text)
            self.assertIn("[DRY-RUN] [PR #92] Auto-close zero-diff PR", out_text)
            summary_text = summary_path.read_text(encoding="utf-8")
            self.assertIn("Zero-diff closures**: 2", summary_text)
            self.assertIn("#91", summary_text)
            self.assertIn("#92", summary_text)

    def test_execute_action_plans_calls_client_in_apply_mode_only(self) -> None:
        pr = _make_pr(91, changed_files=())
        plans = plan_pr_actions([pr])
        fake_client = mock.MagicMock()

        execute_action_plans(plans, fake_client, dry_run=True)
        fake_client.create_comment.assert_not_called()
        fake_client.close_pr.assert_not_called()

        execute_action_plans(plans, fake_client, dry_run=False)
        fake_client.create_comment.assert_called_once()
        fake_client.close_pr.assert_called_once_with(91)

    def test_parse_pr_node_handles_null_author(self) -> None:
        node = {
            "number": 50,
            "title": "Ghost author PR",
            "url": "https://github.com/Kaleaon/linkpoint-base/pull/50",
            "author": None,
            "files": {"pageInfo": {"hasNextPage": False}, "nodes": []},
            "comments": {
                "pageInfo": {"hasNextPage": False},
                "nodes": [{"databaseId": 1, "body": "Hi", "author": None}],
            },
            "latestReviews": {"pageInfo": {"hasNextPage": False}, "nodes": []},
        }
        pr = parse_pr_node(node)
        self.assertTrue(has_human_activity(pr))


class WorkflowGuardrailsTest(unittest.TestCase):
    def test_pr_audit_workflow_exists_and_meets_security_and_trigger_guardrails(self) -> None:
        self.assertTrue(WORKFLOW_PATH.is_file(), f"Missing workflow: {WORKFLOW_PATH}")
        content = WORKFLOW_PATH.read_text(encoding="utf-8")

        # Triggers: pull_request, schedule, workflow_dispatch
        self.assertRegex(content, r"(?m)^  pull_request:")
        self.assertRegex(content, r"(?m)^  schedule:")
        self.assertRegex(content, r"(?m)^  workflow_dispatch:")

        # All GitHub Actions `uses:` references must be pinned to 40-char hex commit SHAs.
        uses_refs = re.findall(r"^\s*-?\s*uses:\s*([^\s#]+)", content, flags=re.MULTILINE)
        self.assertGreater(len(uses_refs), 0, "Workflow must use at least one action")
        for ref in uses_refs:
            with self.subTest(uses=ref):
                self.assertRegex(
                    ref,
                    r"^[^@]+@[0-9a-f]{40}$",
                    f"Action reference must be pinned to a 40-char commit SHA: {ref}",
                )

        # Checkout must disable credential persistence.
        self.assertIn("persist-credentials: false", content)

        # Permissions must stay minimal: contents: read and pull-requests: write only.
        self.assertIn("contents: read", content)
        self.assertIn("pull-requests: write", content)
        self.assertNotIn("contents: write", content)
        self.assertNotIn("actions: write", content)
        self.assertNotIn("write-all", content)

        # Strictly intra-repo invocation with Jaccard 0.80.
        self.assertIn('--repo "${GITHUB_REPOSITORY}"', content)
        self.assertIn("--jaccard-threshold 0.80", content)

        # If PyYAML is available, verify strict YAML parsing as well.
        try:
            import yaml  # type: ignore[import-untyped]
        except ImportError:
            return
        parsed = yaml.safe_load(content)
        self.assertIsInstance(parsed, dict)
        triggers = parsed.get("on") or parsed.get(True)
        self.assertIsInstance(triggers, dict)
        for trigger in ("pull_request", "schedule", "workflow_dispatch"):
            self.assertIn(trigger, triggers)


if __name__ == "__main__":
    unittest.main()
