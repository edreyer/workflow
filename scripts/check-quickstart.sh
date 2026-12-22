#!/usr/bin/env bash
# Runs the README's "Try it" project against this checkout and compares what it prints.
set -euo pipefail
cd "$(dirname "$0")/.."
project=$(mktemp -d)
trap 'rm -rf "$project"' EXIT
mkdir -p "$project/src/main/kotlin"

# A bold line such as **build.gradle.kts** names the code block after it.
awk -v dir="$project" '
  /^\*\*[^*]+\*\*$/ { gsub(/\*/, ""); name = $0; next }
  /^```/ && file { file = ""; next }
  /^```/ && name { file = dir "/" name; name = ""; n++; next }
  file { print > file }
  END { if (n != 4 || file) exit 1 }
' Readme.md || { echo "Expected three named files and an Output block in Readme.md" >&2; exit 1; }

# The included build stands in for the published library, so the README can name a version before its release.
./gradlew -q --console=plain -p "$project" --include-build "$PWD" run "$@" > "$project/actual.txt"
diff -u "$project/Output" "$project/actual.txt"
