#!/usr/bin/env bash
# Downloads the emoji images and renames them the way Discord names them.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d)"
curl -fsSL https://registry.npmjs.org/emoji-datasource-apple/-/emoji-datasource-apple-16.0.0.tgz | tar xz -C "$tmp"
mkdir -p "$here/assets/emoji"
for file in "$tmp"/package/img/apple/64/*.png; do
	name="$(basename "$file" .png | sed -E 's/(^|-)0+/\1/g')"
	cp "$file" "$here/assets/emoji/emoji-$name.png"
done
rm -rf "$tmp"
