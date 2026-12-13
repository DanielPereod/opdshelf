#!/usr/bin/env bash
# Run the exported Linux binary on the host without the Docker runtime image.
set -euo pipefail
export BOOKS_DIR
BOOKS_DIR=$(mktemp -d)
DATA_DIR="$BOOKS_DIR/.opdshelf" HOST=127.0.0.1 PORT=18347 "${1:?expected a server binary}" &
server=$!
trap 'kill "$server" 2>/dev/null || true; wait "$server" || true; rm -rf "$BOOKS_DIR"' EXIT
page=$(curl -fsS --retry 5 --retry-connrefused http://127.0.0.1:18347/admin/settings/about)
grep -Fq "(${OPDSHELF_BUILD:?})" <<<"$page"
