#!/usr/bin/env bash
# Runs Maven through the daemon (mvnd) when one can be found, plain mvn otherwise.
# Lookup order: $MVN (explicit override), mvnd on PATH, SDKMAN's mvnd, mvn on PATH.
set -euo pipefail

if [[ -n "${MVN:-}" ]]; then
  mvn_cmd="$MVN"
elif command -v mvnd >/dev/null 2>&1; then
  mvn_cmd="mvnd"
elif [[ -x "${SDKMAN_DIR:-$HOME/.sdkman}/candidates/mvnd/current/bin/mvnd" ]]; then
  mvn_cmd="${SDKMAN_DIR:-$HOME/.sdkman}/candidates/mvnd/current/bin/mvnd"
else
  mvn_cmd="mvn"
fi

exec "$mvn_cmd" "$@"
