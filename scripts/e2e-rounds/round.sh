#!/usr/bin/env bash
# One round of e2e load-test runs, of this gateway or the Go one (pdkovacs/wsgw), on minikube. Records the pushes, and
# each pod's sockets, CPU time and memory, while they go. Works with any number of app instances.
#
#   round.sh <go|java> <label> <user-count> [runs]
#   e.g. round.sh go http2-256 256
#
# Env: GAP   seconds between runs (120)
#      DRY=1 record, but don't start any run
#      ROUNDS_DIR where the recordings go (~/claude-conversations/wsgw-jakarta/rounds)
# Writes to $ROUNDS_DIR/<time>-<version>-<label>/ and prints a summary at the end.
#
# Scale the other version to 0 first: both run on the same machine.
set -euo pipefail

version=${1:?go or java}
label=${2:?label}
users=${3:?user count}
runs=${4:-7}
gap=${GAP:-120}

case $version in
  go)   namespace=wsgw-e2e;     client=wsgw-e2e-client; other=wsgw-jakarta ;;
  java) namespace=wsgw-jakarta; client=wsgw-e2e-driver; other=wsgw-e2e ;;
  *)    echo "first argument: go or java" >&2; exit 2 ;;
esac

here=$(cd "$(dirname "$0")" && pwd)
out=${ROUNDS_DIR:-$HOME/claude-conversations/wsgw-jakarta/rounds}/$(date +%m%d-%H%M)-$version-$label
kube="kubectl --context minikube -n $namespace"
app_pod="-l app=wsgw-e2e-app --field-selector=status.phase=Running"

find_app_pods() {
  mapfile -t app_pods < <($kube get pods $app_pod -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}')
  [ "${#app_pods[@]}" -gt 0 ] && return
  echo "no running app pod in $namespace" >&2
  exit 1
}

check_other_version_is_off() {
  local running
  running=$(kubectl --context minikube -n "$other" get pods --field-selector=status.phase=Running -o name | grep wsgw || true)
  [ -z "$running" ] && return
  echo "the other version is running, too, in $other:" >&2
  echo "$running" >&2
  exit 1
}

save_settings() {
  echo "version=$version label=$label users=$users runs=$runs gap=$gap apps=${#app_pods[@]}"
  $kube get pods -o wide
  $kube get configmaps -o yaml | grep -E "^    (OTEL_TRACES|CONNECTION_TRACKING)" || true
  $kube get deployments -o yaml | grep -v apiVersion \
    | grep -E "^  *(replicas:|image:|memory:)|MAX_CONCURRENT|JAVA_TOOL|-Xmx|always_o" || true
}

# start_sampler <pod or deployment/name> <file>
start_sampler() {
  $kube exec -i "$1" -- sh -s \
    < "$here/pod-sampler.sh" > "$out/$2" 2>> "$out/stderr.txt" &
  background+=($!)
}

# Leaving the pod doesn't stop the sampler: it has to be killed there
stop_sampler() {
  local pid
  pid=$(awk '$1 == "pid" { print $2; exit }' "$out/$2")
  [ -z "$pid" ] || $kube exec "$1" -- sh -c "kill $pid" 2>/dev/null || true
}

container_of() {
  local id
  id=$($kube get pod "$1" -o jsonpath='{.status.containerStatuses[0].containerID}')
  echo "${id#docker://}"
}

# start_push_log <container> <file>
# Filtered on the node, while the run is going: the app's log can exceed Docker's 100 MB within one run
start_push_log() {
  minikube ssh -- "docker logs -f --tail ${TAIL:-0} $1 2>&1 | awk -W interactive '$(cat "$here/push-filter.awk")'" \
    > "$out/$2" 2>> "$out/stderr.txt" < /dev/null &
  background+=($!)
}

stop_push_log() {
  minikube ssh -- "pkill -f '[d]ocker logs -f --tail [a-z0-9]* $1'" 2>/dev/null < /dev/null || true
}

start_run() {
  [ -z "${DRY:-}" ] || { echo "dry 000"; return; }
  curl -s -m 600 -w ' %{http_code}' -u user1:crixcrax1 \
    -X POST "$url?user-count=$users&timeout=5m" | tr -d '\n' || echo "curl failed"
}

background=()
containers=()
stop_all() {
  trap - EXIT
  local i
  for i in "${!containers[@]}"; do
    stop_sampler "${app_pods[$i]}" "sockets-app-$i.txt"
    stop_push_log "${containers[$i]}"
  done
  stop_sampler deployment/wsgw sockets-gateway.txt
  stop_sampler "deployment/$client" sockets-client.txt
  kill "${background[@]}" 2>/dev/null || true
  wait 2>/dev/null || true
}

find_app_pods
check_other_version_is_off
mkdir -p "$out"
save_settings > "$out/meta.txt"
url=http://$($kube get service "$client" -o jsonpath='{.spec.clusterIP}'):8080/run

trap stop_all EXIT
for i in "${!app_pods[@]}"; do
  containers+=("$(container_of "${app_pods[$i]}")")
  start_sampler "${app_pods[$i]}" "sockets-app-$i.txt"
  start_push_log "${containers[$i]}" "pushes-$i.txt"
done
start_sampler deployment/wsgw sockets-gateway.txt
start_sampler "deployment/$client" sockets-client.txt
sleep 4

for i in $(seq "$runs"); do
  start=$(date +%s.%N)
  answer=$(start_run)
  echo "$start $(date +%s.%N) $answer" >> "$out/runs.txt"
  echo "$(date +%T) run $i/$runs: $answer"
  echo "         waiting $gap s, still recording sockets..."
  sleep "$gap"
done

$kube get pods -o wide > "$out/pods-after.txt"
stop_all
python3 "$here/summary.py" "$out" | tee "$out/summary.txt"
echo "recorded in $out"
