#!/usr/bin/env bash
# Print true only when the plugin changed and no other product needs a build.
set -euo pipefail

base=${1:-}
if [[ -z "$base" ]] || ! git cat-file -e "$base^{commit}" 2>/dev/null; then
  echo false
elif git diff --quiet "$base" HEAD -- koreader/opdshelf.koplugin/; then
  echo false
elif git diff --quiet --no-renames "$base" HEAD -- . \
    ':(exclude)koreader/opdshelf.koplugin/' ':(exclude)koreader/test/' \
    ':(exclude)docs/sync.md' ':(exclude)README.md' \
    ':(exclude).github/workflows/ci.yml' ':(exclude).github/workflows/docker-publish.yml' \
    ':(exclude).github/workflows/release-apps.yml' ':(exclude).github/workflows/release-scope.yml' \
    ':(exclude).github/scripts/koreader-only.sh' ':(exclude)tests/koreader-only.sh'; then
  echo true
else
  echo false
fi
