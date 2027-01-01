#!/usr/bin/env python3
"""Intra-repository PR deduplication and zero-diff cleanup audit for linkpoint-base.

Compares open pull requests strictly within a single GitHub repository:
- Auto-closes non-draft, same-repo, zero-diff PRs targeting the base branch
  when they have no human comments or reviews, no opt-out labels, and were
  not reopened after a prior bot closure.
- Labels (``duplicate-pr``) and posts a single idempotent comparison comment
  on non-empty high-overlap PRs (Jaccard file overlap >= 0.80, identical
  normalized title, or shared ``stitch/<slug>`` branch slug) in
  label-and-comment mode (never auto-closing non-empty overlaps).
- Queries GraphQL ``author { __typename login }`` on comments and reviews so
  automated bot accounts (``coderabbitai``, ``revyl``, ``google-labs-stitch``,
  ``dependabot``, ``github-actions``, etc.) do not block zero-diff cleanup.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Iterable, Mapping, Sequence

DEFAULT_BASE_BRANCH = "main"
DEFAULT_JACCARD_THRESHOLD = 0.80
DEFAULT_MIN_OVERLAPPING_FILES = 1
DEFAULT_API_BASE = "https://api.github.com"
MAX_PAGINATION_PAGES = 20

LABEL_DUPLICATE_PR = "duplicate-pr"
MANAGED_LABELS: dict[str, dict[str, str]] = {
    LABEL_DUPLICATE_PR: {
        "color": "cfd3d7",
        "description": "Pull request duplicates an open canonical pull request",
    },
}

AUTO_CLOSE_OPT_OUT_LABELS: frozenset[str] = frozenset(
    {
        "keep-open",
        "keep-draft",
        "do-not-close",
        "no-auto-close",
    }
)

COMMENT_MARKER = "<!-- linkpoint-pr-dedup-audit -->"
AUTO_CLOSE_COMMENT_MARKER = "<!-- linkpoint-pr-dedup-audit-auto-closed -->"

AUDIT_BOT_LOGINS: frozenset[str] = frozenset(
    {
        "github-actions",
        "github-actions[bot]",
    }
)

KNOWN_BOT_LOGINS: frozenset[str] = frozenset(
    {
        "github-actions",
        "github-actions[bot]",
        "dependabot",
        "dependabot[bot]",
        "coderabbitai",
        "coderabbitai[bot]",
        "revyl",
        "revyl[bot]",
        "google-labs-stitch",
        "google-labs-stitch[bot]",
        "renovate",
        "renovate[bot]",
        "codecov",
        "codecov[bot]",
    }
)

_STITCH_BRANCH_SLUG_RE = re.compile(
    r"^(?:refs/heads/)?stitch/([a-z0-9][a-z0-9._-]*?)-jm\d+-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
    re.IGNORECASE,
)
_DUPLICATE_TITLE_PREFIX_RE = re.compile(
    r"^(?:[\[(]\s*(?:wip|draft)\s*[\])]\s*|(?:wip|draft)\s*[:\-–—]\s*|wip\s+)",
    re.IGNORECASE,
)
_REPLACES_PR_SUFFIX_RE = re.compile(
    r"(?:\s*[\[(]\s*(?:replaces|supersedes)\s+#(\d+)\s*[\])]|\s*(?:[:\-–—]\s*|\s+)(?:replaces|supersedes)\s+#(\d+)|^(?:replaces|supersedes)\s+#(\d+))\s*$",
    re.IGNORECASE,
)

OPEN_PRS_QUERY = """
query($owner: String!, $name: String!, $cursor: String) {
  repository(owner: $owner, name: $name) {
    pullRequests(
      states: OPEN
      first: 50
      after: $cursor
      orderBy: {field: CREATED_AT, direction: ASC}
    ) {
      pageInfo {
        hasNextPage
        endCursor
      }
      nodes {
        id
        number
        title
        url
        updatedAt
        author {
          __typename
          login
        }
        isDraft
        isCrossRepository
        mergeable
        mergeStateStatus
        reviewDecision
        baseRefName
        headRefName
        mergeQueueEntry {
          position
          state
        }
        labels(first: 100) {
          nodes {
            name
          }
        }
        files(first: 100) {
          pageInfo {
            hasNextPage
            endCursor
          }
          nodes {
            path
          }
        }
        latestReviews(first: 100) {
          pageInfo {
            hasNextPage
            endCursor
          }
          nodes {
            state
            author {
              __typename
              login
            }
          }
        }
        comments(first: 100) {
          pageInfo {
            hasNextPage
            endCursor
          }
          nodes {
            id
            databaseId
            body
            createdAt
            author {
              __typename
              login
            }
          }
        }
      }
    }
  }
}
"""

PR_FILES_PAGE_QUERY = """
query($id: ID!, $cursor: String!) {
  node(id: $id) {
    ... on PullRequest {
      files(first: 100, after: $cursor) {
        pageInfo {
          hasNextPage
          endCursor
        }
        nodes {
          path
        }
      }
    }
  }
}
"""

PR_COMMENTS_PAGE_QUERY = """
query($id: ID!, $cursor: String!) {
  node(id: $id) {
    ... on PullRequest {
      comments(first: 100, after: $cursor) {
        pageInfo {
          hasNextPage
          endCursor
        }
        nodes {
          id
          databaseId
          body
          createdAt
          author {
            __typename
            login
          }
        }
      }
    }
  }
}
"""

PR_REVIEWS_PAGE_QUERY = """
query($id: ID!, $cursor: String!) {
  node(id: $id) {
    ... on PullRequest {
      latestReviews(first: 100, after: $cursor) {
        pageInfo {
          hasNextPage
          endCursor
        }
        nodes {
          state
          author {
            __typename
            login
          }
        }
      }
    }
  }
}
"""


@dataclass(frozen=True)
class CommentRecord:
    database_id: int | None
    body: str
    author_login: str
    author_typename: str = ""
    created_at: str = ""


@dataclass(frozen=True)
class ReviewRecord:
    state: str
    author_login: str
    author_typename: str = ""


@dataclass(frozen=True)
class PullRequestSnapshot:
    number: int
    title: str
    url: str
    base_ref_name: str
    head_ref_name: str
    is_draft: bool = False
    is_cross_repository: bool = False
    mergeable: str = "UNKNOWN"
    merge_state_status: str = "UNKNOWN"
    review_decision: str = ""
    in_merge_queue: bool = False
    author_login: str = ""
    author_typename: str = ""
    labels: frozenset[str] = frozenset()
    changed_files: tuple[str, ...] = ()
    files_complete: bool = True
    comments: tuple[CommentRecord, ...] = ()
    comments_complete: bool = True
    latest_reviews: tuple[ReviewRecord, ...] = ()
    reviews_complete: bool = True


@dataclass(frozen=True)
class DuplicatePrInfo:
    canonical_pr_number: int
    sibling_pr_numbers: tuple[int, ...] = ()
    matched_by_title: bool = False
    file_overlap_ratio: float | None = None
    overlapping_file_count: int = 0
    matched_by_branch_slug: bool = False
    branch_slug: str = ""
    matched_by_replaces: bool = False
    replaces_target_number: int | None = None


@dataclass(frozen=True)
class PrActionPlan:
    pr_number: int
    pr_url: str
    pr_title: str
    labels_to_add: tuple[str, ...] = ()
    labels_to_remove: tuple[str, ...] = ()
    comment_action: str = "none"  # "none" | "create" | "update"
    comment_id: int | None = None
    comment_body: str | None = None
    should_close: bool = False
    close_reason: str | None = None
    duplicate_info: DuplicatePrInfo | None = None
    is_zero_diff: bool = False
    skipped_reason: str | None = None


def is_bot_author(
    author_login: str,
    author_typename: str = "",
    *,
    allowed_bot_logins: Iterable[str] | None = None,
) -> bool:
    """Return True when the GraphQL author represents an automated bot account.

    Uses GraphQL ``author.__typename == "Bot"`` as primary detection so GitHub App
    bots (whose GraphQL ``login`` omits ``[bot]``, such as ``coderabbitai``,
    ``revyl``, and ``google-labs-stitch``) are reliably recognized. Fails closed
    (returns False) for empty, deleted, or human authors.
    """
    typename = str(author_typename or "").strip()
    if typename == "Bot":
        return True
    cleaned = str(author_login or "").strip().lower()
    if not cleaned:
        return False
    if cleaned.endswith("[bot]"):
        return True
    known = set(KNOWN_BOT_LOGINS)
    if allowed_bot_logins is not None:
        known.update(str(login or "").strip().lower() for login in allowed_bot_logins if login)
    return cleaned in known


def is_audit_bot_author(
    author_login: str,
    author_typename: str = "",
    *,
    allowed_audit_logins: Iterable[str] | None = None,
) -> bool:
    """Return True when a comment author is this workflow's own automation identity."""
    cleaned = str(author_login or "").strip().lower()
    if not cleaned:
        return False
    allowed = set(AUDIT_BOT_LOGINS)
    if allowed_audit_logins is not None:
        allowed.update(str(login or "").strip().lower() for login in allowed_audit_logins if login)
    if cleaned in allowed:
        return True
    typename = str(author_typename or "").strip()
    return typename == "Bot" and cleaned in {"github-actions", "github-actions[bot]"}


