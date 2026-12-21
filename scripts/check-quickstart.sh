#!/usr/bin/env bash
# Run the three README files as an independent consumer of the published library.
set -euo pipefail
cd "$(dirname "$0")/.."
project=$(mktemp -d)
trap 'rm -rf "$project"' EXIT
mkdir -p "$project/src/main/kotlin"

# In reading order: Main.kt, settings.gradle.kts, build.gradle.kts, expected stdout.
awk -v dir="$project" '
  BEGIN {
    files[1] = "src/main/kotlin/Main.kt"
    files[2] = "settings.gradle.kts"
    files[3] = "build.gradle.kts"
    files[4] = "expected.txt"
  }
  /^```(kotlin|text)$/ { if (++n > 4) exit 1; file = dir "/" files[n]; next }
  /^```$/ { file = ""; next }
  file { print > file }
  END { if (n != 4 || file) exit 1 }
' Readme.md || { echo "Expected three Kotlin blocks and one output block in Readme.md" >&2; exit 1; }

./gradlew -q --console=plain -p "$project" run "$@" > "$project/actual.txt"
diff -u "$project/expected.txt" "$project/actual.txt"
