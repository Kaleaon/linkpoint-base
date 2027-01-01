#!/usr/bin/env python3
"""Shared open pull request deduplication and zero-diff cleanup auditor.

Pinned source: Kaleaon/Linkpoint-Android@ce720f38d56728f14b69f9afdccec17bc5791b67
(tools/ci/audit_open_prs.py), adapted for minimal-permission same-repository
deduplication (``contents: read``, ``pull-requests: write``) with GraphQL
``author.__typename`` bot detection.

Behavior:
- Compares open non-draft pull requests strictly within the target repository
  and base branch (never across repositories or untrusted forks).
- Excludes configured automated sync branches (for example,
  ``sync-android-contracts``, ``sync-react-linkpoint-todos``,
  ``sync-upstream-design-proposals``).
- Auto-closes zero-diff PRs (0 changed files against the base branch) that have
  no human comments or reviews, no opt-out labels, and were not manually
  reopened after an earlier bot closure.
- Labels (``duplicate-pr``) and posts a single idempotent comparison comment on
  high-overlap duplicate PRs (``>= 0.80`` Jaccard file overlap, identical
  normalized title, shared ``stitch/<slug>-jm<N>-<uuid>`` branch slug, or
  explicit ``Replaces/Supersedes #N`` reference) pointing to the canonical PR.
- Starts in label-and-comment mode for non-empty duplicate overlaps (never
  auto-closing non-empty PRs).
- Surfaces partial file overlaps (below the duplicate Jaccard threshold) in the
  audit report and ``GITHUB_STEP_SUMMARY`` without labeling or closing.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import Any

UPSTREAM_SOURCE_REPO = "Kaleaon/Linkpoint-Android"
UPSTREAM_SOURCE_SHA = "ce720f38d56728f14b69f9afdccec17bc5791b67"

COMMENT_MARKER = "<!-- linkpoint-pr-audit -->"
AUTO_CLOSE_COMMENT_MARKER = "<!-- linkpoint-pr-audit-auto-closed -->"
# Markers posted by the earlier intra-repo audit (#96) before the shared
# canonical deployment; recognized so existing comments stay idempotent
# and a reopened PR is not auto-closed a second time.
LEGACY_COMMENT_MARKER = "<!-- linkpoint-pr-dedup-audit -->"
LEGACY_AUTO_CLOSE_COMMENT_MARKER = "<!-- linkpoint-pr-dedup-audit-auto-closed -->"

# Known automation logins recognized even when GraphQL omits
# ``author.__typename`` (fallback ported from the intra-repo audit).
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

DEFAULT_BOT_AUTHOR_LOGINS: frozenset[str] = frozenset(
    {
        "github-actions",
        "github-actions[bot]",
    }
)
DEPENDABOT_AUTHOR_LOGINS: frozenset[str] = frozenset(
    {
        "dependabot",
        "dependabot[bot]",
    }
)

DEFAULT_JACCARD_THRESHOLD = 0.80
DEFAULT_MIN_OVERLAPPING_FILES = 1
MAX_PAGINATION_PAGES = 20

_STITCH_BRANCH_SLUG_RE = re.compile(
    r"^(?:refs/heads/)?stitch/([a-z0-9][a-z0-9._-]*?)-jm\d+-"
    r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
    re.IGNORECASE,
)
_DUPLICATE_TITLE_PREFIX_RE = re.compile(
    r"^(?:[\[(]\s*(?:wip|draft)\s*[\])]\s*|(?:wip|draft)\s*[:\-–—]\s*|wip\s+)",
    re.IGNORECASE,
)
_REPLACES_PR_SUFFIX_RE = re.compile(
    r"(?:\s*[\[(]\s*(?:replaces|supersedes)\s+#(\d+)\s*[\])]|"
    r"\s*(?:[:\-–—]\s*|\s+)(?:replaces|supersedes)\s+#(\d+)|"
    r"^(?:replaces|supersedes)\s+#(\d+))\s*$",
    re.IGNORECASE,
)

IGNORABLE_CLOSE_PR_ERRORS: tuple[str, ...] = (
    "already closed",
    "pull request is closed",
    "already merged",
    "was already merged",
)

OPEN_PRS_GRAPHQL_QUERY = """
query($owner: String!, $name: String!, $baseRefName: String!, $cursor: String) {
  repository(owner: $owner, name: $name) {
    pullRequests(
      states: OPEN
      baseRefName: $baseRefName
      first: 50
      after: $cursor
      orderBy: { field: CREATED_AT, direction: ASC }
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

PR_LATEST_REVIEWS_PAGE_QUERY = """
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

CLOSE_PULL_REQUEST_MUTATION = """
mutation($pullRequestId: ID!) {
  closePullRequest(
    input: { pullRequestId: $pullRequestId }
  ) {
    pullRequest {
      number
      state
    }
  }
}
"""


@dataclass(frozen=True)
class ExistingComment:
    database_id: int
    body: str
    author_login: str = ""
    author_typename: str = ""
    created_at: str = ""


@dataclass(frozen=True)
class PullRequestReview:
    author_login: str
    state: str
    author_typename: str = ""


@dataclass(frozen=True)
class PullRequestSnapshot:
    node_id: str
    number: int
    title: str
    url: str
    is_draft: bool
    is_cross_repository: bool
    mergeable: str
    merge_state_status: str
    base_ref_name: str
    head_ref_name: str
    labels: tuple[str, ...]
    changed_files: tuple[str, ...]
    files_complete: bool
    comments: tuple[ExistingComment, ...] = ()
    comments_complete: bool = True
    review_decision: str = ""
    latest_reviews: tuple[PullRequestReview, ...] = ()
    reviews_complete: bool = True
    author_login: str = ""
    author_typename: str = ""
    replaces_pr_number: int | None = None
    updated_at: str = ""
    in_merge_queue: bool = False

    def __post_init__(self) -> None:
        if self.replaces_pr_number is None:
            parsed = extract_replaces_pr_number(self.title)
            if parsed is not None and parsed != self.number:
                object.__setattr__(self, "replaces_pr_number", parsed)


@dataclass(frozen=True)
class DuplicatePrInfo:
    canonical_pr_number: int
    sibling_pr_numbers: tuple[int, ...] = ()
    matched_by_title: bool = False
    file_overlap_ratio: float | None = None
    overlapping_file_count: int = 0
    overlapping_files: tuple[str, ...] = ()
    matched_by_replaces: bool = False
    replaces_target_number: int | None = None
    matched_by_branch_slug: bool = False
    branch_slug: str = ""


@dataclass(frozen=True)
class PartialOverlapInfo:
    other_pr_number: int
    jaccard_ratio: float
    overlapping_files: tuple[str, ...]


@dataclass(frozen=True)
class AuditDecision:
    classification: str  # "skipped" | "zero-diff-close" | "zero-diff-waiting" | "duplicate" | "partial-overlap" | "clean"
    is_excluded_branch: bool = False
    is_empty_diff: bool = False
    has_human_activity: bool = False
    is_duplicate: bool = False
    duplicate_info: DuplicatePrInfo | None = None
    partial_overlaps: tuple[PartialOverlapInfo, ...] = ()
    should_close: bool = False
    close_reason: str | None = None
    desired_labels: frozenset[str] = frozenset()
    skip_reason: str | None = None


@dataclass(frozen=True)
class AuditActionPlan:
    labels_to_add: tuple[str, ...] = ()
    labels_to_remove: tuple[str, ...] = ()
    comment_action: str = "none"  # "none" | "create" | "update"
    comment_id: int | None = None
    comment_body: str | None = None
    close_pr: bool = False
    close_reason: str | None = None


def extract_replaces_pr_number(title: str) -> int | None:
    """Extract an explicit ``Replaces #N`` or ``Supersedes #N`` PR number from a title."""
    text = str(title or "").strip()
    if not text:
        return None
    match = _REPLACES_PR_SUFFIX_RE.search(text)
    if not match:
        return None
    for group in match.groups():
        if group:
            num = int(group)
            return num if num > 0 else None
    return None


def normalize_pr_title(title: str) -> str:
    """Normalize a PR title for duplicate comparison."""
    text = str(title or "").strip()
    while True:
        stripped = _DUPLICATE_TITLE_PREFIX_RE.sub("", text, count=1).strip()
        if stripped == text:
            break
        text = stripped
    text = _REPLACES_PR_SUFFIX_RE.sub("", text).strip()
    return re.sub(r"\s+", " ", text).lower()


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
) -> tuple[float, tuple[str, ...]]:
    """Return ``(jaccard_ratio, sorted_overlapping_files)`` for two file sets."""
    if not files_a or not files_b:
        return 0.0, ()
    intersection = files_a & files_b
    if not intersection:
        return 0.0, ()
    union_count = len(files_a | files_b)
    return len(intersection) / union_count, tuple(sorted(intersection))


def is_excluded_branch(
    head_ref_name: str,
    exclude_branch_patterns: Sequence[str] = (),
) -> bool:
    """Return True when ``head_ref_name`` matches any configured exclusion pattern."""
    ref = str(head_ref_name or "").strip()
    if ref.startswith("refs/heads/"):
        ref = ref[len("refs/heads/") :]
    ref_lower = ref.lower()
    if not ref_lower:
        return False
    for raw_pattern in exclude_branch_patterns:
        pattern = str(raw_pattern or "").strip().lower()
        if not pattern:
            continue
        if pattern in ref_lower:
            return True
    return False


def _normalize_allowed_bot_logins(
    allowed_bot_logins: Iterable[str] | None,
) -> frozenset[str]:
    if allowed_bot_logins is None:
        return DEFAULT_BOT_AUTHOR_LOGINS
    normalized = {str(login).strip().lower() for login in allowed_bot_logins if str(login).strip()}
    return frozenset(normalized) if normalized else DEFAULT_BOT_AUTHOR_LOGINS


def is_allowed_bot_author(
    author_login: str,
    author_typename: str = "",
    *,
    allowed_bot_logins: Iterable[str] | None = None,
) -> bool:
    """Return True when the author is one of the allowed audit bot accounts."""
    cleaned = str(author_login or "").strip().lower()
    if not cleaned:
        return False
    allowed = _normalize_allowed_bot_logins(allowed_bot_logins)
    if cleaned in allowed:
        return True
    if str(author_typename or "").strip().lower() == "bot" and f"{cleaned}[bot]" in allowed:
        return True
    return False


def is_automated_bot_author(
    author_login: str,
    author_typename: str = "",
    *,
    allowed_bot_logins: Iterable[str] | None = None,
) -> bool:
    """Return True when author metadata identifies a bot account; fail closed on humans/empty.

    Uses GraphQL ``author.__typename == "Bot"`` first so GitHub App bots such as
    ``google-labs-stitch`` and ``coderabbitai`` (whose GraphQL ``login`` omits
    ``[bot]``) are reliably classified as bots.
    """
    if str(author_typename or "").strip().lower() == "bot":
        return True
    cleaned = str(author_login or "").strip().lower()
    if not cleaned:
        return False
    if is_allowed_bot_author(cleaned, author_typename, allowed_bot_logins=allowed_bot_logins):
        return True
    if cleaned in DEPENDABOT_AUTHOR_LOGINS:
        return True
    if cleaned in KNOWN_BOT_LOGINS:
        return True
    return cleaned.endswith("[bot]")


def has_human_review_or_comment(
    pr: PullRequestSnapshot,
    *,
    allowed_bot_logins: Iterable[str] | None = None,
) -> bool:
    """Return True when a PR has any human review/comment or truncated history (fail closed)."""
    if not pr.reviews_complete or not pr.comments_complete:
        return True
    if pr.review_decision.upper() == "APPROVED":
        return True
    for review in pr.latest_reviews:
        if is_automated_bot_author(
            review.author_login,
            review.author_typename,
            allowed_bot_logins=allowed_bot_logins,
        ):
            continue
        if review.state.upper() in {"APPROVED", "CHANGES_REQUESTED", "COMMENTED"}:
            return True
    for comment in pr.comments:
        if not is_automated_bot_author(
            comment.author_login,
            comment.author_typename,
            allowed_bot_logins=allowed_bot_logins,
        ):
            return True
    return False


def has_auto_close_opt_out_label(pr: PullRequestSnapshot) -> bool:
    """Return True when a PR carries an explicit opt-out label."""
    return any(
        str(label or "").strip().lower() in AUTO_CLOSE_OPT_OUT_LABELS
        for label in pr.labels
    )


def was_reopened_after_bot_closure(
    pr: PullRequestSnapshot,
    *,
    allowed_bot_logins: Iterable[str] | None = None,
) -> bool:
    """Return True when an open PR already has an audit auto-close comment."""
    for comment in pr.comments:
        if COMMENT_MARKER not in comment.body and LEGACY_COMMENT_MARKER not in comment.body:
            continue
        if not is_allowed_bot_author(
            comment.author_login,
            comment.author_typename,
            allowed_bot_logins=allowed_bot_logins,
        ):
            continue
        if (
            AUTO_CLOSE_COMMENT_MARKER in comment.body
            or LEGACY_AUTO_CLOSE_COMMENT_MARKER in comment.body
            or "#### Closed as Zero-Diff" in comment.body
        ):
            return True
    return False


def format_duplicate_match_reason(info: DuplicatePrInfo) -> str:
    """Format a human-readable explanation of why a PR matched a canonical PR."""
    reasons: list[str] = []
    if info.matched_by_title:
        reasons.append("identical normalized title")
    if info.matched_by_branch_slug:
        if info.branch_slug:
            reasons.append(f"shared branch slug (`{info.branch_slug}`)")
        else:
            reasons.append("shared branch slug")
    if info.matched_by_replaces:
        if info.replaces_target_number is not None:
            reasons.append(f"replacement reference (`Replaces #{info.replaces_target_number}`)")
        else:
            reasons.append("replacement reference")
    if info.file_overlap_ratio is not None and info.overlapping_file_count > 0:
        pct = round(info.file_overlap_ratio * 100)
        reasons.append(
            f"changed-file overlap {pct}% (Jaccard {info.file_overlap_ratio:.2f}, "
            f"{info.overlapping_file_count} overlapping file(s))"
        )
    return "; ".join(reasons) if reasons else "connected duplicate group"


def detect_duplicate_prs(
    pull_requests: Sequence[PullRequestSnapshot],
    *,
    jaccard_threshold: float = DEFAULT_JACCARD_THRESHOLD,
    min_overlapping_files: int = DEFAULT_MIN_OVERLAPPING_FILES,
    exclude_branch_patterns: Sequence[str] = (),
) -> tuple[dict[int, DuplicatePrInfo], dict[int, tuple[PartialOverlapInfo, ...]]]:
    """Group open non-draft same-repo duplicate PRs and also collect partial file overlaps."""
    eligible: list[PullRequestSnapshot] = []
    seen: set[int] = set()
    for pr in sorted(pull_requests, key=lambda item: item.number):
        if pr.number in seen:
            continue
        seen.add(pr.number)
        if pr.is_draft or pr.is_cross_repository:
            continue
        if is_excluded_branch(pr.head_ref_name, exclude_branch_patterns):
            continue
        eligible.append(pr)

    if len(eligible) < 2:
        return {}, {}

    by_base: dict[str, list[PullRequestSnapshot]] = {}
    for pr in eligible:
        by_base.setdefault(pr.base_ref_name, []).append(pr)

    duplicate_map: dict[int, DuplicatePrInfo] = {}
    partial_overlap_lists: dict[int, list[PartialOverlapInfo]] = {}

    for group_prs in by_base.values():
        if len(group_prs) < 2:
            continue

        norm_titles = {pr.number: normalize_pr_title(pr.title) for pr in group_prs}
        branch_slugs = {pr.number: extract_branch_slug(pr.head_ref_name) for pr in group_prs}
        replaces_targets = {
            pr.number: (
                pr.replaces_pr_number
                if pr.replaces_pr_number is not None and pr.replaces_pr_number != pr.number
                else None
            )
            for pr in group_prs
        }
        file_sets = {
            pr.number: _normalize_changed_files_set(pr.changed_files)
            if pr.files_complete
            else frozenset()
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
            tuple[bool, float | None, tuple[str, ...], bool, int | None, bool, str],
        ] = {}

        for i in range(len(group_prs)):
            pr_a = group_prs[i]
            title_a = norm_titles[pr_a.number]
            slug_a = branch_slugs[pr_a.number]
            files_a = file_sets[pr_a.number]
            target_a = replaces_targets[pr_a.number]

            for j in range(i + 1, len(group_prs)):
                pr_b = group_prs[j]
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
                overlapping_files: tuple[str, ...] = ()
                matched_by_files = False
                if pr_a.files_complete and pr_b.files_complete and files_a and files_b:
                    jaccard, shared = compute_file_jaccard(files_a, files_b)
                    if shared:
                        if len(shared) >= min_overlapping_files and jaccard >= jaccard_threshold:
                            matched_by_files = True
                            file_overlap_ratio = jaccard
                            overlapping_files = shared
                        else:
                            partial_overlap_lists.setdefault(pr_a.number, []).append(
                                PartialOverlapInfo(
                                    other_pr_number=pr_b.number,
                                    jaccard_ratio=jaccard,
                                    overlapping_files=shared,
                                )
                            )
                            partial_overlap_lists.setdefault(pr_b.number, []).append(
                                PartialOverlapInfo(
                                    other_pr_number=pr_a.number,
                                    jaccard_ratio=jaccard,
                                    overlapping_files=shared,
                                )
                            )

                if matched_by_title or matched_by_files or matched_by_replaces or matched_by_branch_slug:
                    union(pr_a.number, pr_b.number)
                    key = (min(pr_a.number, pr_b.number), max(pr_a.number, pr_b.number))
                    edge_reasons[key] = (
                        matched_by_title,
                        file_overlap_ratio,
                        overlapping_files,
                        matched_by_replaces,
                        replaces_target,
                        matched_by_branch_slug,
                        matched_slug,
                    )

        components: dict[int, list[PullRequestSnapshot]] = {}
        for pr in group_prs:
            components.setdefault(find(pr.number), []).append(pr)

        for members in components.values():
            if len(members) < 2:
                continue
            members_by_number = {m.number: m for m in members}

            def _is_empty(item: PullRequestSnapshot) -> bool:
                return item.files_complete and not item.changed_files

            def _is_conflicting(item: PullRequestSnapshot) -> bool:
                return (
                    item.mergeable.upper() == "CONFLICTING"
                    or item.merge_state_status.upper() == "DIRTY"
                )

            def _is_viable(item: PullRequestSnapshot) -> bool:
                return not _is_empty(item) and not _is_conflicting(item)

            superseded_numbers: set[int] = set()
            for item in members:
                if not _is_viable(item):
                    continue
                target = replaces_targets[item.number]
                if target is not None and target in members_by_number and target != item.number:
                    superseded_numbers.add(target)

            def canonical_key(
                item: PullRequestSnapshot,
            ) -> tuple[bool, bool, bool, bool, int]:
                return (
                    not item.in_merge_queue,
                    _is_empty(item),
                    _is_conflicting(item),
                    item.number in superseded_numbers,
                    item.number,
                )

            canonical = min(members, key=canonical_key)
            member_numbers = tuple(sorted(m.number for m in members))

            for member in members:
                if member.number == canonical.number:
                    continue
                pair_key = (min(member.number, canonical.number), max(member.number, canonical.number))
                reason = edge_reasons.get(pair_key)
                if reason is None:
                    for other_num in member_numbers:
                        if other_num == member.number:
                            continue
                        candidate_key = (min(member.number, other_num), max(member.number, other_num))
                        if candidate_key in edge_reasons:
                            reason = edge_reasons[candidate_key]
                            break
                (
                    matched_by_title,
                    file_overlap_ratio,
                    overlapping_files,
                    matched_by_replaces,
                    replaces_target,
                    matched_by_branch_slug,
                    matched_slug,
                ) = (
                    reason if reason is not None else (False, None, (), False, None, False, "")
                )
                duplicate_map[member.number] = DuplicatePrInfo(
                    canonical_pr_number=canonical.number,
                    sibling_pr_numbers=tuple(n for n in member_numbers if n != member.number),
                    matched_by_title=matched_by_title,
                    file_overlap_ratio=file_overlap_ratio,
                    overlapping_file_count=len(overlapping_files),
                    overlapping_files=overlapping_files,
                    matched_by_replaces=matched_by_replaces,
                    replaces_target_number=replaces_target,
                    matched_by_branch_slug=matched_by_branch_slug,
                    branch_slug=matched_slug,
                )

    partial_overlaps: dict[int, tuple[PartialOverlapInfo, ...]] = {
        pr_num: tuple(sorted(items, key=lambda item: (-item.jaccard_ratio, item.other_pr_number)))
        for pr_num, items in partial_overlap_lists.items()
    }
    return duplicate_map, partial_overlaps


def classify_pr(
    pr: PullRequestSnapshot,
    *,
    duplicate_info: DuplicatePrInfo | None = None,
    partial_overlaps: tuple[PartialOverlapInfo, ...] = (),
    exclude_branch_patterns: Sequence[str] = (),
    allowed_bot_logins: Iterable[str] | None = None,
) -> AuditDecision:
    """Classify an open pull request for deduplication and zero-diff cleanup."""
    if pr.is_draft:
        return AuditDecision(classification="skipped", skip_reason="draft PR")
    if pr.is_cross_repository:
        return AuditDecision(classification="skipped", skip_reason="cross-repository fork PR")
    if is_excluded_branch(pr.head_ref_name, exclude_branch_patterns):
        return AuditDecision(
            classification="skipped",
            is_excluded_branch=True,
            skip_reason=f"excluded sync branch `{pr.head_ref_name}`",
        )

    is_empty_diff = pr.files_complete and len(pr.changed_files) == 0
    has_human = has_human_review_or_comment(pr, allowed_bot_logins=allowed_bot_logins)

    if is_empty_diff:
        if (
            not pr.in_merge_queue
            and not has_human
            and not has_auto_close_opt_out_label(pr)
            and not was_reopened_after_bot_closure(pr, allowed_bot_logins=allowed_bot_logins)
        ):
            reason = (
                f"PR has 0 changed files against `{pr.base_ref_name}` "
                "and no human comments or reviews"
            )
            desired = frozenset({LABEL_DUPLICATE_PR}) if duplicate_info is not None else frozenset()
            return AuditDecision(
                classification="zero-diff-close",
                is_empty_diff=True,
                has_human_activity=False,
                is_duplicate=duplicate_info is not None,
                duplicate_info=duplicate_info,
                should_close=True,
                close_reason=reason,
                desired_labels=desired,
            )
        desired = frozenset({LABEL_DUPLICATE_PR}) if duplicate_info is not None else frozenset()
        return AuditDecision(
            classification="zero-diff-waiting",
            is_empty_diff=True,
            has_human_activity=has_human,
            is_duplicate=duplicate_info is not None,
            duplicate_info=duplicate_info,
            should_close=False,
            desired_labels=desired,
        )

    if duplicate_info is not None:
        return AuditDecision(
            classification="duplicate",
            is_empty_diff=False,
            has_human_activity=has_human,
            is_duplicate=True,
            duplicate_info=duplicate_info,
            partial_overlaps=partial_overlaps,
            should_close=False,
            desired_labels=frozenset({LABEL_DUPLICATE_PR}),
        )

    if partial_overlaps:
        return AuditDecision(
            classification="partial-overlap",
            is_empty_diff=False,
            has_human_activity=has_human,
            partial_overlaps=partial_overlaps,
        )

    return AuditDecision(
        classification="clean",
        is_empty_diff=False,
        has_human_activity=has_human,
    )


def render_audit_comment(decision: AuditDecision, pr: PullRequestSnapshot) -> str | None:
    """Render an idempotent bot comment for actionable decisions, else None."""
    if decision.should_close and decision.close_reason:
        lines = [
            COMMENT_MARKER,
            AUTO_CLOSE_COMMENT_MARKER,
            "### PR Deduplication Audit",
            "",
            "#### Closed as Zero-Diff",
            "",
            f"- **Reason**: {decision.close_reason}",
            f"- **Base branch**: `{pr.base_ref_name}`",
        ]
        if decision.duplicate_info is not None:
            lines.append(f"- **Canonical PR**: #{decision.duplicate_info.canonical_pr_number}")
        lines.extend(
            [
                "",
                "If this closure was unexpected, reopen the pull request or apply the "
                "`keep-open` label and the audit will not close it again.",
            ]
        )
        return "\n".join(lines)

    if decision.is_duplicate and decision.duplicate_info is not None:
        info = decision.duplicate_info
        reason = format_duplicate_match_reason(info)
        lines = [
            COMMENT_MARKER,
            "### PR Deduplication Audit",
            "",
            "#### Potential Duplicate PR Detected",
            "",
            f"- **Canonical PR**: #{info.canonical_pr_number}",
            f"- **Match reason**: {reason}",
        ]
        if info.overlapping_files:
            sample = ", ".join(f"`{path}`" for path in info.overlapping_files[:10])
            suffix = (
                f" (+{len(info.overlapping_files) - 10} more)"
                if len(info.overlapping_files) > 10
                else ""
            )
            lines.append(f"- **Overlapping files**: {sample}{suffix}")
        lines.extend(
            [
                "",
                f"This PR has been labeled `{LABEL_DUPLICATE_PR}` in label-and-comment mode "
                f"(not auto-closed). Please consolidate changes into #{info.canonical_pr_number} "
                "or close this PR if it is superseded.",
            ]
        )
        return "\n".join(lines)

    if decision.is_empty_diff:
        lines = [
            COMMENT_MARKER,
            "### PR Deduplication Audit",
            "",
            "#### Empty Diff Detected",
            "",
            f"- This pull request currently has **0 changed files** against `{pr.base_ref_name}`.",
            "- Auto-closure was skipped because human comments/reviews, an opt-out label, "
            "or a manual reopen was detected.",
            "- Please close this pull request if its changes have already landed.",
        ]
        return "\n".join(lines)

    return None


def find_existing_audit_comment(
    pr: PullRequestSnapshot,
    *,
    allowed_bot_logins: Iterable[str] | None = None,
) -> ExistingComment | None:
    """Return the latest existing audit bot comment (current or legacy marker)."""
    latest: ExistingComment | None = None
    for comment in pr.comments:
        if COMMENT_MARKER not in comment.body and LEGACY_COMMENT_MARKER not in comment.body:
            continue
        if not is_allowed_bot_author(
            comment.author_login,
            comment.author_typename,
            allowed_bot_logins=allowed_bot_logins,
        ):
            continue
        latest = comment
    return latest


def plan_actions(
    pr: PullRequestSnapshot,
    decision: AuditDecision,
    *,
    allowed_bot_logins: Iterable[str] | None = None,
) -> AuditActionPlan:
    """Compute idempotent label, comment, and close actions for a PR."""
    if decision.classification == "skipped":
        return AuditActionPlan()

    existing_labels = set(pr.labels)
    managed_names = set(MANAGED_LABELS.keys())
    labels_to_add = tuple(sorted(decision.desired_labels - existing_labels))
    labels_to_remove = tuple(sorted((existing_labels & managed_names) - decision.desired_labels))

    comment_body = render_audit_comment(decision, pr)
    existing_comment = find_existing_audit_comment(pr, allowed_bot_logins=allowed_bot_logins)

    comment_action = "none"
    comment_id: int | None = None
    if comment_body is not None:
        if existing_comment is None:
            comment_action = "create"
        elif existing_comment.body.strip() != comment_body.strip():
            comment_action = "update"
            comment_id = existing_comment.database_id

    return AuditActionPlan(
        labels_to_add=labels_to_add,
        labels_to_remove=labels_to_remove,
        comment_action=comment_action,
        comment_id=comment_id,
        comment_body=comment_body if comment_action != "none" else None,
        close_pr=decision.should_close,
        close_reason=decision.close_reason,
    )


class GitHubApiError(RuntimeError):
    """Error raised for GitHub REST or GraphQL API failures."""


class GitHubClient:
    """Minimal GitHub REST + GraphQL client using only Python stdlib."""

    def __init__(self, repo: str, token: str, api_base: str = "https://api.github.com") -> None:
        if "/" not in repo:
            raise ValueError(f"Expected owner/name repo format, got: {repo!r}")
        self.repo = repo
        self.owner, self.name = repo.split("/", 1)
        self.token = token
        self.api_base = api_base.rstrip("/")

    def _request_json(
        self,
        method: str,
        path: str,
        payload: dict[str, Any] | None = None,
    ) -> Any:
        url = path if path.startswith("http") else f"{self.api_base}{path}"
        data = json.dumps(payload).encode("utf-8") if payload is not None else None
        headers = {
            "Accept": "application/vnd.github+json",
            "Authorization": f"Bearer {self.token}",
            "User-Agent": "linkpoint-pr-dedup-audit",
            "X-GitHub-Api-Version": "2022-11-28",
        }
        if data is not None:
            headers["Content-Type"] = "application/json"

        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                raw = response.read().decode("utf-8")
                return json.loads(raw) if raw.strip() else {}
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", errors="replace")
            raise GitHubApiError(f"GitHub API {method} {url} failed ({exc.code}): {body}") from exc

    def graphql(self, query: str, variables: dict[str, Any]) -> dict[str, Any]:
        response = self._request_json(
            "POST",
            "/graphql",
            {"query": query, "variables": variables},
        )
        errors = response.get("errors")
        if errors:
            raise GitHubApiError(f"GraphQL error: {json.dumps(errors)}")
        return response.get("data") or {}

    def _paginate_pr_connection(
        self,
        pr_node_id: str,
        connection_name: str,
        page_query: str,
        initial_connection: dict[str, Any] | None,
    ) -> tuple[list[dict[str, Any]], bool]:
        conn = initial_connection or {}
        nodes: list[dict[str, Any]] = [
            node for node in (conn.get("nodes") or []) if isinstance(node, dict)
        ]
        page_info = conn.get("pageInfo") or {}
        has_next = bool(page_info.get("hasNextPage"))
        cursor = page_info.get("endCursor")
        pages = 1

        while has_next and cursor and pages < MAX_PAGINATION_PAGES:
            pages += 1
            data = self.graphql(page_query, {"id": pr_node_id, "cursor": cursor})
            pr_node = data.get("node") or {}
            next_conn = pr_node.get(connection_name) or {}
            nodes.extend(
                node for node in (next_conn.get("nodes") or []) if isinstance(node, dict)
            )
            page_info = next_conn.get("pageInfo") or {}
            has_next = bool(page_info.get("hasNextPage"))
            cursor = page_info.get("endCursor")

        return nodes, not has_next

    def fetch_open_pull_requests(self, base_branch: str) -> list[PullRequestSnapshot]:
        snapshots: list[PullRequestSnapshot] = []
        cursor: str | None = None
        pages = 0

        while pages < MAX_PAGINATION_PAGES:
            pages += 1
            data = self.graphql(
                OPEN_PRS_GRAPHQL_QUERY,
                {
                    "owner": self.owner,
                    "name": self.name,
                    "baseRefName": base_branch,
                    "cursor": cursor,
                },
            )
            repo_node = data.get("repository") or {}
            prs_conn = repo_node.get("pullRequests") or {}
            for node in prs_conn.get("nodes") or []:
                if not isinstance(node, dict):
                    continue
                node_id = str(node.get("id") or "")
                file_nodes, files_complete = self._paginate_pr_connection(
                    node_id, "files", PR_FILES_PAGE_QUERY, node.get("files")
                )
                comment_nodes, comments_complete = self._paginate_pr_connection(
                    node_id, "comments", PR_COMMENTS_PAGE_QUERY, node.get("comments")
                )
                review_nodes, reviews_complete = self._paginate_pr_connection(
                    node_id,
                    "latestReviews",
                    PR_LATEST_REVIEWS_PAGE_QUERY,
                    node.get("latestReviews"),
                )
                author = node.get("author") or {}
                labels = tuple(
                    str(item.get("name"))
                    for item in ((node.get("labels") or {}).get("nodes") or [])
                    if isinstance(item, dict) and item.get("name")
                )
                changed_files = tuple(
                    str(item.get("path"))
                    for item in file_nodes
                    if item.get("path")
                )
                comments = tuple(
                    ExistingComment(
                        database_id=int(item.get("databaseId") or 0),
                        body=str(item.get("body") or ""),
                        author_login=str((item.get("author") or {}).get("login") or ""),
                        author_typename=str((item.get("author") or {}).get("__typename") or ""),
                        created_at=str(item.get("createdAt") or ""),
                    )
                    for item in comment_nodes
                )
                reviews = tuple(
                    PullRequestReview(
                        author_login=str((item.get("author") or {}).get("login") or ""),
                        author_typename=str((item.get("author") or {}).get("__typename") or ""),
                        state=str(item.get("state") or ""),
                    )
                    for item in review_nodes
                )
                snapshots.append(
                    PullRequestSnapshot(
                        node_id=node_id,
                        number=int(node["number"]),
                        title=str(node.get("title") or ""),
                        url=str(node.get("url") or ""),
                        is_draft=bool(node.get("isDraft")),
                        is_cross_repository=bool(node.get("isCrossRepository")),
                        mergeable=str(node.get("mergeable") or ""),
                        merge_state_status=str(node.get("mergeStateStatus") or ""),
                        base_ref_name=str(node.get("baseRefName") or base_branch),
                        head_ref_name=str(node.get("headRefName") or ""),
                        labels=labels,
                        changed_files=changed_files,
                        files_complete=files_complete,
                        comments=comments,
                        comments_complete=comments_complete,
                        review_decision=str(node.get("reviewDecision") or ""),
                        latest_reviews=reviews,
                        reviews_complete=reviews_complete,
                        author_login=str(author.get("login") or ""),
                        author_typename=str(author.get("__typename") or ""),
                        updated_at=str(node.get("updatedAt") or ""),
                        in_merge_queue=node.get("mergeQueueEntry") is not None,
                    )
                )

            page_info = prs_conn.get("pageInfo") or {}
            if not page_info.get("hasNextPage") or not page_info.get("endCursor"):
                break
            cursor = str(page_info["endCursor"])

        return snapshots

    def ensure_label(self, label_name: str) -> None:
        meta = MANAGED_LABELS.get(label_name)
        if not meta:
            return
        try:
            self._request_json(
                "POST",
                f"/repos/{self.repo}/labels",
                {
                    "name": label_name,
                    "color": meta["color"],
                    "description": meta["description"],
                },
            )
        except GitHubApiError as exc:
            message = str(exc).lower()
            if "already_exists" in message or "(422)" in message:
                return
            raise

    def add_labels(self, pr_number: int, labels: Sequence[str]) -> None:
        if not labels:
            return
        for label in labels:
            self.ensure_label(label)
        self._request_json(
            "POST",
            f"/repos/{self.repo}/issues/{pr_number}/labels",
            {"labels": list(labels)},
        )

    def remove_label(self, pr_number: int, label: str) -> None:
        encoded = urllib.parse.quote(label, safe="")
        try:
            self._request_json(
                "DELETE",
                f"/repos/{self.repo}/issues/{pr_number}/labels/{encoded}",
            )
        except GitHubApiError as exc:
            if "(404)" in str(exc):
                return
            raise

    def create_comment(self, pr_number: int, body: str) -> None:
        self._request_json(
            "POST",
            f"/repos/{self.repo}/issues/{pr_number}/comments",
            {"body": body},
        )

    def update_comment(self, comment_id: int, body: str) -> None:
        self._request_json(
            "PATCH",
            f"/repos/{self.repo}/issues/comments/{comment_id}",
            {"body": body},
        )

    def close_pull_request(self, pull_request_id: str) -> bool:
        try:
            self.graphql(CLOSE_PULL_REQUEST_MUTATION, {"pullRequestId": pull_request_id})
            return True
        except GitHubApiError as exc:
            message = str(exc).lower()
            if any(phrase in message for phrase in IGNORABLE_CLOSE_PR_ERRORS):
                return False
            raise


def load_pull_requests_from_json(path: Path) -> list[PullRequestSnapshot]:
    """Load PR snapshots from a JSON fixture file for offline dry-run verification."""
    raw = json.loads(path.read_text(encoding="utf-8"))
    items = raw.get("pull_requests", raw) if isinstance(raw, dict) else raw
    snapshots: list[PullRequestSnapshot] = []
    for item in items:
        comments = tuple(
            ExistingComment(
                database_id=int(c.get("database_id") or 0),
                body=str(c.get("body") or ""),
                author_login=str(c.get("author_login") or ""),
                author_typename=str(c.get("author_typename") or ""),
                created_at=str(c.get("created_at") or ""),
            )
            for c in (item.get("comments") or ())
        )
        reviews = tuple(
            PullRequestReview(
                author_login=str(r.get("author_login") or ""),
                author_typename=str(r.get("author_typename") or ""),
                state=str(r.get("state") or ""),
            )
            for r in (item.get("latest_reviews") or ())
        )
        snapshots.append(
            PullRequestSnapshot(
                node_id=str(item.get("node_id") or f"PR_{item['number']}"),
                number=int(item["number"]),
                title=str(item.get("title") or ""),
                url=str(item.get("url") or ""),
                is_draft=bool(item.get("is_draft", False)),
                is_cross_repository=bool(item.get("is_cross_repository", False)),
                mergeable=str(item.get("mergeable") or "MERGEABLE"),
                merge_state_status=str(item.get("merge_state_status") or "CLEAN"),
                base_ref_name=str(item.get("base_ref_name") or "main"),
                head_ref_name=str(item.get("head_ref_name") or ""),
                labels=tuple(item.get("labels") or ()),
                changed_files=tuple(item.get("changed_files") or ()),
                files_complete=bool(item.get("files_complete", True)),
                comments=comments,
                comments_complete=bool(item.get("comments_complete", True)),
                review_decision=str(item.get("review_decision") or ""),
                latest_reviews=reviews,
                reviews_complete=bool(item.get("reviews_complete", True)),
                author_login=str(item.get("author_login") or ""),
                author_typename=str(item.get("author_typename") or ""),
                replaces_pr_number=item.get("replaces_pr_number"),
                updated_at=str(item.get("updated_at") or ""),
                in_merge_queue=bool(item.get("in_merge_queue", False)),
            )
        )
    return snapshots


def audit_pull_requests(
    *,
    client: Any,
    pull_requests: Sequence[PullRequestSnapshot],
    dry_run: bool = False,
    target_pr_number: int | None = None,
    jaccard_threshold: float = DEFAULT_JACCARD_THRESHOLD,
    min_overlapping_files: int = DEFAULT_MIN_OVERLAPPING_FILES,
    exclude_branch_patterns: Sequence[str] = (),
    allowed_bot_logins: Iterable[str] | None = None,
) -> list[dict[str, Any]]:
    """Run deduplication and zero-diff cleanup across open PRs and execute planned actions."""
    duplicate_map, partial_overlap_map = detect_duplicate_prs(
        pull_requests,
        jaccard_threshold=jaccard_threshold,
        min_overlapping_files=min_overlapping_files,
        exclude_branch_patterns=exclude_branch_patterns,
    )

    results: list[dict[str, Any]] = []
    for pr in sorted(pull_requests, key=lambda item: item.number):
        if target_pr_number is not None and pr.number != target_pr_number:
            continue

        dup_info = duplicate_map.get(pr.number)
        partials = partial_overlap_map.get(pr.number, ())
        decision = classify_pr(
            pr,
            duplicate_info=dup_info,
            partial_overlaps=partials,
            exclude_branch_patterns=exclude_branch_patterns,
            allowed_bot_logins=allowed_bot_logins,
        )
        plan = plan_actions(pr, decision, allowed_bot_logins=allowed_bot_logins)

        if not dry_run and client is not None:
            if plan.labels_to_add:
                client.add_labels(pr.number, plan.labels_to_add)
            for label in plan.labels_to_remove:
                client.remove_label(pr.number, label)
            if plan.comment_action == "create" and plan.comment_body:
                client.create_comment(pr.number, plan.comment_body)
            elif (
                plan.comment_action == "update"
                and plan.comment_id is not None
                and plan.comment_body
            ):
                client.update_comment(plan.comment_id, plan.comment_body)
            if plan.close_pr:
                client.close_pull_request(pr.node_id)

        results.append(
            {
                "number": pr.number,
                "title": pr.title,
                "head_ref_name": pr.head_ref_name,
                "classification": decision.classification,
                "is_excluded_branch": decision.is_excluded_branch,
                "skip_reason": decision.skip_reason,
                "is_empty_diff": decision.is_empty_diff,
                "has_human_activity": decision.has_human_activity,
                "is_duplicate": decision.is_duplicate,
                "canonical_pr_number": (
                    decision.duplicate_info.canonical_pr_number
                    if decision.duplicate_info is not None
                    else None
                ),
                "duplicate_reason": (
                    format_duplicate_match_reason(decision.duplicate_info)
                    if decision.duplicate_info is not None
                    else None
                ),
                "partial_overlaps": [
                    {
                        "other_pr_number": item.other_pr_number,
                        "jaccard_ratio": round(item.jaccard_ratio, 4),
                        "overlapping_files": list(item.overlapping_files),
                    }
                    for item in decision.partial_overlaps
                ],
                "should_close": decision.should_close,
                "close_reason": decision.close_reason,
                "labels_to_add": list(plan.labels_to_add),
                "labels_to_remove": list(plan.labels_to_remove),
                "comment_action": plan.comment_action,
                "dry_run": dry_run,
            }
        )

    return results


def render_step_summary(repo: str, results: Sequence[dict[str, Any]], *, dry_run: bool) -> str:
    """Render a Markdown summary table suitable for ``GITHUB_STEP_SUMMARY``."""
    mode = "dry-run" if dry_run else "apply"
    lines = [
        f"## PR Deduplication Audit (`{repo}` — `{mode}`)",
        "",
        f"- Audited pull requests: **{len(results)}**",
        f"- Zero-diff closures: **{sum(1 for r in results if r['should_close'])}**",
        f"- Duplicate PRs labeled: **{sum(1 for r in results if r['is_duplicate'])}**",
        f"- Partial file overlaps: **{sum(1 for r in results if r['classification'] == 'partial-overlap')}**",
        f"- Skipped / excluded: **{sum(1 for r in results if r['classification'] == 'skipped')}**",
        "",
        "| PR | Branch | Classification | Details |",
        "| --- | --- | --- | --- |",
    ]
    for item in results:
        details: list[str] = []
        if item["skip_reason"]:
            details.append(str(item["skip_reason"]))
        if item["close_reason"]:
            details.append(f"close: {item['close_reason']}")
        if item["canonical_pr_number"] is not None:
            details.append(
                f"canonical #{item['canonical_pr_number']} ({item['duplicate_reason']})"
            )
        if item["partial_overlaps"]:
            overlap_strs = [
                f"#{ov['other_pr_number']} ({', '.join(ov['overlapping_files'][:3])})"
                for ov in item["partial_overlaps"]
            ]
            details.append("partial overlap: " + "; ".join(overlap_strs))
        detail_text = "; ".join(details) if details else "ok"
        lines.append(
            f"| #{item['number']} | `{item['head_ref_name']}` | `{item['classification']}` | {detail_text} |"
        )
    lines.append("")
    return "\n".join(lines)


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Audit open pull requests for duplicates and zero-diff cleanup."
    )
    parser.add_argument("--repo", required=True, help="Target repository in owner/name format")
    parser.add_argument("--base-branch", default="main", help="Base branch to audit (default: main)")
    parser.add_argument(
        "--jaccard-threshold",
        type=float,
        default=DEFAULT_JACCARD_THRESHOLD,
        help=f"Minimum Jaccard file overlap ratio for duplicates (default: {DEFAULT_JACCARD_THRESHOLD})",
    )
    parser.add_argument(
        "--min-overlapping-files",
        type=int,
        default=DEFAULT_MIN_OVERLAPPING_FILES,
        help=f"Minimum overlapping file count for Jaccard matches (default: {DEFAULT_MIN_OVERLAPPING_FILES})",
    )
    parser.add_argument(
        "--exclude-branch-pattern",
        action="append",
        default=[],
        help="Case-insensitive substring pattern of head branch names to exclude (repeatable)",
    )
    parser.add_argument(
        "--pr-number",
        type=int,
        default=None,
        help="Optional single PR number to act on (still compares against all open PRs)",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Evaluate and print decisions without mutating labels, comments, or PR state",
    )
    parser.add_argument(
        "--input-json",
        type=Path,
        default=None,
        help="Optional local JSON fixture of PR snapshots for offline dry-run verification",
    )
    parser.add_argument(
        "--json-out",
        type=Path,
        default=None,
        help="Optional file path to write JSON audit results",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    dry_run = bool(args.dry_run)

    client: GitHubClient | None = None
    if args.input_json is not None:
        pull_requests = load_pull_requests_from_json(args.input_json)
        dry_run = True
    else:
        token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN") or ""
        if not token:
            print(
                "::error::Missing GH_TOKEN or GITHUB_TOKEN environment variable.",
                file=sys.stderr,
            )
            return 1
        client = GitHubClient(repo=args.repo, token=token)
        pull_requests = client.fetch_open_pull_requests(args.base_branch)

    results = audit_pull_requests(
        client=client,
        pull_requests=pull_requests,
        dry_run=dry_run,
        target_pr_number=args.pr_number,
        jaccard_threshold=args.jaccard_threshold,
        min_overlapping_files=args.min_overlapping_files,
        exclude_branch_patterns=args.exclude_branch_pattern,
    )

    payload = {
        "repo": args.repo,
        "base_branch": args.base_branch,
        "dry_run": dry_run,
        "upstream_source": f"{UPSTREAM_SOURCE_REPO}@{UPSTREAM_SOURCE_SHA}",
        "results": results,
    }
    if args.json_out is not None:
        args.json_out.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")

    summary_md = render_step_summary(args.repo, results, dry_run=dry_run)
    print(summary_md)

    step_summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if step_summary_path:
        with open(step_summary_path, "a", encoding="utf-8") as handle:
            handle.write(summary_md)

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