def has_human_activity(
    pr: PullRequestSnapshot,
    *,
    allowed_bot_logins: Iterable[str] | None = None,
) -> bool:
    """Return True when a PR has any human comment/review or truncated data (fail closed)."""
    if not pr.comments_complete or not pr.reviews_complete:
        return True
    if pr.review_decision.upper() == "APPROVED":
        return True
    for review in pr.latest_reviews:
        if is_bot_author(
            review.author_login,
            review.author_typename,
            allowed_bot_logins=allowed_bot_logins,
        ):
            continue
        if review.state.upper() in {"APPROVED", "CHANGES_REQUESTED", "COMMENTED"}:
            return True
    for comment in pr.comments:
        if not is_bot_author(
            comment.author_login,
            comment.author_typename,
            allowed_bot_logins=allowed_bot_logins,
        ):
            return True
    return False


def has_auto_close_opt_out_label(pr: PullRequestSnapshot) -> bool:
    """Return True when a PR carries an explicit human opt-out label."""
    return any(
        str(label or "").strip().lower() in AUTO_CLOSE_OPT_OUT_LABELS
        for label in pr.labels
    )


def was_reopened_after_bot_closure(
    pr: PullRequestSnapshot,
    *,
    allowed_audit_logins: Iterable[str] | None = None,
) -> bool:
    """Return True when an open PR already has an auto-closure comment from this audit."""
    for comment in pr.comments:
        if COMMENT_MARKER not in comment.body:
            continue
        if not is_audit_bot_author(
            comment.author_login,
            comment.author_typename,
            allowed_audit_logins=allowed_audit_logins,
        ):
            continue
        if AUTO_CLOSE_COMMENT_MARKER in comment.body:
            return True
    return False


def find_existing_audit_comment(
    pr: PullRequestSnapshot,
    *,
    allowed_audit_logins: Iterable[str] | None = None,
) -> CommentRecord | None:
    """Find the most recent audit comment authored by this workflow's bot identity."""
    for comment in reversed(pr.comments):
        if COMMENT_MARKER not in comment.body:
            continue
        if is_audit_bot_author(
            comment.author_login,
            comment.author_typename,
            allowed_audit_logins=allowed_audit_logins,
        ):
            return comment
    return None


