# wsgw-jakarta

## Vocabulary: session vs connection

Definitions are in `docs/backpressure.md` §2. Keep them apart in code, test names, comments and
logs alike:

- **Session**: Tomcat's `jakarta.websocket.Session`, the native WebSocket between client and
  gateway. Verbs: *open / close*.
- **Connection**: the gateway's logical client-to-app connection (`WsConnection`, named by a
  `connectionId`). Verbs: *connect / disconnect*, and *register / deregister* for the registry.
  Bare "connection" always means this one.
- Transport connections are always qualified: *HTTP connection*, *h2 connection*, *TCP connection*.

A client closing its session is a session event; the gateway telling the app is a disconnect.
Name tests after both halves, e.g. `clientSessionCloseDisconnectsAtApp`.

## Vocabulary: timeout vs deadline

- **Timeout**: a relative duration, "wait at most this long". Every gateway-side knob and metric
  uses it (`connectWaitTimeout`, `relayResponseTimeout`, `wsgw.*.timeouts`).
- **Deadline**: an absolute instant. Only the app-side one derived from the relay timeout header
  (`docs/backpressure.md` §2.5.2: arrival time plus the header's value) is called that.

## Grouping members

Group a class's members with boxed `// --- label ---` dividers (a fixed 80-character dash rule
above and below the label line), and nothing else (no `// region`, no unboxed or `====`
banners). Congestion-related groups are labelled `flow=…, site=…` per `docs/backpressure.md`
§2.1. Form, placement and label rules are in `CONTRIBUTING.md`; follow them in new code and
when touching a class that has groups.

## Local CI

Every commit kicks off a background build-and-test run of that commit. It is wired through
`core.hooksPath`, which `scripts/ci/install.sh` points at `scripts/ci/hooks` — so `.git/hooks/`
is empty. Do not read that as "no CI installed"; check `git config core.hooksPath`.

- **What runs**: whatever `scripts/ci/run.sh` invokes — `mvn -B verify`, unit tests and ITs alike,
  in one of two scopes. Read the script rather than assuming.
  - **e2e**: a hook-triggered run builds only `E2E_MODULES` (with `-am`) when nothing under
    `FULL_SUITE_PATHS` (gateway, contract, common, root POM; both in `scripts/ci/config`) changed
    since the nearest first-parent ancestor that passed. Such a green run still means "the local
    suite is green": e2e passed, and the gateway is unchanged since a green full run.
  - **full**: every other run, including any explicit `scripts/ci/run.sh <commit>`. Running
    `scripts/ci/run.sh HEAD` at the start of a day (it runs in the foreground) gives the day's
    e2e commits a passing base.

  Scope picks modules, not tiers: every run, explicit ones included, skips tests tagged with
  `EXCLUDED_GROUPS` in `scripts/ci/config` (currently `slow`, e.g. `MessageStressIT`). So a green
  run says nothing about the slow tier; that is left to a full-cycle pipeline. Override with
  `WSGW_CI_EXCLUDED_GROUPS= scripts/ci/run.sh HEAD` to run everything locally.
- **When**: on `post-commit`, `post-merge` and `post-rewrite`, gated on `WATCH_PATHS` in
  `scripts/ci/config` (currently `wsgw e2e wsgw-contract wsgw-common`, less
  `e2e/grafana-dashboards`). A commit touching only docs or dashboards triggers nothing, so
  silence there does not mean "still running". `post-commit`
  deliberately stays quiet during an interactive rebase; `post-rewrite` covers the rebase as a
  whole.
- **What it tests**: the committed SHA, checked out into a disposable worktree. Uncommitted
  working-tree changes are not covered — running tests on those is still your job, before the commit.
- **Results**: `scripts/ci/status.sh` for recent runs (last column: scope),
  `scripts/ci/status.sh log` for the latest full log. Runs are serialized by a lock, so a commit made while one is in flight queues behind it.
  Output lives under `/tmp/wsgw-ci` (override with `WSGW_CI_HOME`) and is ephemeral across reboots.

After the user commits, check `status.sh` rather than offering to re-run the suite yourself.
