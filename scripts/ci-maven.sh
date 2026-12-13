#!/usr/bin/env bash
# Only fall back for wrapper bootstrap. Never retry a failed build or test with a different tool.
set -euo pipefail
cd "$(dirname "$0")/../server"
if ./mvnw --version || { sleep 5; ./mvnw --version; }; then
  exec ./mvnw "$@"
fi
version="$(mvn --version)"
if ! grep -q 'Apache Maven 3\.9\.' <<<"$version"; then
  echo 'Maven wrapper unavailable and runner has no Maven 3.9.x' >&2
  exit 1
fi
printf 'Using runner toolchain after wrapper bootstrap failure\n%s\n' "$version"
exec mvn "$@"
