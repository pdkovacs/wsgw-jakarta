#!/usr/bin/env bash
# One bare-metal e2e run: gateway + e2e app + e2e driver as local JVMs, one test run, a verdict.
#
# The driver has no result endpoint, so the verdict is read from its log: the run ends with one of
#   "Test run finished for <id>: Result[failed=F, deliveryPending=P]"   (pass iff F=0 and P=0)
#   "Timeout while ..." / "Exception occurred while ..."               (fail)
# Exit code: 0 pass, 1 fail, 2 setup error (build, start-up, could not start the run).
#
# Usage: e2e/run-local.sh            (settings are environment variables, see below)
#
#   USER_COUNT=10 MESSAGE_COUNT=<defaults to USER_COUNT> CHUNK_SIZE=1
#   RUN_TIMEOUT_SECONDS=30        the run's own delivery timeout (the "timeout" parameter)
#   WAIT_GRACE_SECONDS=30         extra wait for the connect phase etc., on top of the run timeout
#   CONNECTION_TRACKING=in-memory | valkey (starts a local valkey-server) | dynamodb (not supported here)
#   HTTP2=false                   app -> gateway over h2c (E2EAPP_HTTP2)
#   GW_PORT=18080 APP_PORT=18081 DRV_PORT=18082 VALKEY_PORT=16379
#   SKIP_BUILD=1                  reuse the existing target/ directories
#   KEEP_LOGS=1                   keep the log directory even on success
#
# Metrics are off (OTEL_SDK_DISABLED=true) unless OTEL_EXPORTER_OTLP_ENDPOINT is set; with it set,
# each component gets its own OTEL_SERVICE_NAME (e2e-gateway, e2e-app, e2e-driver).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

USER_COUNT="${USER_COUNT:-10}"
MESSAGE_COUNT="${MESSAGE_COUNT:-$USER_COUNT}"
CHUNK_SIZE="${CHUNK_SIZE:-1}"
RUN_TIMEOUT_SECONDS="${RUN_TIMEOUT_SECONDS:-30}"
WAIT_GRACE_SECONDS="${WAIT_GRACE_SECONDS:-30}"
CONNECTION_TRACKING="${CONNECTION_TRACKING:-in-memory}"
HTTP2="${HTTP2:-false}"
GW_PORT="${GW_PORT:-18080}"
APP_PORT="${APP_PORT:-18081}"
DRV_PORT="${DRV_PORT:-18082}"
VALKEY_PORT="${VALKEY_PORT:-16379}"

if [ -z "${OTEL_EXPORTER_OTLP_ENDPOINT:-}" ]; then
  export OTEL_SDK_DISABLED="${OTEL_SDK_DISABLED:-true}"
fi

case "$CONNECTION_TRACKING" in
  in-memory|valkey) ;;
  *) echo "CONNECTION_TRACKING=$CONNECTION_TRACKING is not supported by this script (in-memory|valkey)" >&2; exit 2 ;;
esac

WORK="$(mktemp -d "${TMPDIR:-/tmp}/wsgw-e2e-run.XXXXXX")"
PIDS=()
RESULT=2

