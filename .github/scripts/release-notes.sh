#!/usr/bin/env bash
# Prints the CHANGELOG section of one version, without its heading, for the
# GitHub release notes. Fails if the section is missing or empty.
#
#   .github/scripts/release-notes.sh 0.1.0 [CHANGELOG.md]
set -euo pipefail
version="$1"
file="${2:-CHANGELOG.md}"
notes=$(awk -v v="$version" '
  $0 ~ "^## \\[" v "\\]" { on = 1; next }
  on && /^## \[/ { exit }
  on && /^\[[^]]+\]: / { exit }
  on { print }
' "$file" | sed -e '/./,$!d' | sed -e ':a' -e '/^\n*$/{$d;N;ba' -e '}')
if [ -z "$notes" ]; then
  echo "no CHANGELOG section for $version in $file" >&2
  exit 1
fi
printf '%s\n' "$notes"