def extract_replaces_pr_number(title: str) -> int | None:
    """Extract an explicit ``Replaces #N`` or ``Supersedes #N`` PR reference from a title."""
    text = str(title or "").strip()
    if not text:
        return None
    match = _REPLACES_PR_SUFFIX_RE.search(text)
    if not match:
        return None
    raw_num = next((group for group in match.groups() if group), None)
    if not raw_num:
        return None
    parsed = int(raw_num)
    return parsed if parsed > 0 else None


def normalize_pr_title(title: str) -> str:
    """Normalize a PR title for duplicate detection."""
    text = str(title or "").strip()
    while text:
        stripped = _DUPLICATE_TITLE_PREFIX_RE.sub("", text, count=1).strip()
        if stripped == text:
            break
        text = stripped
    while text:
        stripped = _REPLACES_PR_SUFFIX_RE.sub("", text, count=1).strip()
        if stripped == text:
            break
        text = stripped
    return " ".join(text.lower().split())


def extract_branch_slug(head_ref_name: str) -> str:
    """Extract a normalized lowercase branch slug from ``stitch/<slug>-jm<N>-<uuid>`` branches."""
    ref = str(head_ref_name or "").strip()
    if not ref:
        return ""
    match = _STITCH_BRANCH_SLUG_RE.match(ref)
    if not match:
        return ""
    return match.group(1).strip("-_.").lower()


def _normalize_changed_files_set(changed_files: Iterable[str]) -> frozenset[str]:
    return frozenset(
        str(path).strip().lstrip("./")
        for path in changed_files
        if str(path).strip()
    )


def compute_file_jaccard(
    files_a: frozenset[str],
    files_b: frozenset[str],
) -> tuple[float, int]:
    """Compute (jaccard_ratio, intersection_count) for two non-empty file sets."""
    if not files_a or not files_b:
        return 0.0, 0
    intersection_count = len(files_a & files_b)
    if intersection_count == 0:
        return 0.0, 0
    union_count = len(files_a | files_b)
    return intersection_count / union_count, intersection_count


def is_excluded_branch(
    head_ref_name: str,
    excluded_branch_prefixes: Sequence[str] = (),
) -> bool:
    """Return True when head_ref_name matches any configured allowlisted branch prefix."""
    ref = str(head_ref_name or "").strip()
    if not ref:
        return False
    for prefix in excluded_branch_prefixes:
        cleaned = str(prefix or "").strip()
        if cleaned and ref.startswith(cleaned):
            return True
    return False


def evaluate_zero_diff_closure(
    pr: PullRequestSnapshot,
    *,
    base_branch: str = DEFAULT_BASE_BRANCH,
    excluded_branch_prefixes: Sequence[str] = (),
    allowed_bot_logins: Iterable[str] | None = None,
    allowed_audit_logins: Iterable[str] | None = None,
) -> str | None:
    """Return a closure reason if a PR is eligible for zero-diff auto-closure, else None."""
    if pr.is_draft or pr.is_cross_repository or pr.in_merge_queue:
        return None
    if pr.base_ref_name != base_branch:
        return None
    if is_excluded_branch(pr.head_ref_name, excluded_branch_prefixes):
        return None
    if not pr.files_complete or len(pr.changed_files) != 0:
        return None
    if has_auto_close_opt_out_label(pr):
        return None
    if was_reopened_after_bot_closure(pr, allowed_audit_logins=allowed_audit_logins):
        return None
    if has_human_activity(pr, allowed_bot_logins=allowed_bot_logins):
        return None
    return f"PR has 0 changed files against `{base_branch}` and no human comments or reviews"


