# End to end tests

## Sample test run

Deploy the driver with `task e2e:k8s:driver`, then start a run:

```
curl -i -u user1:crixcrax1 -X POST 'http://10.107.201.25:8080/run?user-count=128&timeout=30s'
```

* `10.107.201.25` is the `wsgw-e2e-driver` LoadBalancer IP (needs `minikube tunnel`;
  check it with `kubectl -n wsgw-jakarta get svc wsgw-e2e-driver`, or use `kubectl port-forward` instead).
* The users (`user1`/`crixcrax1` … `user1024`/`crixcrax1024`) live in the `wsgw-e2e-app-users` secret,
  created by `task e2e:k8s:userdb` and shared by the app and the driver; `user-count` can't exceed their number.
  To regenerate it, `kubectl -n wsgw-jakarta delete secret wsgw-e2e-app-users` and redeploy.
* `timeout` takes Go-style (`30s`, `5m`, `1h30m`) or ISO-8601 (`PT30S`) durations; the default is 5 seconds.
* `curl http://10.107.201.25:8080/run` (GET) prints all supported parameters with examples.

## App instances

`task e2e:k8s:app` deploys 3 instances of the e2e app, with Envoy in front of them. Set another number of instances
with `APP_INSTANCES`:

```
task e2e:k8s:app APP_INSTANCES=1
```

* The instances share their connection tracking (`CONNECTION_TRACKING`, `valkey` by default, or `dynamodb`).
  `in-memory` works with one instance only, so the task refuses it with more.
* The gateway and the driver send to `wsgw-e2e-app`, which is Envoy (`deploy/k8s/app/app-proxy.yaml`). Envoy
  balances per request, round-robin, over the instances behind the headless service `wsgw-e2e-app-pods`. A plain
  Kubernetes service would balance per TCP connection, and both callers keep theirs open.
* Envoy is set up to stay out of the way (`deploy/k8s/app/envoy.yaml`): no timeout of its own, no retries, and
  circuit breakers far above any load test. It logs only the responses it made itself, such as a 503 for an instance
  it couldn't reach; their `response_flags` say why. `task e2e:k8s:app-proxy` redeploys it after a change to its
  config.
* Requests per instance, from Envoy's admin interface:
  ```
  kubectl -n wsgw-jakarta port-forward deployment/wsgw-e2e-app-proxy 9901 &
  curl -s localhost:9901/clusters | grep rq_total
  ```
* `kubectl -n wsgw-jakarta scale deployment/wsgw-e2e-app --replicas=N` changes the number without a rebuild,
  until the next `task e2e:k8s:app`. Envoy finds the new instances within a second or two.
