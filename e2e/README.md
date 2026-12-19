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
