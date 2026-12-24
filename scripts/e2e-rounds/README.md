# e2e rounds: comparing this gateway with the Go one

Load tests on minikube that compare this repo's version (`java`) with [pdkovacs/wsgw](https://github.com/pdkovacs/wsgw)
(`go`). The results are in [e2e-p99-vs-go-measurements.md](../../docs/drafts/e2e-p99-vs-go-measurements.md).

## What you need

- minikube with the Docker driver and runtime, `kubectl`, `task`, Python 3, and for the Go scripts Go and
  the `wsgw` repo next to this one (or `GO_REPO`).
- Prometheus as the service `prometheus-service` in the namespace `monitoring` (or `PROMETHEUS_URL`), for checking the
  deliveries.
- **A quiet machine**: everything runs on it, and at 256 users its CPU is the limit.

## Comparing the versions

1. Deploy both. Go's traces have to be off (they are by default), because this version has none, and they make Go about a
   quarter slower:

   ```
   # in this repo
   task e2e:k8s:gateway && task e2e:k8s:app APP_INSTANCES=1 && task e2e:k8s:driver
   # in the Go repo
   task image-all && task k8s-all NAMESPACE=wsgw-e2e E2EAPP_SCALE=1 E2ECLIENT_SCALE=1 TRACES=off
   ```

2. `./compare.sh <label>`: the versions take turns, in two blocks of 128 and 256 users, about 50 minutes in all. It puts the
   scales back at the end, and prints the averages.

A difference counts if it shows up in every block, and is larger than the one between blocks.

## The scripts

| Script | What it does |
|---|---|
| `compare.sh` | Blocks of rounds, the versions in turns |
| `round.sh` | One round: several runs of the version that is running, recorded into a directory of its own |
| `summary.py` | The recorded rounds as a table, or with `--averages` one line per round |
| `cpu-by-container.sh` | Where the machine's CPU time goes in a run, monitoring included |
| `profile-go.sh` | CPU, blocking and mutex profiles, and execution traces, of the Go gateway and app |
| `with-go-patch.sh` | Runs any of these with a patched Go version, without touching its repo |
| `patches/go-async-logs.patch` | The Go version writes its logs from a background goroutine. For Go commit `26b10c0`; later versions do so themselves |

Each script's settings are in the comment at its top. `cluster.sh`, `changed-go.sh`, `pod-sampler.sh` and
`push-filter.awk` are parts of the others.

## How the numbers come about

- **Pushes per second**: the pushes in the app's log, divided by the time from the first to the last. The app has to log at
  debug level.
- **Pause between runs** (`GAP`): longer than the 60 s after which Go closes idle connections.
- **Warm runs**: the averages leave out Go's first run, and Java's first four at the first user count.
- **CPU time**: `µs/push` is what the app's and the gateway's pods use, from the start of the run until 5 s after the last
  push. `node µs/push` is what the whole machine uses between the first and the last push. It is only a rough guide at 128
  users, because the pushes take less than the second between two samples.