def detect_duplicate_prs(
    pull_requests: Sequence[PullRequestSnapshot],
    *,
    jaccard_threshold: float = DEFAULT_JACCARD_THRESHOLD,
    min_overlapping_files: int = DEFAULT_MIN_OVERLAPPING_FILES,
    excluded_branch_prefixes: Sequence[str] = (),
) -> dict[int, DuplicatePrInfo]:
    """Group open non-draft intra-repo duplicate PRs by base branch and return non-canonical duplicates."""
    eligible: list[PullRequestSnapshot] = [
        pr
        for pr in pull_requests
        if not pr.is_draft
        and not is_excluded_branch(pr.head_ref_name, excluded_branch_prefixes)
    ]
    if len(eligible) < 2:
        return {}

    by_base: dict[str, list[PullRequestSnapshot]] = {}
    for pr in sorted(eligible, key=lambda item: item.number):
        by_base.setdefault(pr.base_ref_name, []).append(pr)

    duplicate_map: dict[int, DuplicatePrInfo] = {}

    for group_prs in by_base.values():
        if len(group_prs) < 2:
            continue

        norm_titles = {pr.number: normalize_pr_title(pr.title) for pr in group_prs}
        branch_slugs = {
            pr.number: ("" if pr.is_cross_repository else extract_branch_slug(pr.head_ref_name))
            for pr in group_prs
        }
        replaces_targets = {
            pr.number: (
                None
                if pr.is_cross_repository
                else (
                    target
                    if (target := extract_replaces_pr_number(pr.title)) != pr.number
                    else None
                )
            )
            for pr in group_prs
        }
        file_sets = {
            pr.number: (
                _normalize_changed_files_set(pr.changed_files)
                if pr.files_complete
                else frozenset()
            )
            for pr in group_prs
        }

        parent: dict[int, int] = {pr.number: pr.number for pr in group_prs}

        def find(n: int) -> int:
            while parent[n] != n:
                parent[n] = parent[parent[n]]
                n = parent[n]
            return n

        def union(a: int, b: int) -> None:
            ra, rb = find(a), find(b)
            if ra != rb:
                if ra < rb:
                    parent[rb] = ra
                else:
                    parent[ra] = rb

        edge_reasons: dict[
            tuple[int, int],
            tuple[bool, float | None, int, bool, str, bool, int | None],
        ] = {}

        for i in range(len(group_prs)):
            pr_a = group_prs[i]
            title_a = norm_titles[pr_a.number]
            slug_a = branch_slugs[pr_a.number]
            files_a = file_sets[pr_a.number]
            target_a = replaces_targets[pr_a.number]
            for j in range(i + 1, len(group_prs)):
                pr_b = group_prs[j]
                # Fork PRs cannot suppress same-repository PRs.
                if pr_a.is_cross_repository != pr_b.is_cross_repository:
                    continue
                title_b = norm_titles[pr_b.number]
                slug_b = branch_slugs[pr_b.number]
                files_b = file_sets[pr_b.number]
                target_b = replaces_targets[pr_b.number]

                matched_by_title = bool(title_a) and title_a == title_b
                matched_by_branch_slug = bool(slug_a) and slug_a == slug_b
                matched_slug = slug_a if matched_by_branch_slug else ""

                matched_by_replaces = False
                replaces_target: int | None = None
                if target_a is not None and target_a == pr_b.number:
                    matched_by_replaces = True
                    replaces_target = target_a
                elif target_b is not None and target_b == pr_a.number:
                    matched_by_replaces = True
                    replaces_target = target_b
                elif target_a is not None and target_a == target_b:
                    matched_by_replaces = True
                    replaces_target = target_a

                file_overlap_ratio: float | None = None
                overlapping_count = 0
                matched_by_files = False
                if pr_a.files_complete and pr_b.files_complete and files_a and files_b:
                    jaccard, overlap = compute_file_jaccard(files_a, files_b)
                    if overlap >= min_overlapping_files and jaccard >= jaccard_threshold:
                        matched_by_files = True
                        file_overlap_ratio = jaccard
                        overlapping_count = overlap

                if (
                    matched_by_title
                    or matched_by_files
                    or matched_by_branch_slug
                    or matched_by_replaces
                ):
                    union(pr_a.number, pr_b.number)
                    key = (min(pr_a.number, pr_b.number), max(pr_a.number, pr_b.number))
                    edge_reasons[key] = (
                        matched_by_title,
                        file_overlap_ratio,
                        overlapping_count,
                        matched_by_branch_slug,
                        matched_slug,
                        matched_by_replaces,
                        replaces_target,
                    )

        components: dict[int, list[PullRequestSnapshot]] = {}
        for pr in group_prs:
            components.setdefault(find(pr.number), []).append(pr)

        for members in components.values():
            if len(members) < 2:
                continue

            def _is_empty(item: PullRequestSnapshot) -> bool:
                return item.files_complete and not item.changed_files

            def _is_conflicting(item: PullRequestSnapshot) -> bool:
                return (
                    item.mergeable.upper() == "CONFLICTING"
                    or item.merge_state_status.upper() == "DIRTY"
                )

            def canonical_key(item: PullRequestSnapshot) -> tuple[bool, bool, bool, int]:
                return (
                    not item.in_merge_queue,
                    _is_empty(item),
                    _is_conflicting(item),
                    item.number,
                )

            canonical = min(members, key=canonical_key)
            member_numbers = tuple(sorted(m.number for m in members))

            for member in members:
                if member.number == canonical.number:
                    continue
                pair_key = (
                    min(member.number, canonical.number),
                    max(member.number, canonical.number),
                )
                reason = edge_reasons.get(pair_key)
                if reason is None:
                    for other_num in member_numbers:
                        if other_num == member.number:
                            continue
                        candidate_key = (
                            min(member.number, other_num),
                            max(member.number, other_num),
                        )
                        if candidate_key in edge_reasons:
                            reason = edge_reasons[candidate_key]
                            break
                (
                    matched_by_title,
                    file_overlap_ratio,
                    overlapping_count,
                    matched_by_branch_slug,
                    matched_slug,
                    matched_by_replaces,
                    replaces_target,
                ) = (
                    reason
                    if reason is not None
                    else (False, None, 0, False, "", False, None)
                )
                duplicate_map[member.number] = DuplicatePrInfo(
                    canonical_pr_number=canonical.number,
                    sibling_pr_numbers=tuple(n for n in member_numbers if n != member.number),
                    matched_by_title=matched_by_title,
                    file_overlap_ratio=file_overlap_ratio,
                    overlapping_file_count=overlapping_count,
                    matched_by_branch_slug=matched_by_branch_slug,
                    branch_slug=matched_slug,
                    matched_by_replaces=matched_by_replaces,
                    replaces_target_number=replaces_target,
                )

    return duplicate_map


def format_duplicate_match_reason(info: DuplicatePrInfo) -> str:
    """Format a concise human-readable summary of duplicate match signals."""
    reasons: list[str] = []
    if info.file_overlap_ratio is not None and info.overlapping_file_count > 0:
        pct = round(info.file_overlap_ratio * 100)
        file_word = "file" if info.overlapping_file_count == 1 else "files"
        reasons.append(
            f"changed-file overlap {pct}% (Jaccard {info.file_overlap_ratio:.2f}, "
            f"{info.overlapping_file_count} overlapping {file_word})"
        )
    if info.matched_by_title:
        reasons.append("identical normalized title")
    if info.matched_by_branch_slug:
        if info.branch_slug:
            reasons.append(f"shared branch slug `{info.branch_slug}`")
        else:
            reasons.append("shared branch slug")
    if info.matched_by_replaces:
        if info.replaces_target_number is not None:
            reasons.append(f"replacement reference (`Replaces #{info.replaces_target_number}`)")
        else:
            reasons.append("replacement reference")
    return "; ".join(reasons) if reasons else "connected duplicate group"