# shellcheck disable=SC2317
cleanup() {
  local pid
  for pid in "${PIDS[@]:-}"; do
    [ -n "$pid" ] && kill "$pid" 2>/dev/null || true
  done
  for pid in "${PIDS[@]:-}"; do
    [ -n "$pid" ] && wait "$pid" 2>/dev/null || true
  done
  if [ "$RESULT" -eq 0 ] && [ -z "${KEEP_LOGS:-}" ]; then
    rm -rf "$WORK"
  else
    echo "Logs: $WORK" >&2
  fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# start <name> <env-assignments...> -- <command...>: runs in the background, logging to $WORK/<name>.log
start() {
  local name="$1"; shift
  local envs=()
  while [ "$1" != "--" ]; do envs+=("$1"); shift; done
  shift
  env "${envs[@]}" "$@" > "$WORK/$name.log" 2>&1 &
  PIDS+=("$!")
}

wait_http() { # <name> <url> <seconds>
  local name="$1" url="$2" seconds="$3" i
  for ((i = 0; i < seconds * 5; i++)); do
    if curl -s -o /dev/null "$url"; then return 0; fi
    sleep 0.2
  done
  echo "$name did not come up at $url; see $WORK/$name.log" >&2
  tail -20 "$WORK/$name.log" >&2 || true
  return 1
}

# --- build ---

if [ -z "${SKIP_BUILD:-}" ]; then
  echo "Building..."
  mvn -B -q -f "$ROOT/pom.xml" -pl :wsgw,:wsgw-e2e-app,:wsgw-e2e-driver -am package -DskipTests
fi
# The gateway module has no target/lib, so ask Maven for its runtime classpath
if [ -z "${SKIP_BUILD:-}" ] || [ ! -s "$ROOT/wsgw/target/runtime.classpath" ]; then
  mvn -B -q -f "$ROOT/pom.xml" -pl :wsgw dependency:build-classpath \
    -Dmdep.outputFile="$ROOT/wsgw/target/runtime.classpath" -Dmdep.includeScope=runtime
fi
# The sibling modules' fresh classes go first: Maven resolves them to whatever jar sits in ~/.m2, which may be stale
GW_CP="$ROOT/wsgw/target/classes:$ROOT/wsgw-common/target/classes:$ROOT/wsgw-contract/target/classes:$(cat "$ROOT/wsgw/target/runtime.classpath")"
APP_CP="$ROOT/e2e/app/target/classes:$ROOT/e2e/app/target/lib/*"
DRV_CP="$ROOT/e2e/driver/target/classes:$ROOT/e2e/driver/target/lib/*"

# --- credentials: user-1..user-N; the driver takes its users (and the sender, the first) from this list ---

CREDENTIALS="$(jq -cn --argjson n "$USER_COUNT" '[range(1; $n + 1) | {username: "user-\(.)", password: "pw-\(.)"}]')"
SENDER_USER="user-1"
SENDER_PASSWORD="pw-1"

otel_name() { # <service-name>
  if [ -n "${OTEL_EXPORTER_OTLP_ENDPOINT:-}" ]; then echo "OTEL_SERVICE_NAME=$1"; else echo "OTEL_SERVICE_NAME_UNUSED=$1"; fi
}

# --- start the stack ---

TRACKING_ENVS=("E2EAPP_CONNECTION_TRACKING=$CONNECTION_TRACKING")
if [ "$CONNECTION_TRACKING" = valkey ]; then
  command -v valkey-server >/dev/null || { echo "valkey-server not found" >&2; exit 2; }
  start valkey -- valkey-server --port "$VALKEY_PORT" --save "" --appendonly no
  for ((i = 0; i < 50; i++)); do
    (exec 3<>"/dev/tcp/127.0.0.1/$VALKEY_PORT") 2>/dev/null && break
    sleep 0.2
  done
  TRACKING_ENVS+=("E2EAPP_CONNECTION_TRACKING_URL=redis://127.0.0.1:$VALKEY_PORT")
fi

echo "Starting the e2e app on :$APP_PORT, the gateway on :$GW_PORT, the driver on :$DRV_PORT"

start e2e-app \
  "E2EAPP_SERVER_PORT=$APP_PORT" "E2EAPP_HTTP2=$HTTP2" \
  "E2EAPP_WSGW_HOST=localhost" "E2EAPP_WSGW_PORT=$GW_PORT" \
  "E2EAPP_PASSWORD_CREDENTIALS=$CREDENTIALS" "${TRACKING_ENVS[@]}" \
  "E2EAPP_BASE_DIR=$WORK/tomcat-app" "$(otel_name e2e-app)" \
  -- java -cp "$APP_CP" io.github.pdkovacs.wsgw.e2e.app.Main

start e2e-gateway \
  "WSGW_SERVER_PORT=$GW_PORT" "WSGW_APP_BASE_URL=http://localhost:$APP_PORT" \
  "WSGW_BASE_DIR=$WORK/tomcat-gw" "$(otel_name e2e-gateway)" \
  -- java -cp "$GW_CP" io.github.pdkovacs.wsgw.Main

start e2e-driver \
  "E2EDRV_SERVER_PORT=$DRV_PORT" \
  "E2EDRV_WSGW_HOST=localhost" "E2EDRV_WSGW_PORT=$GW_PORT" \
  "E2EDRV_PASSWORD_CREDENTIALS=$CREDENTIALS" "E2EDRV_APP_SERVICE_URL=http://localhost:$APP_PORT" \
  "E2EDRV_BASE_DIR=$WORK/tomcat-drv" "$(otel_name e2e-driver)" \
  -- java -cp "$DRV_CP" io.github.pdkovacs.wsgw.e2e.driver.Main

wait_http e2e-app "http://localhost:$APP_PORT/version" 30 || exit 2
wait_http e2e-gateway "http://localhost:$GW_PORT/version" 30 || exit 2
wait_http e2e-driver "http://localhost:$DRV_PORT/version" 30 || exit 2

# --- the run ---

echo "Starting a run: $USER_COUNT users, $MESSAGE_COUNT messages, chunk size $CHUNK_SIZE, timeout ${RUN_TIMEOUT_SECONDS}s, tracking $CONNECTION_TRACKING, http2=$HTTP2"
RUN_ID="$(curl -s -f -u "$SENDER_USER:$SENDER_PASSWORD" -X POST "http://localhost:$DRV_PORT/run" \
  --data-urlencode "user-count=$USER_COUNT" \
  --data-urlencode "message-count=$MESSAGE_COUNT" \
  --data-urlencode "message-send-chunk-size=$CHUNK_SIZE" \
  --data-urlencode "timeout=PT${RUN_TIMEOUT_SECONDS}S")" || { echo "The driver refused to start the run" >&2; exit 2; }
echo "Run id: $RUN_ID"

# --- the verdict ---

DEADLINE=$((SECONDS + RUN_TIMEOUT_SECONDS + WAIT_GRACE_SECONDS))
VERDICT_LINE=""
while [ "$SECONDS" -lt "$DEADLINE" ]; do
  VERDICT_LINE="$(grep -F "$RUN_ID" "$WORK/e2e-driver.log" \
    | grep -E 'Test run finished for|Timeout while|Exception occurred while' | head -1 || true)"
  [ -n "$VERDICT_LINE" ] && break
  for pid in "${PIDS[@]}"; do
    kill -0 "$pid" 2>/dev/null || { echo "A component died during the run; see $WORK" >&2; RESULT=2; exit 2; }
  done
  sleep 0.5
done

if [ -z "$VERDICT_LINE" ]; then
  echo "FAIL: no verdict from the driver within $((RUN_TIMEOUT_SECONDS + WAIT_GRACE_SECONDS))s" >&2
  RESULT=1; exit 1
fi

MESSAGE="$(printf '%s' "$VERDICT_LINE" | jq -r '.message // empty' 2>/dev/null || true)"
echo "${MESSAGE:-$VERDICT_LINE}"

if printf '%s' "$VERDICT_LINE" | grep -q 'Test run finished for' \
   && printf '%s' "$VERDICT_LINE" | grep -q 'failed=0, deliveryPending=0'; then
  echo "PASS"
  RESULT=0
else
  echo "FAIL"
  RESULT=1
fi
exit "$RESULT"
