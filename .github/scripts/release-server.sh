#!/usr/bin/env bash
# Publish the files collected by the stable workflow once per commit.
set -euo pipefail
tag="v${OPDSHELF_BUILD:?}"
if gh release view "$tag" >/dev/null; then
  exit 0
fi
cd release
assets=(opdshelf-linux-{amd64,arm64}.tar.gz opdshelf.apk opdshelf.koplugin.zip)
sha256sum "${assets[@]}" > SHA256SUMS
gh release create "$tag" --target "${GITHUB_SHA:?}" --title "OPDShelf $OPDSHELF_BUILD" \
  --generate-notes --latest SHA256SUMS "${assets[@]}"