def build_duplicate_comment(
    pr: PullRequestSnapshot,
    info: DuplicatePrInfo,
    canonical_pr: PullRequestSnapshot | None,
) -> str:
    """Build the single idempotent comparison comment for a high-overlap duplicate PR."""
    canonical_ref = f"#{info.canonical_pr_number}"
    canonical_line = f"- **Canonical PR**: {canonical_ref}"
    if canonical_pr is not None and canonical_pr.title:
        canonical_line += f" — {canonical_pr.title}"

    reason_text = format_duplicate_match_reason(info)
    siblings_text = ", ".join(f"#{n}" for n in info.sibling_pr_numbers)
    lines = [
        COMMENT_MARKER,
        "### PR Deduplication Audit",
        "",
        f"This pull request overlaps with open canonical PR {canonical_ref} in the same repository.",
        "",
        canonical_line,
        f"- **Match signals**: {reason_text}",
    ]
    if siblings_text:
        lines.append(f"- **Related open PRs**: {siblings_text}")
    if canonical_pr is not None and pr.files_complete and canonical_pr.files_complete:
        shared_files = sorted(
            _normalize_changed_files_set(pr.changed_files)
            & _normalize_changed_files_set(canonical_pr.changed_files)
        )
        if shared_files:
            preview = ", ".join(f"`{path}`" for path in shared_files[:10])
            if len(shared_files) > 10:
                preview += f" (+{len(shared_files) - 10} more)"
            lines.append(f"- **Overlapping files**: {preview}")
    lines.extend(
        [
            "",
            "_Audit mode: label-and-comment only for non-empty overlaps. Please review and consolidate or close superseded PRs manually._",
        ]
    )
    return "\n".join(lines)


def build_zero_diff_close_comment(close_reason: str) -> str:
    """Build the audit comment posted before auto-closing a zero-diff PR."""
    lines = [
        COMMENT_MARKER,
        AUTO_CLOSE_COMMENT_MARKER,
        "### PR Deduplication Audit — Closed as Zero-Diff",
        "",
        f"Closing this pull request automatically: {close_reason}.",
        "",
        "If this PR was closed in error, reopen it (the audit will not re-close a reopened PR) or apply one of the opt-out labels (`keep-open`, `do-not-close`, `no-auto-close`).",
    ]
    return "\n".join(lines)


def plan_pr_actions(
    prs: Sequence[PullRequestSnapshot],
    *,
    base_branch: str = DEFAULT_BASE_BRANCH,
    jaccard_threshold: float = DEFAULT_JACCARD_THRESHOLD,
    min_overlapping_files: int = DEFAULT_MIN_OVERLAPPING_FILES,
    excluded_branch_prefixes: Sequence[str] = (),
    target_pr_number: int | None = None,
    allowed_bot_logins: Iterable[str] | None = None,
    allowed_audit_logins: Iterable[str] | None = None,
) -> list[PrActionPlan]:
    """Compute deterministic action plans for open PRs within a single repository."""
    prs_by_number = {pr.number: pr for pr in prs}
    duplicate_map = detect_duplicate_prs(
        prs,
        jaccard_threshold=jaccard_threshold,
        min_overlapping_files=min_overlapping_files,
        excluded_branch_prefixes=excluded_branch_prefixes,
    )

    selected_prs = (
        [prs_by_number[target_pr_number]]
        if target_pr_number is not None and target_pr_number in prs_by_number
        else sorted(prs, key=lambda item: item.number)
    )

    plans: list[PrActionPlan] = []
    for pr in selected_prs:
        if pr.is_draft:
            plans.append(
                PrActionPlan(
                    pr_number=pr.number,
                    pr_url=pr.url,
                    pr_title=pr.title,
                    skipped_reason="draft PR",
                )
            )
            continue

        if is_excluded_branch(pr.head_ref_name, excluded_branch_prefixes):
            plans.append(
                PrActionPlan(
                    pr_number=pr.number,
                    pr_url=pr.url,
                    pr_title=pr.title,
                    skipped_reason=f"excluded branch `{pr.head_ref_name}`",
                )
            )
            continue

        is_zero_diff = pr.files_complete and len(pr.changed_files) == 0
        close_reason = evaluate_zero_diff_closure(
            pr,
            base_branch=base_branch,
            excluded_branch_prefixes=excluded_branch_prefixes,
            allowed_bot_logins=allowed_bot_logins,
            allowed_audit_logins=allowed_audit_logins,
        )
        existing_comment = find_existing_audit_comment(
            pr,
            allowed_audit_logins=allowed_audit_logins,
        )

        if close_reason is not None:
            close_body = build_zero_diff_close_comment(close_reason)
            if existing_comment is not None and existing_comment.database_id is not None:
                comment_action = "none" if existing_comment.body.strip() == close_body.strip() else "update"
                comment_id = existing_comment.database_id
            else:
                comment_action = "create"
                comment_id = None
            plans.append(
                PrActionPlan(
                    pr_number=pr.number,
                    pr_url=pr.url,
                    pr_title=pr.title,
                    comment_action=comment_action,
                    comment_id=comment_id,
                    comment_body=close_body if comment_action != "none" else None,
                    should_close=True,
                    close_reason=close_reason,
                    is_zero_diff=True,
                )
            )
            continue

        dup_info = duplicate_map.get(pr.number)
        labels_to_add: list[str] = []
        labels_to_remove: list[str] = []
        comment_action = "none"
        comment_id: int | None = None
        comment_body: str | None = None

        if dup_info is not None:
            if LABEL_DUPLICATE_PR not in pr.labels:
                labels_to_add.append(LABEL_DUPLICATE_PR)
            canonical_pr = prs_by_number.get(dup_info.canonical_pr_number)
            desired_body = build_duplicate_comment(pr, dup_info, canonical_pr)
            if existing_comment is not None and existing_comment.database_id is not None:
                if existing_comment.body.strip() != desired_body.strip():
                    comment_action = "update"
                    comment_id = existing_comment.database_id
                    comment_body = desired_body
            else:
                comment_action = "create"
                comment_body = desired_body
        else:
            # Remove duplicate-pr only if previously managed by this audit bot.
            if LABEL_DUPLICATE_PR in pr.labels and existing_comment is not None:
                labels_to_remove.append(LABEL_DUPLICATE_PR)

        plans.append(
            PrActionPlan(
                pr_number=pr.number,
                pr_url=pr.url,
                pr_title=pr.title,
                labels_to_add=tuple(labels_to_add),
                labels_to_remove=tuple(labels_to_remove),
                comment_action=comment_action,
                comment_id=comment_id,
                comment_body=comment_body,
                should_close=False,
                close_reason=None,
                duplicate_info=dup_info,
                is_zero_diff=is_zero_diff,
            )
        )

    return plans


