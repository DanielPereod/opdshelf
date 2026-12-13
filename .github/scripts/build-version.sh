#!/usr/bin/env bash
# Use the UTC commit date so retries keep the same build identifier.
set -euo pipefail
stamp=$(git log -1 --format=%ct)
echo "$(date -u -d "@$stamp" +%Y.%m.%d)-${GITHUB_SHA:0:7}"
