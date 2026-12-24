# Sourced by the other scripts: switching the two versions on and off on minikube.
# "Version" is go (pdkovacs/wsgw, deployed to wsgw-e2e) or java (this repo, deployed to wsgw-jakarta).

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
rounds_dir=${ROUNDS_DIR:-$HOME/claude-conversations/wsgw-jakarta/rounds}

namespace_of() { case $1 in go) echo wsgw-e2e ;; java) echo wsgw-jakarta ;; *) echo "go or java, not $1" >&2; return 2 ;; esac; }
client_of() { case $1 in go) echo wsgw-e2e-client ;; java) echo wsgw-e2e-driver ;; esac; }
# kube <version> <kubectl arguments>
kube() { local ns; ns=$(namespace_of "$1") || return; shift; kubectl --context minikube -n "$ns" "$@"; }
deployments_of() { echo "deployment/wsgw deployment/wsgw-e2e-app deployment/wsgw-e2e-app-proxy deployment/$(client_of "$1")"; }

# wait_for_pods <version> <count>: until exactly that many pods are left, besides the tracking backend's
wait_for_pods() {
  local i
  for i in $(seq 120); do
    [ "$(kube "$1" get pods -o name | grep -c wsgw || true)" = "$2" ] && return
    sleep 1
  done
  echo "$1: expected $2 pods, but there are others, too:" >&2
  kube "$1" get pods >&2
  return 1
}

switch_off() {
  kube "$1" scale $(deployments_of "$1") --replicas=0 > /dev/null
  wait_for_pods "$1" 0
}

# switch_on <version> [app instances]: starts from no pods, so that every block begins with fresh ones
switch_on() {
  local d
  kube "$1" scale $(deployments_of "$1") --replicas=1 > /dev/null
  kube "$1" scale deployment/wsgw-e2e-app --replicas="${2:-1}" > /dev/null
  for d in $(deployments_of "$1"); do kube "$1" rollout status "$d" --timeout=120s | tail -1; done
  wait_for_pods "$1" $((3 + ${2:-1}))
}

# save_scales, restore_scales: of both versions, for putting the cluster back as it was
save_scales() {
  local v
  saved_scales=$(for v in go java; do
    kube "$v" get $(deployments_of "$v") -o jsonpath='{range .items[*]}'"$v"' {.metadata.name} {.spec.replicas}{"\n"}{end}'
  done)
}
restore_scales() {
  local v name replicas
  switch_off go; switch_off java
  while read -r v name replicas; do
    kube "$v" scale "deployment/$name" --replicas="$replicas" > /dev/null < /dev/null
  done <<< "$saved_scales"
  echo "scales are back as they were:"; echo "$saved_scales"
}

# start_test_run <version> <users>
start_test_run() {
  curl -s -m 600 -w ' %{http_code}' -u user1:crixcrax1 -X POST \
    "http://$(kube "$1" get service "$(client_of "$1")" -o jsonpath='{.spec.clusterIP}'):8080/run?user-count=$2&timeout=5m" | tr -d '\n'
  echo
}