def parse_pr_node(
    node: Mapping[str, Any],
    *,
    extra_files: Sequence[str] = (),
    files_complete: bool | None = None,
    extra_comments: Sequence[Mapping[str, Any]] = (),
    comments_complete: bool | None = None,
    extra_reviews: Sequence[Mapping[str, Any]] = (),
    reviews_complete: bool | None = None,
) -> PullRequestSnapshot:
    """Convert a GraphQL PullRequest node (or JSON fixture dict) into PullRequestSnapshot."""
    author = node.get("author") or {}
    labels_conn = node.get("labels") or {}
    raw_labels = labels_conn.get("nodes") if isinstance(labels_conn, Mapping) else labels_conn
    labels = frozenset(
        str(item.get("name") if isinstance(item, Mapping) else item)
        for item in (raw_labels or ())
        if (item.get("name") if isinstance(item, Mapping) else item)
    )

    files_conn = node.get("files") or {}
    if isinstance(files_conn, Mapping):
        raw_files = [
            str(f.get("path") or "")
            for f in (files_conn.get("nodes") or ())
            if isinstance(f, Mapping) and f.get("path")
        ]
        page_info = files_conn.get("pageInfo") or {}
        inferred_files_complete = not bool(page_info.get("hasNextPage", False))
    else:
        raw_files = [str(f) for f in (files_conn or ()) if str(f)]
        inferred_files_complete = True
    all_files = tuple(raw_files + [str(f) for f in extra_files if str(f)])

    comments_conn = node.get("comments") or {}
    if isinstance(comments_conn, Mapping):
        raw_comments = list(comments_conn.get("nodes") or ())
        c_page = comments_conn.get("pageInfo") or {}
        inferred_comments_complete = not bool(c_page.get("hasNextPage", False))
    else:
        raw_comments = list(comments_conn or ())
        inferred_comments_complete = True
    raw_comments.extend(extra_comments)
    comments: list[CommentRecord] = []
    for item in raw_comments:
        if not isinstance(item, Mapping):
            continue
        c_author = item.get("author") or {}
        db_id = item.get("databaseId")
        comments.append(
            CommentRecord(
                database_id=int(db_id) if db_id is not None else None,
                body=str(item.get("body") or ""),
                author_login=str(c_author.get("login") or ""),
                author_typename=str(c_author.get("__typename") or ""),
                created_at=str(item.get("createdAt") or ""),
            )
        )

    reviews_conn = node.get("latestReviews") or {}
    if isinstance(reviews_conn, Mapping):
        raw_reviews = list(reviews_conn.get("nodes") or ())
        r_page = reviews_conn.get("pageInfo") or {}
        inferred_reviews_complete = not bool(r_page.get("hasNextPage", False))
    else:
        raw_reviews = list(reviews_conn or ())
        inferred_reviews_complete = True
    raw_reviews.extend(extra_reviews)
    reviews: list[ReviewRecord] = []
    for item in raw_reviews:
        if not isinstance(item, Mapping):
            continue
        r_author = item.get("author") or {}
        reviews.append(
            ReviewRecord(
                state=str(item.get("state") or ""),
                author_login=str(r_author.get("login") or ""),
                author_typename=str(r_author.get("__typename") or ""),
            )
        )

    return PullRequestSnapshot(
        number=int(node["number"]),
        title=str(node.get("title") or ""),
        url=str(node.get("url") or ""),
        base_ref_name=str(node.get("baseRefName") or DEFAULT_BASE_BRANCH),
        head_ref_name=str(node.get("headRefName") or ""),
        is_draft=bool(node.get("isDraft", False)),
        is_cross_repository=bool(node.get("isCrossRepository", False)),
        mergeable=str(node.get("mergeable") or "UNKNOWN"),
        merge_state_status=str(node.get("mergeStateStatus") or "UNKNOWN"),
        review_decision=str(node.get("reviewDecision") or ""),
        in_merge_queue=node.get("mergeQueueEntry") is not None,
        author_login=str(author.get("login") or ""),
        author_typename=str(author.get("__typename") or ""),
        labels=labels,
        changed_files=all_files,
        files_complete=inferred_files_complete if files_complete is None else files_complete,
        comments=tuple(comments),
        comments_complete=(
            inferred_comments_complete if comments_complete is None else comments_complete
        ),
        latest_reviews=tuple(reviews),
        reviews_complete=(
            inferred_reviews_complete if reviews_complete is None else reviews_complete
        ),
    )


