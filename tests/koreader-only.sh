#!/usr/bin/env bash
# Check the release scope against actual Git trees, including cross-directory moves.
set -euo pipefail

script="$PWD/.github/scripts/koreader-only.sh"
workspace=$(mktemp -d)
trap 'rm -rf "$workspace"' EXIT
cd "$workspace"
git init -q

snapshot() {
  git add -A
  git -c user.name="Release tests" -c user.email=tests@example.invalid commit -qm "$1"
}

expect_scope() {
  local expected=$1 actual
  actual=$(bash "$script" "$2")
  if [[ "$actual" != "$expected" ]]; then
    echo "$3 expected $expected, got $actual" >&2
    exit 1
  fi
}

mkdir -p koreader/{opdshelf.koplugin,test} src android static/reader docs .github/workflows
echo original > src/main.rs
snapshot baseline
base=$(git rev-parse HEAD)
expect_scope false "$base" "unchanged tree"
touch docs/sync.md .github/workflows/ci.yml
snapshot documentation
expect_scope false "$base" "no plugin changes"
touch koreader/opdshelf.koplugin/main.lua
snapshot plugin
expect_scope true HEAD~1 "plugin alone"
expect_scope true "$base" "plugin, documentation and CI"
expect_scope false "" "manual run"
expect_scope false 0000000000000000000000000000000000000000 "new branch"

for path in src/main.rs android/build.gradle.kts static/reader/xpointer.js Dockerfile .dockerignore; do
  echo changed >> "$path"
  echo update >> koreader/opdshelf.koplugin/main.lua
  snapshot "$path"
  expect_scope false HEAD~1 "plugin and $path"
done
git mv src/main.rs koreader/opdshelf.koplugin/moved.lua
snapshot rename
expect_scope false HEAD~1 "server file moved into plugin"
echo "KOReader release scope passed"
