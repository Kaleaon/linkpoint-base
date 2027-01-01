#!/usr/bin/env python3
"""Unit tests for tools/ci/audit_open_prs.py and .github/workflows/pr-audit.yml."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))
import audit_open_prs as audit  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[2]
PR_AUDIT_WORKFLOW_PATH = REPO_ROOT / ".github/workflows/pr-audit.yml"


def make_pr(**overrides: Any) -> audit.PullRequestSnapshot:
    number = overrides.get("number", 101)
    defaults: dict[str, Any] = {
        "node_id": f"PR_node_{number}",
        "number": number,
        "title": f"Feature PR #{number}",
        "url": f"https://github.com/Kaleaon/example/pull/{number}",
        "is_draft": False,
        "is_cross_repository": False,
        "mergeable": "MERGEABLE",
        "merge_state_status": "CLEAN",
        "base_ref_name": "main",
        "head_ref_name": f"feature/pr-{number}",
        "labels": (),
        "changed_files": ("src/a.txt", "src/b.txt"),
        "files_complete": True,
        "comments": (),
        "comments_complete": True,
        "review_decision": "",
        "latest_reviews": (),
        "reviews_complete": True,
        "author_login": "google-labs-stitch",
        "author_typename": "Bot",
    }
    defaults.update(overrides)
    return audit.PullRequestSnapshot(**defaults)


class RecordingClient:
    """In-memory fake GitHubClient recording all mutating API calls."""

    def __init__(self) -> None:
        self.calls: list[tuple[Any, ...]] = []

    def add_labels(self, pr_number: int, labels: tuple[str, ...]) -> None:
        self.calls.append(("add_labels", pr_number, list(labels)))

    def remove_label(self, pr_number: int, label: str) -> None:
        self.calls.append(("remove_label", pr_number, label))

    def create_comment(self, pr_number: int, body: str) -> None:
        self.calls.append(("create_comment", pr_number, body))

    def update_comment(self, comment_id: int, body: str) -> None:
        self.calls.append(("update_comment", comment_id, body))

    def close_pull_request(self, pull_request_id: str) -> bool:
        self.calls.append(("close_pull_request", pull_request_id))
        return True


class BotDetectionTest(unittest.TestCase):
    def test_graphql_bot_typename_detects_app_bots_without_bracket_suffix(self) -> None:
        self.assertTrue(audit.is_automated_bot_author("google-labs-stitch", "Bot"))
        self.assertTrue(audit.is_automated_bot_author("coderabbitai", "Bot"))
        self.assertTrue(audit.is_automated_bot_author("github-actions", "Bot"))
        self.assertTrue(audit.is_automated_bot_author("dependabot[bot]", ""))
        self.assertFalse(audit.is_automated_bot_author("Kaleaon", "User"))
        self.assertFalse(audit.is_automated_bot_author("", ""))

    def test_known_bot_logins_detected_without_typename(self) -> None:
        # Fallback ported from the intra-repo audit (#96): known automation
        # logins count as bots even when __typename is missing.
        for login in ("coderabbitai", "revyl", "google-labs-stitch", "renovate", "codecov"):
            self.assertTrue(audit.is_automated_bot_author(login, ""), login)
        self.assertFalse(audit.is_automated_bot_author("Kaleaon", "User"))
        self.assertFalse(audit.is_automated_bot_author("some-human", ""))
        self.assertFalse(audit.is_automated_bot_author("", ""))

    def test_graphql_queries_request_author_typename(self) -> None:
        for query in (
            audit.OPEN_PRS_GRAPHQL_QUERY,
            audit.PR_COMMENTS_PAGE_QUERY,
            audit.PR_LATEST_REVIEWS_PAGE_QUERY,
        ):
            self.assertIn("__typename", query)

    def test_human_comment_or_truncated_pagination_fails_closed(self) -> None:
        bot_only_pr = make_pr(
            changed_files=(),
            comments=(
                audit.ExistingComment(
                    database_id=1,
                    body="CodeRabbit summary",
                    author_login="coderabbitai",
                    author_typename="Bot",
                ),
                audit.ExistingComment(
                    database_id=2,
                    body="Automated fix attempt",
                    author_login="google-labs-stitch",
                    author_typename="Bot",
                ),
            ),
        )
        self.assertFalse(audit.has_human_review_or_comment(bot_only_pr))

        human_comment_pr = make_pr(
            changed_files=(),
            comments=(
                audit.ExistingComment(
                    database_id=3,
                    body="Please hold this open",
                    author_login="Kaleaon",
                    author_typename="User",
                ),
            ),
        )
        self.assertTrue(audit.has_human_review_or_comment(human_comment_pr))

        truncated_comments_pr = make_pr(changed_files=(), comments_complete=False)
        self.assertTrue(audit.has_human_review_or_comment(truncated_comments_pr))

        truncated_reviews_pr = make_pr(changed_files=(), reviews_complete=False)
        self.assertTrue(audit.has_human_review_or_comment(truncated_reviews_pr))


class ZeroDiffAutoCloseTest(unittest.TestCase):
    def test_linkpoint_base_91_and_92_flagged_as_zero_diff_closures(self) -> None:
        pr91 = make_pr(
            number=91,
            title="Migrate Apple HTTP transport from CFNetwork to NSURLSession",
            head_ref_name="stitch/migrate-apple-http-to-nsurlsession-jm1-15d74c84-d657-49f2-9e51-d6bf793666cc",
            changed_files=(),
            comments=(
                audit.ExistingComment(
                    database_id=8285182419,
                    body="Review skipped. Bot user detected.",
                    author_login="coderabbitai",
                    author_typename="Bot",
                ),
            ),
        )
        pr92 = make_pr(
            number=92,
            title="Fix native CI filter, macOS x64 task, and test failure diagnostics",
            head_ref_name="stitch/fix-native-ci-filter-and-test-diagnostics-jm0-644d8f53-ed10-4a8e-8659-dc74026b31e5",
            changed_files=(),
            comments=(
                audit.ExistingComment(
                    database_id=8285182420,
                    body="Review skipped. Bot user detected.",
                    author_login="coderabbitai",
                    author_typename="Bot",
                ),
            ),
        )

        client = RecordingClient()
        dry_results = audit.audit_pull_requests(
            client=client,
            pull_requests=[pr91, pr92],
            dry_run=True,
        )
        self.assertEqual(client.calls, [])
        self.assertEqual([r["number"] for r in dry_results], [91, 92])
        for result in dry_results:
            self.assertEqual(result["classification"], "zero-diff-close")
            self.assertTrue(result["should_close"])
            self.assertFalse(result["has_human_activity"])
            self.assertEqual(result["comment_action"], "create")

        apply_results = audit.audit_pull_requests(
            client=client,
            pull_requests=[pr91, pr92],
            dry_run=False,
        )
        self.assertTrue(all(r["should_close"] for r in apply_results))
        self.assertIn(("close_pull_request", pr91.node_id), client.calls)
        self.assertIn(("close_pull_request", pr92.node_id), client.calls)

    def test_zero_diff_pr_with_human_comment_or_opt_out_or_reopen_is_not_closed(self) -> None:
        pr_human = make_pr(
            number=201,
            changed_files=(),
            comments=(
                audit.ExistingComment(
                    database_id=10,
                    body="Keep this for reference",
                    author_login="Kaleaon",
                    author_typename="User",
                ),
            ),
        )
        pr_opt_out = make_pr(number=202, changed_files=(), labels=("keep-open",))
        pr_reopened = make_pr(
            number=203,
            changed_files=(),
            comments=(
                audit.ExistingComment(
                    database_id=11,
                    body=f"{audit.COMMENT_MARKER}\n{audit.AUTO_CLOSE_COMMENT_MARKER}\n#### Closed as Zero-Diff",
                    author_login="github-actions",
                    author_typename="Bot",
                ),
            ),
        )

        client = RecordingClient()
        results = audit.audit_pull_requests(
            client=client,
            pull_requests=[pr_human, pr_opt_out, pr_reopened],
            dry_run=False,
        )
        for result in results:
            self.assertEqual(result["classification"], "zero-diff-waiting")
            self.assertFalse(result["should_close"])
        self.assertFalse(any(call[0] == "close_pull_request" for call in client.calls))


class DuplicateDetectionAndDesignScenarioTest(unittest.TestCase):
    def test_high_overlap_jaccard_labels_and_comments_without_closing(self) -> None:
        pr_canon = make_pr(
            number=301,
            title="Implement feature A",
            changed_files=("a.kt", "b.kt", "c.kt", "d.kt"),
        )
        pr_dup = make_pr(
            number=302,
            title="Implement feature A (retry)",
            changed_files=("a.kt", "b.kt", "c.kt", "d.kt", "e.kt"),
        )
        # Jaccard = 4/5 = 0.80 >= 0.80
        client = RecordingClient()
        results = audit.audit_pull_requests(
            client=client,
            pull_requests=[pr_canon, pr_dup],
            dry_run=False,
            jaccard_threshold=0.80,
        )
        by_num = {r["number"]: r for r in results}
        self.assertEqual(by_num[301]["classification"], "clean")
        self.assertEqual(by_num[302]["classification"], "duplicate")
        self.assertEqual(by_num[302]["canonical_pr_number"], 301)
        self.assertFalse(by_num[302]["should_close"])
        self.assertIn(("add_labels", 302, [audit.LABEL_DUPLICATE_PR]), client.calls)
        self.assertTrue(
            any(
                call[0] == "create_comment"
                and call[1] == 302
                and "#301" in call[2]
                and "label-and-comment mode" in call[2]
                for call in client.calls
            )
        )
        self.assertFalse(any(call[0] == "close_pull_request" for call in client.calls))

    def test_linkpoint_design_dry_run_skips_364_excludes_sync_branches_and_flags_349_overlap(
        self,
    ) -> None:
        exclude_patterns = (
            "sync-android-contracts",
            "sync-react-linkpoint-todos",
            "sync-upstream-design-proposals",
            "sync/upstream-",
        )
        pr349 = make_pr(
            number=349,
            title="feat(tokens): upgrade to schema v7, wire skin-contracts.v2.json sync, and reconcile Stargate themes",
            head_ref_name="stitch/schema-v7-pipeline-v2-contract-sync-jm1-e2ca8cd7-5ad8-41af-9911-a7bff07f53af",
            changed_files=("docs/screen-catalog.json", "scripts/build-release-bundle.mjs"),
        )
        pr364 = make_pr(
            number=364,
            title="Add subtle Win95 horizontal titlebar gradient to React FloaterWindow preview",
            head_ref_name="stitch/win95-titlebar-gradients-tooltip-bevel-contrast-jm0-145523ff-d60f-4c38-a72f-b29148eb1e86",
            changed_files=(
                "docs/react/src/__tests__/sharedTabFloaterChrome.test.jsx",
                "docs/react/src/components/FloaterWindow.jsx",
            ),
        )
        pr365 = make_pr(
            number=365,
            title="Unify v1 declutter contract schema, provenance, and 3-repo sync",
            head_ref_name="stitch/unify-declutter-contract-3-repo-sync-jm1-8ad34591-24e3-45e2-8156-c594d6d05a73",
            changed_files=(
                "docs/declutter-contracts-schema.v1.json",
                "docs/screen-catalog.json",
                "scripts/sync-android-contracts.test.mjs",
                "tools/contracts-validator.mjs",
                "tools/contracts-validator.test.mjs",
            ),
        )
        pr_sync_contracts = make_pr(
            number=370,
            title="chore(contracts): sync upstream Android contract updates",
            head_ref_name="chore/sync-android-contracts",
            changed_files=("docs/screen-catalog.json", "scripts/build-release-bundle.mjs"),
        )
        pr_sync_todos = make_pr(
            number=371,
            title="chore(todo): sync React-Linkpoint upstream todos",
            head_ref_name="chore/sync-react-linkpoint-todos",
            changed_files=("docs/react-linkpoint-todo.md",),
        )
        pr_sync_upstream = make_pr(
            number=372,
            title="chore(design): upstream design proposals from Linkpoint-Android",
            head_ref_name="sync/upstream-linkpoint-android",
            changed_files=("docs/upstream-android-design-todo.md",),
        )

        client = RecordingClient()
        results = audit.audit_pull_requests(
            client=client,
            pull_requests=[pr349, pr364, pr365, pr_sync_contracts, pr_sync_todos, pr_sync_upstream],
            dry_run=True,
            jaccard_threshold=0.80,
            exclude_branch_patterns=exclude_patterns,
        )
        by_num = {r["number"]: r for r in results}

        # Sync branches are cleanly excluded and never match #349 even with identical files.
        for sync_num in (370, 371, 372):
            self.assertEqual(by_num[sync_num]["classification"], "skipped")
            self.assertTrue(by_num[sync_num]["is_excluded_branch"])
            self.assertFalse(by_num[sync_num]["is_duplicate"])
            self.assertFalse(by_num[sync_num]["should_close"])

        # React companion PR #364 is untouched.
        self.assertEqual(by_num[364]["classification"], "clean")
        self.assertFalse(by_num[364]["is_duplicate"])
        self.assertEqual(by_num[364]["partial_overlaps"], [])
        self.assertFalse(by_num[364]["should_close"])

        # Stale PR #349 flags its docs/screen-catalog.json overlap with #365.
        self.assertEqual(by_num[349]["classification"], "partial-overlap")
        self.assertTrue(
            any(
                ov["other_pr_number"] == 365
                and "docs/screen-catalog.json" in ov["overlapping_files"]
                for ov in by_num[349]["partial_overlaps"]
            )
        )

    def test_idempotency_and_cli_input_json_dry_run(self) -> None:
        pr1 = make_pr(number=401, changed_files=("a.txt", "b.txt"))
        pr2 = make_pr(number=402, changed_files=("a.txt", "b.txt"), labels=(audit.LABEL_DUPLICATE_PR,))
        dup_map, _ = audit.detect_duplicate_prs([pr1, pr2], jaccard_threshold=0.80)
        decision = audit.classify_pr(pr2, duplicate_info=dup_map[402])
        expected_body = audit.render_audit_comment(decision, pr2)
        assert expected_body is not None

        pr2_already_commented = make_pr(
            number=402,
            changed_files=("a.txt", "b.txt"),
            labels=(audit.LABEL_DUPLICATE_PR,),
            comments=(
                audit.ExistingComment(
                    database_id=99,
                    body=expected_body,
                    author_login="github-actions",
                    author_typename="Bot",
                ),
            ),
        )
        client = RecordingClient()
        audit.audit_pull_requests(
            client=client,
            pull_requests=[pr1, pr2_already_commented],
            dry_run=False,
        )
        self.assertEqual(client.calls, [])

        with tempfile.TemporaryDirectory() as tmpdir:
            fixture = Path(tmpdir) / "prs.json"
            out_path = Path(tmpdir) / "out.json"
            fixture.write_text(
                json.dumps(
                    [
                        {
                            "number": 91,
                            "title": "Empty PR",
                            "head_ref_name": "stitch/empty-jm0-11111111-2222-3333-4444-555555555555",
                            "changed_files": [],
                            "comments": [
                                {
                                    "database_id": 1,
                                    "body": "Bot comment",
                                    "author_login": "coderabbitai",
                                    "author_typename": "Bot",
                                }
                            ],
                        }
                    ]
                ),
                encoding="utf-8",
            )
            rc = audit.main(
                [
                    "--repo",
                    "Kaleaon/linkpoint-base",
                    "--input-json",
                    str(fixture),
                    "--json-out",
                    str(out_path),
                ]
            )
            self.assertEqual(rc, 0)
            written = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertTrue(written["dry_run"])
            self.assertEqual(written["results"][0]["classification"], "zero-diff-close")


class MergeQueueAndLegacyMarkerTest(unittest.TestCase):
    def test_merge_queue_pr_is_not_zero_diff_closed_and_is_preferred_canonical(self) -> None:
        self.assertIn("mergeQueueEntry", audit.OPEN_PRS_GRAPHQL_QUERY)
        queued_zero_diff = make_pr(number=201, changed_files=(), in_merge_queue=True)
        decision = audit.classify_pr(queued_zero_diff)
        self.assertFalse(decision.should_close)
        self.assertEqual(decision.classification, "zero-diff-waiting")

        plain = make_pr(number=202, title="Same change")
        queued = make_pr(number=203, title="Same change", in_merge_queue=True)
        duplicate_map, _ = audit.detect_duplicate_prs([plain, queued])
        self.assertNotIn(203, duplicate_map)
        self.assertEqual(duplicate_map[202].canonical_pr_number, 203)

    def test_legacy_comment_markers_are_recognized(self) -> None:
        legacy_close = audit.ExistingComment(
            database_id=42,
            body=(
                "<!-- linkpoint-pr-dedup-audit -->\n"
                "<!-- linkpoint-pr-dedup-audit-auto-closed -->\n"
                "#### Closed as Zero-Diff"
            ),
            author_login="github-actions",
            author_typename="Bot",
        )
        reopened = make_pr(number=204, changed_files=(), comments=(legacy_close,))
        self.assertTrue(audit.was_reopened_after_bot_closure(reopened))
        self.assertFalse(audit.classify_pr(reopened).should_close)
        existing = audit.find_existing_audit_comment(reopened)
        self.assertIsNotNone(existing)
        assert existing is not None
        self.assertEqual(existing.database_id, 42)


class WorkflowContractTest(unittest.TestCase):
    def test_pr_audit_workflow_exists_with_minimal_permissions_and_triggers(self) -> None:
        self.assertTrue(PR_AUDIT_WORKFLOW_PATH.is_file(), f"Missing {PR_AUDIT_WORKFLOW_PATH}")
        content = PR_AUDIT_WORKFLOW_PATH.read_text(encoding="utf-8")
        self.assertIn("pull_request:", content)
        self.assertIn("schedule:", content)
        self.assertIn("workflow_dispatch:", content)
        self.assertIn("contents: read", content)
        self.assertIn("pull-requests: write", content)
        self.assertNotIn("contents: write", content)
        self.assertNotIn("actions: write", content)
        self.assertIn("timeout-minutes: 10", content)
        self.assertIn("tools/ci/audit_open_prs.py", content)


if __name__ == "__main__":
    unittest.main()