class GitHubClient:
    """Minimal stdlib GitHub GraphQL + REST API client for PR deduplication audit."""

    def __init__(self, repo: str, token: str, api_base: str = DEFAULT_API_BASE) -> None:
        if "/" not in repo:
            raise ValueError(f"Expected 'owner/repo' format, got: {repo!r}")
        self.owner, self.name = repo.split("/", 1)
        self.repo = repo
        self.token = token
        self.api_base = api_base.rstrip("/")
        self._ensured_labels: set[str] = set()

    def _request(
        self,
        method: str,
        url: str,
        payload: Mapping[str, Any] | None = None,
    ) -> Any:
        headers = {
            "Accept": "application/vnd.github+json",
            "Authorization": f"Bearer {self.token}",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "linkpoint-base-pr-dedup-audit",
        }
        data: bytes | None = None
        if payload is not None:
            data = json.dumps(payload).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw else None
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", errors="replace")
            raise RuntimeError(
                f"GitHub API {method} {url} failed with HTTP {exc.code}: {body}"
            ) from exc

    def graphql(self, query: str, variables: Mapping[str, Any]) -> dict[str, Any]:
        result = self._request(
            "POST",
            f"{self.api_base}/graphql",
            {"query": query, "variables": dict(variables)},
        )
        if not isinstance(result, dict):
            raise RuntimeError("Unexpected non-object GraphQL response")
        if result.get("errors"):
            raise RuntimeError(f"GraphQL errors: {result['errors']}")
        return result.get("data") or {}

    def _paginate_connection(
        self,
        pr_id: str,
        query: str,
        field_name: str,
        initial_conn: Mapping[str, Any],
    ) -> tuple[list[Any], bool]:
        page_info = initial_conn.get("pageInfo") or {}
        has_next = bool(page_info.get("hasNextPage", False))
        cursor = page_info.get("endCursor")
        extra_nodes: list[Any] = []
        pages = 0
        while has_next and cursor and pages < MAX_PAGINATION_PAGES:
            pages += 1
            data = self.graphql(query, {"id": pr_id, "cursor": cursor})
            node = data.get("node") or {}
            conn = node.get(field_name) or {}
            extra_nodes.extend(conn.get("nodes") or ())
            next_info = conn.get("pageInfo") or {}
            has_next = bool(next_info.get("hasNextPage", False))
            cursor = next_info.get("endCursor")
        return extra_nodes, not has_next

    def fetch_open_prs(self) -> list[PullRequestSnapshot]:
        prs: list[PullRequestSnapshot] = []
        cursor: str | None = None
        pages = 0
        while pages < MAX_PAGINATION_PAGES:
            pages += 1
            data = self.graphql(
                OPEN_PRS_QUERY,
                {"owner": self.owner, "name": self.name, "cursor": cursor},
            )
            repo_data = data.get("repository") or {}
            conn = repo_data.get("pullRequests") or {}
            for node in conn.get("nodes") or ():
                if not isinstance(node, Mapping):
                    continue
                pr_id = str(node.get("id") or "")
                extra_file_nodes, files_complete = self._paginate_connection(
                    pr_id, PR_FILES_PAGE_QUERY, "files", node.get("files") or {}
                )
                extra_files = [
                    str(f.get("path") or "")
                    for f in extra_file_nodes
                    if isinstance(f, Mapping) and f.get("path")
                ]
                extra_comments, comments_complete = self._paginate_connection(
                    pr_id, PR_COMMENTS_PAGE_QUERY, "comments", node.get("comments") or {}
                )
                extra_reviews, reviews_complete = self._paginate_connection(
                    pr_id, PR_REVIEWS_PAGE_QUERY, "latestReviews", node.get("latestReviews") or {}
                )
                prs.append(
                    parse_pr_node(
                        node,
                        extra_files=extra_files,
                        files_complete=files_complete,
                        extra_comments=extra_comments,
                        comments_complete=comments_complete,
                        extra_reviews=extra_reviews,
                        reviews_complete=reviews_complete,
                    )
                )
            page_info = conn.get("pageInfo") or {}
            if not page_info.get("hasNextPage"):
                break
            cursor = page_info.get("endCursor")
            if not cursor:
                break
        return prs

    def ensure_label(self, label_name: str) -> None:
        if label_name in self._ensured_labels:
            return
        spec = MANAGED_LABELS.get(label_name)
        if spec is None:
            return
        try:
            self._request(
                "POST",
                f"{self.api_base}/repos/{self.repo}/labels",
                {
                    "name": label_name,
                    "color": spec["color"],
                    "description": spec["description"],
                },
            )
        except RuntimeError as exc:
            if "HTTP 422" not in str(exc):
                raise
        self._ensured_labels.add(label_name)

    def add_labels(self, pr_number: int, labels: Sequence[str]) -> None:
        for label in labels:
            self.ensure_label(label)
        self._request(
            "POST",
            f"{self.api_base}/repos/{self.repo}/issues/{pr_number}/labels",
            {"labels": list(labels)},
        )

    def remove_label(self, pr_number: int, label: str) -> None:
        encoded = urllib.parse.quote(label, safe="")
        try:
            self._request(
                "DELETE",
                f"{self.api_base}/repos/{self.repo}/issues/{pr_number}/labels/{encoded}",
            )
        except RuntimeError as exc:
            if "HTTP 404" not in str(exc):
                raise

    def create_comment(self, pr_number: int, body: str) -> None:
        self._request(
            "POST",
            f"{self.api_base}/repos/{self.repo}/issues/{pr_number}/comments",
            {"body": body},
        )

    def update_comment(self, comment_id: int, body: str) -> None:
        self._request(
            "PATCH",
            f"{self.api_base}/repos/{self.repo}/issues/comments/{comment_id}",
            {"body": body},
        )

    def close_pr(self, pr_number: int) -> None:
        self._request(
            "PATCH",
            f"{self.api_base}/repos/{self.repo}/pulls/{pr_number}",
            {"state": "closed"},
        )


def execute_action_plans(
    plans: Sequence[PrActionPlan],
    client: GitHubClient | None,
    *,
    dry_run: bool = False,
) -> None:
    """Apply planned mutations (or log them without mutating in dry-run mode)."""
    for plan in plans:
        if plan.skipped_reason:
            print(f"[PR #{plan.pr_number}] Skipped ({plan.skipped_reason})")
            continue

        has_action = bool(
            plan.labels_to_add
            or plan.labels_to_remove
            or plan.comment_action != "none"
            or plan.should_close
        )
        if not has_action:
            print(f"[PR #{plan.pr_number}] No changes needed")
            continue

        prefix = "[DRY-RUN] " if dry_run else ""
        if plan.should_close:
            print(f"{prefix}[PR #{plan.pr_number}] Auto-close zero-diff PR: {plan.close_reason}")
        if plan.labels_to_add:
            print(f"{prefix}[PR #{plan.pr_number}] Add labels: {', '.join(plan.labels_to_add)}")
        if plan.labels_to_remove:
            print(
                f"{prefix}[PR #{plan.pr_number}] Remove labels: {', '.join(plan.labels_to_remove)}"
            )
        if plan.comment_action == "create":
            print(f"{prefix}[PR #{plan.pr_number}] Create audit comment")
        elif plan.comment_action == "update":
            print(f"{prefix}[PR #{plan.pr_number}] Update audit comment #{plan.comment_id}")

        if dry_run or client is None:
            continue

        if plan.labels_to_add:
            client.add_labels(plan.pr_number, plan.labels_to_add)
        for label in plan.labels_to_remove:
            client.remove_label(plan.pr_number, label)
        if plan.comment_action == "create" and plan.comment_body:
            client.create_comment(plan.pr_number, plan.comment_body)
        elif (
            plan.comment_action == "update"
            and plan.comment_id is not None
            and plan.comment_body
        ):
            client.update_comment(plan.comment_id, plan.comment_body)
        if plan.should_close:
            client.close_pr(plan.pr_number)


