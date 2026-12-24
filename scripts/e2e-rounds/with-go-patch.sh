#!/usr/bin/env bash
# Runs a command while a patched Go version is deployed, to try an idea without touching its repo.
#
#   with-go-patch.sh <patch file> <command> [arguments]
#   e.g. VERSIONS=go BLOCKS=1 with-go-patch.sh patches/go-async-logs.patch ./compare.sh asynclogs
#
# Env: GO_REPO, see changed-go.sh. Patches the gateway and the app, not the client. Puts the deployed images back at the end.
set -euo pipefail
patch_file=$(realpath "${1:?patch file}"); shift
source "$(dirname "$0")/cluster.sh"
source "$here/changed-go.sh"
apply_patch() { patch -p1 --no-backup-if-mismatch < "$patch_file"; }

trap 'trap - EXIT; set +e; undo_changed_go' EXIT
deploy_changed_go "$(basename "$patch_file" .patch)" apply_patch
"$@"
