#!/usr/bin/env bash
set -euo pipefail

# Pull request builds normally test a synthetic merge commit, so only count pushes to main.
if ! gh run list --repo "$GITHUB_REPOSITORY" --workflow build.yml \
  --event push --branch main --commit "$GITHUB_SHA" --status success \
  --json headSha,status,conclusion |
  jq -e --arg sha "$GITHUB_SHA" \
    'any(.[]; .headSha == $sha and .status == "completed" and .conclusion == "success")' >/dev/null; then
  echo "::error::Commit $GITHUB_SHA must have a completed, successful Build (build.yml) on main before release."
  exit 1
fi