def format_step_summary(
    repo: str,
    plans: Sequence[PrActionPlan],
    *,
    dry_run: bool = False,
) -> str:
    """Format a Markdown summary suitable for GITHUB_STEP_SUMMARY."""
    mode = "dry-run" if dry_run else "apply"
    zero_diff_closures = [p for p in plans if p.should_close]
    duplicates = [p for p in plans if p.duplicate_info is not None and not p.should_close]
    lines = [
        f"## PR Deduplication Audit (`{repo}`)",
        "",
        f"- **Mode**: `{mode}` (auto-close zero-diff PRs with no human comments; label-and-comment for non-empty overlaps)",
        f"- **Audited PRs**: {len(plans)}",
        f"- **Zero-diff closures**: {len(zero_diff_closures)}",
        f"- **High-overlap duplicates flagged**: {len(duplicates)}",
        "",
    ]
    if zero_diff_closures or duplicates:
        lines.extend(
            [
                "| PR | Action | Details |",
                "|---|---|---|",
            ]
        )
        for plan in zero_diff_closures:
            lines.append(
                f"| #{plan.pr_number} | {'Would close (zero-diff)' if dry_run else 'Closed (zero-diff)'} | {plan.close_reason} |"
            )
        for plan in duplicates:
            assert plan.duplicate_info is not None
            reason = format_duplicate_match_reason(plan.duplicate_info)
            lines.append(
                f"| #{plan.pr_number} | {'Would label + comment' if dry_run else 'Labeled + commented'} | Canonical #{plan.duplicate_info.canonical_pr_number} ({reason}) |"
            )
    else:
        lines.append("No zero-diff closures or high-overlap duplicates detected.")
    lines.append("")
    return "\n".join(lines)


def load_prs_from_json(path: str) -> list[PullRequestSnapshot]:
    """Load PR snapshots from a JSON fixture file (list of PR nodes or {'pullRequests': [...]})."""
    with open(path, "r", encoding="utf-8") as handle:
        raw = json.load(handle)
    if isinstance(raw, Mapping):
        nodes = raw.get("pullRequests") or raw.get("nodes") or []
    elif isinstance(raw, list):
        nodes = raw
    else:
        raise ValueError(f"Unsupported JSON fixture root type: {type(raw).__name__}")
    return [parse_pr_node(node) for node in nodes if isinstance(node, Mapping)]


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Audit open PRs within a single repository for zero-diff cleanup and high-overlap duplicates."
    )
    parser.add_argument(
        "--repo",
        required=True,
        help="GitHub repository in 'owner/repo' format (compared strictly within this repo).",
    )
    parser.add_argument(
        "--base-branch",
        default=DEFAULT_BASE_BRANCH,
        help=f"Base branch eligible for zero-diff cleanup (default: {DEFAULT_BASE_BRANCH}).",
    )
    parser.add_argument(
        "--jaccard-threshold",
        type=float,
        default=DEFAULT_JACCARD_THRESHOLD,
        help=f"Minimum Jaccard file-overlap ratio to flag duplicates (default: {DEFAULT_JACCARD_THRESHOLD}).",
    )
    parser.add_argument(
        "--min-overlapping-files",
        type=int,
        default=DEFAULT_MIN_OVERLAPPING_FILES,
        help=f"Minimum overlapping files required for Jaccard matching (default: {DEFAULT_MIN_OVERLAPPING_FILES}).",
    )
    parser.add_argument(
        "--exclude-branch-prefix",
        action="append",
        default=[],
        help="Branch prefix to exclude from deduplication and zero-diff cleanup (repeatable).",
    )
    parser.add_argument(
        "--pr-number",
        type=int,
        default=None,
        help="Optional single PR number to act on (all open PRs are still fetched for comparison).",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Log planned actions and write summary without modifying labels, comments, or PR state.",
    )
    parser.add_argument(
        "--input-json",
        default=None,
        help="Optional local JSON fixture of open PRs for offline dry-run verification.",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    client: GitHubClient | None = None
    if args.input_json:
        prs = load_prs_from_json(args.input_json)
        dry_run = True
    else:
        token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN") or ""
        if not token:
            print(
                "::error::GH_TOKEN or GITHUB_TOKEN environment variable is required.",
                file=sys.stderr,
            )
            return 1
        client = GitHubClient(args.repo, token)
        prs = client.fetch_open_prs()
        dry_run = bool(args.dry_run)

    plans = plan_pr_actions(
        prs,
        base_branch=args.base_branch,
        jaccard_threshold=args.jaccard_threshold,
        min_overlapping_files=args.min_overlapping_files,
        excluded_branch_prefixes=args.exclude_branch_prefix,
        target_pr_number=args.pr_number,
    )
    execute_action_plans(plans, client, dry_run=dry_run)

    summary_md = format_step_summary(args.repo, plans, dry_run=dry_run)
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        with open(summary_path, "a", encoding="utf-8") as handle:
            handle.write(summary_md)
    else:
        print(summary_md)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
