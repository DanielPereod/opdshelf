#!/usr/bin/env bash
# Exercise the release command offline, including retries of a published build.
set -euo pipefail
export LC_ALL=C
export GITHUB_SHA=1234567890abcdef1234567890abcdef12345678
export OPDSHELF_BUILD
OPDSHELF_BUILD=$(.github/scripts/build-version.sh)
[[ "$OPDSHELF_BUILD" == "$(TZ=UTC git log -1 --date=format-local:%Y.%m.%d --format=%cd)-1234567" ]]
gh() {
  echo "$*" > "$record"
  if [[ "$2" == view ]]; then
    [[ "$1" == release && "${PUBLISHED:-}" == yes ]]
  fi
}
export -f gh
script="$PWD/.github/scripts/release-server.sh"
workspace=$(mktemp -d)
trap 'rm -rf "$workspace"' EXIT
cd "$workspace"
export record="$workspace/command"
mkdir release
touch release/opdshelf.apk release/opdshelf-linux-{amd64,arm64}.tar.gz
if bash "$script" 2>/dev/null; then
  echo "Published without the plugin" >&2
  exit 1
fi
touch release/opdshelf.koplugin.zip
bash "$script"
grep -Fx "release create v$OPDSHELF_BUILD --target $GITHUB_SHA --title OPDShelf $OPDSHELF_BUILD --generate-notes --latest SHA256SUMS opdshelf-linux-amd64.tar.gz opdshelf-linux-arm64.tar.gz opdshelf.apk opdshelf.koplugin.zip" "$record"
(cd release && sha256sum --check SHA256SUMS)
PUBLISHED=yes bash "$script"
grep -Fx "release view v$OPDSHELF_BUILD" "$record"
