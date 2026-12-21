# Backpressure & Congestion Handling

This document is the single reference for the backpressure contract wsgw exposes:
how it detects congestion at each of its sites, what it does about it, and what it
tells its callers. It is written for two readers — the client author who must
handle the signals, and the operator who tunes the knobs and watches the metrics.

It is organized in two layers by depth of internal detail:

- **§1–§4 — the contract.** The external interface: signals, endpoints, knobs,
  metrics. Stable, and free of implementation references.
- **§5 — implementation & current status.** The implementor's working map: how
  much of the contract is live today, the internal mechanics behind it, and a
  per-element traceability table (§5.6) from contract to code. While the product
  is early-stage, this is the most active part of the document.

> **Naming rule — read before editing §1–§4.**
>
> A metric gets a name here once its meter exists; until then it is described in
> prose, since the exact name and its tag dimensions are settled by the
> implementation. The same holds for a knob: it gets a name here once a
> configuration field exists under that exact name; until then it is described
> in prose, since its exact name and shape are likewise settled by the
> implementation, not by this document.
>
> **When a meter or configuration field lands, sweep every §1–§4 reference to
> it** — contract tables, matrix cells, Mermaid nodes — from its prose
> description to its real name. The transition is easy to half-do: the meter
> lands, §5.6 gets its traceability row, and the prose that named it in §1–§4
> before the code existed gets forgotten.

**How names are written here.** Configuration knobs appear in their camelCase
configuration form (`connectWaitTimeout`); metrics appear under their
Micrometer name, which is dot-separated (`wsgw.registration.waits`). The two are
told apart by shape alone — no other marker is needed. Metric *tags* are written
`tag=value` (`site=gw_to_client`).

The Micrometer name is the metric's identity; each monitoring backend renders it
into its own dialect. Under Prometheus that rendering is more than a separator
swap: tags become labels, and the exporter appends a type- and unit-dependent
suffix.

| Meter | Micrometer name | Prometheus exposition |
|---|---|---|
| `Counter` | `wsgw.registration.waits` | `wsgw_registration_waits_total` |
| `Timer` | `wsgw.send_lock.wait` | `wsgw_send_lock_wait_seconds_count`, `…_seconds_sum`, `…_max_seconds` |
| `Counter` | `wsgw.connect.timeouts` | `wsgw_connect_timeouts_total` |
| `Gauge` | `wsgw.connect.inflight` | `wsgw_connect_inflight` |
| `Timer` (with buckets) | `wsgw.push.duration` | `wsgw_push_duration_seconds_count`, `…_seconds_sum`, `…_max_seconds`, plus `…_seconds_bucket` |

Tags ride along as labels, so the send-lock timer above is queried as
`wsgw_send_lock_wait_seconds_count{flow="push",site="gw_to_client"}`.

The last row is the one Timer with histogram buckets of its own, so it is the only
one whose quantiles can be queried. No meter is exported with a ready-made
`quantile` series, `wsgw.connect.latency` included, although its `0.9` quantile is
meant to size the admission `Retry-After` (§2.4.1).

So a name from this document is not always paste-able into a Prometheus query —
derive it, or read it off the exporter. Note also that a *statistic* is not a
series: a `Timer` such as `wsgw.send_lock.wait` exposes its count, sum and
maximum, so its mean wait is `_sum` divided by `_count` and has no series of its
own. This document names the meter and leaves the statistic to the query.

---

## 1. The signal contract (the vocabulary)

Three signals make up the entire backpressure vocabulary. Each means the same
thing wherever it is emitted, so a caller can treat the set as stable and key its
retry behaviour off the status code (and `Retry-After`).

| Signal | Meaning | Where the bottleneck is | `Retry-After` |
|---|---|---|---|
| **429 Too Many Requests** | This operation could not complete within its own wait budget. Reactive, per-request. | The gateway, right now, for this call. | Optional |
| **503 Service Unavailable** | The gateway is shedding load preemptively because a congestion metric crossed a configured threshold. Proactive. | The gateway, sustained. | Required |
| **504 Gateway Timeout** | The downstream app was too slow — it did not acknowledge a connect, or did not accept a relayed message, within its budget. | The backend app, not the caller. | Optional |

The axis that separates them: **429 and 503 say the client side is producing
faster than the gateway can drain** — 429 for a single call that ran out of
budget, 503 for "we've seen too much of that lately, back off." **504 says the
backend is slow** — a different party is at fault, so a caller's response should
differ.

One qualification on 503, because the axis above can mislead about it. 429 and
504 are *attributions*: each names the party whose behaviour caused this
particular call to fail. 503 is not an attribution. It is a protective measure
taken to keep the gateway stable, and the caller that receives it is generally
**not** the caller that caused the condition — it is simply the caller that
arrived while the condition held. A caller should read 503 as "the gateway is
conserving itself, come back later," and never as a judgement on its own rate.
This is also why `Retry-After` is required for 503 and optional elsewhere: the
caller has no way to infer from its own behaviour when someone else's condition
will clear, so the gateway must tell it.

Each signal carries a human-readable reason phrase for logs; programmatic callers key
off the status code and `Retry-After`.

New congestion sites (§2) map onto this same set rather than introducing codes of
their own — which is what lets a caller treat the vocabulary as fixed.

The three codes above are the *backpressure* vocabulary. A site may also answer
with an ordinary HTTP code that has nothing to do with congestion — **502** when
the app is unreachable, **410** when the addressed connection no longer exists
(§2.2). These are not backpressure signals, they are not covered by the stability
promise above, and they are documented at the site that emits them rather than
here.

---

## 2. Congestion catalog

### 2.1 Hops, flows and sites — the frame

The gateway has two peers, the client and the app, and it never talks to them
over the same transport. The app and the client never exchange anything
directly, so **the gateway is an endpoint of every segment in the system**:

```text
PUSH      app ────POST /message────► gw ────WS text frame────► client
CONNECT   client ──GET /connect────► gw ──GET /ws/connect────► app
RELAY     client ──WS frame────────► gw ──POST /ws/message───► app
```

Three words keep the rest of this section unambiguous:

- A **hop** is one segment between two adjacent parties over one transport —
  one arrow above. It has two endpoints, one of which is always the gateway.
  Congestion always happens on a hop, never on a flow.
- A **flow** is what a caller experiences end to end — one whole line above:
  one gateway-inbound hop plus one gateway-outbound hop. Three nodes, two
  segments. No hop spans app to client; that distance is a flow.
- A **site** is anywhere a call can be held up: made to wait, or refused
  outright. Every hop is a site; exactly one site is not a hop, which is the
  only reason `site` and `hop` are two words rather than one.

`hop` is a claim about topology, so only things with two endpoints and a wire
qualify. `site` is the label a meter is filed under, so it has to stretch to
cover the one place a call is held up that is not on any wire at all.

Two further words, because the metric names lean on the difference. A
**connection** is the gateway's logical client-to-app connection: what a
`connectionId` names, what the app addresses, and what the gateway holds in its
registry. A **session** is Tomcat's object for the native WebSocket between
client and gateway. Their lifetimes do not coincide — a connection exists, and
is already known to the app, before the framework hands its session over, and
that gap is the whole subject of §2.2. Where a meter says `connections` it means
the logical ones, and a connection with no session yet still counts as one.

The six arrows above collapse to **four hops**, because `client_to_gw` and
`gw_to_app` are each shared by two flows.

| Flow | Inbound hop | Outbound hop |
|---|---|---|
| **PUSH** app → client | `app_to_gw` — `POST /message/{connectionId}` | `gw_to_client` — WebSocket text frame |
| **CONNECT** client → app | `client_to_gw` — `GET /connect` | `gw_to_app` — `GET /ws/connect/{connectionId}` |
| **RELAY** client → app | `client_to_gw` — inbound WebSocket frame | `gw_to_app` — `POST /ws/message/{connectionId}` |

And **five sites** — those four hops, plus the one that is not a hop.

| `site` | A hop? | What holds a call up there |
|---|---|---|
| `app_to_gw` | yes — PUSH inbound | nothing; this hop only answers |
| `gw_to_client` | yes — PUSH outbound | the connection's send path draining |
| `client_to_gw` | yes — CONNECT and RELAY inbound | admission refusal (CONNECT); waiting for relay buffer space (RELAY) |
| `gw_to_app` | yes — CONNECT and RELAY outbound | the app acknowledging (CONNECT) or accepting (RELAY) |
| `registration` | **no** — a connection state | the gateway becoming able to drive the connection |

That last row is the **registration gate** (§2.2), and it is deliberately not an
arrow in the sketch above. It is a state of a connection that *already exists* —
whether the gateway is yet able to drive it — so a call parked there is waiting
on a flag, not on a wire. All three flows meet it, none of them owns it, and
giving it its own section is what keeps its metrics from being filed under
whichever flow happened to notice them first.

**The two metric tags.** `flow` ∈ {`push`, `connect`, `relay`}, and `site` as
tabled above. The tag is `site` rather than `hop` precisely because of that last
row: tagging those meters `hop=registration` would assert that registration is a
segment between two parties, which is the kind of claim this section exists to
stop making. Neither tag is redundant — `site` alone cannot separate CONNECT
from RELAY, since both end on `gw_to_app`; and `flow` alone cannot separate the
registration gate from CONNECT's outbound hop, since both are `flow=connect`.

**Meters outside the catalog.** Carrying `flow` and `site` is itself a claim:
that the meter is about calls being held up somewhere. A meter that describes a
*population* rather than a wait, or the handling of a call as a whole, carries
neither tag, and that absence is how the two kinds are told apart. There are three
such meters today. `wsgw.connections` is the size of the gateway's connection
registry, partitioned by a `state` tag:

| `state` | The connection is… |
|---|---|
| `awaiting_registration` | known to the app, but its session not yet handed over (§2.2) |
| `registered` | usable by the gateway in both directions |
| `awaiting_termination` | flagged by the gate, waiting for the session so it can be closed (§2.2) |

The three values are mutually exclusive and exhaustive, so they sum back to the
registry's size. The states are read off the connections themselves rather than
tallied as they change, which is what keeps the sum true.

The other two describe the gateway's handling of a push, from reading the request
to having its answer ready, whatever happens in between:

| Metric | Meaning |
|---|---|
| `wsgw.push.duration` | How long the gateway takes to handle a push, partitioned by a `status` tag: the HTTP status it answers with. Includes any wait at the registration gate (§2.2) or for the send path (§2.3.2), so it shows *that* pushes are slow; the meters of those two sites show *where*. |
| `wsgw.push.inflight` | How many pushes the gateway is handling, itself included, as seen by each push when it starts. A distribution rather than a gauge like `wsgw.connect.inflight`, so that its maximum catches bursts too short for a periodic reading. |

Neither is the input to any knob or signal.

**The signal rule.** One rule governs the whole catalog:

> A signal is emitted on the flow's **inbound** hop, and reports congestion
> detected on its **outbound** hop.

This is why the outbound hops carry the interesting knobs and metrics while the
inbound hops carry the status codes, and why the two must not be conflated: the
place a caller *learns* about congestion is never the place the congestion *is*.

The rule also explains RELAY without making it a special case. Its inbound hop
is a WebSocket frame rather than an HTTP request, so there is no request in
flight to answer — the rule still holds, but the only signal it can carry is
nothing. §2.5 covers what the gateway does instead.

### 2.2 The registration gate — connection readiness

Not a hop; a state that all three flows meet. It exists because the WebSocket
connection becomes usable by its two *peers* before it becomes usable by the
*gateway*.

**Why the gap exists.** This is specific to the Jakarta framework used for this
implementation: the framework makes the fully functional connection available to
the application asynchronously in a callback — a remnant of the pre-Loom Java
versions where load could only be scaled up using reactive mechanisms. Due to
this asynchronicity, the connection becomes available to both the WebSocket
client and the application even before it is made available to the gateway
implementation (and before the gateway becomes able to take over managing the
traffic over the connection).

So when a new WebSocket connection is opened, a sub-millisecond window may be
open in which the app has been notified about the new connection and has
received the connection id, while the connection is not yet usable by the
gateway.

**Trigger.** Anything that needs the connection arrives while the gateway is
still inside that window. In practice that is a push (§2.3), which must park at
the gate before it can reach the `gw_to_client` hop.

**Knobs.**

| Knob | Controls |
|---|---|
| `registrationWaitTimeout` | How long the gateway is willing to stay in this window before declaring the connection definitively unusable. When it expires, the gateway *flags the connection for termination*. |

**Metrics.**

| Metric | Meaning |
|---|---|
| `wsgw.registration.waits` | Connections where something arrived before the connection had finished establishing. This counts the *race*, which is benign and normally clears in under a millisecond. It is not a distress signal, and thresholding it would shed load during healthy operation. |
| `wsgw.registration.timeouts` | Connections flagged for termination because `registrationWaitTimeout` expired before they registered. Every increment is one connection flagged, so unlike the race count above this **is** a distress signal. It is also a direct count of establishments that failed, which is why §2.4 uses it as an input to `connectFailurePreemptThreshold`. |
| `wsgw.connections{state="awaiting_termination"}` | How many connections are flagged, but still awaiting termination. Not a gate meter: it is one state of the connection registry, so it carries `state` rather than `flow`/`site` and is named for the registry it reads (§2.1). |

**The two counters are CONNECT-flow metrics** (`flow=connect`,
`site=registration`), not PUSH-flow metrics, even though a push is usually the
caller that discovers the condition. A registration timeout is an establishment that did not complete;
that a push was the one holding the stopwatch is incidental. §2.4 consumes them
on exactly that reading.

**What flagging does.** Flagged connections don't relay messages coming from the
client, so a flagged connection is dead in the RELAY direction as well as the
PUSH direction. The connection is terminated when the Jakarta framework finally
makes the fully functional connection available to the application, and is
closed with **1013** (`TRY_AGAIN_LATER`) and a short reason phrase. The place of
the termination has been chosen in the workflow on the assumption that, if the
connection establishment went as far as to provide a connection id to the app
which has come to the gateway requesting to push a message to the client over
the connection, the Jakarta framework will eventually register the connection
and removal from the map will eventually happen.
`wsgw.connections{state="awaiting_termination"}` gauges the count of flagged
connections where actual termination is yet to happen.

**Signals.** None of its own — the gate has no inbound hop. A caller parked at
it is on some flow's inbound hop, and that hop answers: §2.3 turns a gate
timeout into **410 Gone**.

**Dependencies.**

```mermaid
flowchart TD
    R0["Something arrives before the connection\nfinishes registering"]
    R0 --> KnobReg{{"registrationWaitTimeout"}}
    KnobReg -->|"registers before it expires"| RaceOK["wsgw.registration.waits\n(metric — benign race, not thresholded)"]
    KnobReg -->|"still unregistered when it expires"| FlagForTermination["connection flagged for termination"]
    FlagForTermination --> MetricTerm["wsgw.registration.timeouts\n(metric)"]
    FlagForTermination --> MetricAband["wsgw.connections{state=awaiting_termination}\n(metric — gauge, returns to zero)"]
    FlagForTermination --> Close(["WebSocket closed with 1013 TRY_AGAIN_LATER"])
    MetricTerm -.->|"input to"| Ext1[["§2.4: connectFailurePreemptThreshold"]]
    FlagForTermination -.->|"answered on the inbound hop as"| Ext2[["§2.3: 410 Gone"]]
```

### 2.3 PUSH — app → client

#### 2.3.1 Inbound hop `app_to_gw` — where the signals are emitted

**Entry point.** `POST /message/{connectionId}` — the app hands the gateway a
payload to deliver as a text frame on the client's WebSocket.

This hop carries no congestion of its own. Its whole job is to answer for what
happened at the registration gate (§2.2) and on the outbound hop (§2.3.2).

**Signals.**

| Condition | Signal |
|---|---|
| Send path fails to drain within `sendLockTimeout` (§2.3.2) | **429** |
| Connection not registered within `registrationWaitTimeout` (§2.2) | Connection **flagged for termination**; push answers **410 Gone**, no `Retry-After` |
| `sendLockTimeoutsPreemptThreshold` exceeded within `sendLockTimeoutCountWindow` (§2.3.2) | **503** + `Retry-After` = jittered time remaining on `sendLockTimeoutPreemptHoldDown` |
| Session write error (not backpressure) | **502 Bad Gateway** |

**A transport-level failure on this request is not a backpressure signal.** The
caller's connection to the gateway can be closed by ordinary HTTP keep-alive
expiry — invisible from outside and independent of load — so a POST to this
endpoint can fail with no response at all even while the gateway is otherwise
healthy and none of §1's codes apply. This is the same class of failure any HTTP
server can produce for any pooled client connection; it is not specific to
congestion, and wsgw cannot distinguish "the message never arrived" from "the
response was lost after the message arrived." Callers must retry such failures
on a fresh connection themselves, which — as with §2.5's retry contract for
RELAY — means accepting occasional duplicate delivery as the cost of
at-least-once semantics on this flow.

#### 2.3.2 Outbound hop `gw_to_client` — where the congestion is

**Trigger.** Delivery does not complete within its budget, typically because the
gateway↔client link is slow, which keeps that connection's send path busy so
further pushes to the same connection queue behind it.

**Knobs.**

| Knob | Controls |
|---|---|
| `sendLockTimeout` | How long a push — over a fully functional WebSocket connection — can accumulate on `wsgw.send_lock.wait` before failing with 429. The push-congestion budget proper. |
| `sendLockTimeoutCountWindow` / `sendLockTimeoutsPreemptThreshold` | Send-lock timeouts *on one connection* are counted in consecutive windows of `sendLockTimeoutCountWindow`; once the count within a window exceeds `sendLockTimeoutsPreemptThreshold`, the gateway sheds further pushes to **that connection** with 503. The windows are fixed, not sliding: the count restarts from zero when a window ends, so a burst that straddles two windows is counted as two smaller ones. One metric counts toward it: `wsgw.send_lock.timeouts`. Note this is a different knob pair from §2.4.1's, which refuses *new* connections; the two never refer to each other, and neither one's breach affects the other's flow. |
| `sendLockTimeoutPreemptHoldDown` | Once `sendLockTimeoutsPreemptThreshold` trips, how long the gateway keeps shedding pushes to that connection before it looks at the timeout count again. Also the basis for the `Retry-After` it sends while shedding. |

**Metrics.**

| Metric | Meaning |
|---|---|
| `wsgw.send_lock.wait` | How long pushes wait for the connection's send path to free up; the leading indicator of push congestion. Recorded around the `sendLock` acquisition itself, so a wait that ends in a timeout (→ 429) is included alongside successful acquisitions. |
| `wsgw.send_lock.timeouts` | Counts the timeouts already noted in `wsgw.send_lock.wait` above; the input to `sendLockTimeoutsPreemptThreshold`. |

Both carry `flow=push`, `site=gw_to_client`.

**The threshold is per connection.** Each connection keeps its own timeout count
and its own hold-down, so a client whose link has stalled costs only the pushes
addressed to *it*; pushes to every other connection are unaffected. This narrows
§1's qualification about 503 without contradicting it: the condition and the
shedding do share one connection, but the party whose behaviour caused it is the
**client** at the far end, never the app that receives the 503. The app is still
being told "the gateway is conserving itself", not "you are pushing too fast".

Note that a push-side threshold cannot be relieved by admission control the way
§2.4's can: it governs long-lived connections that already exist, so there are no
new arrivals to refuse. The hold-down is what stands in for that relief — while
it holds, the stalled send path gets an uncontended interval in which to drain —
and, as in §2.4.1, it is also what keeps the threshold from chattering.

**`Retry-After` is the jittered time remaining on the hold-down**, for the same
reason as §2.4.1: the gateway knows when the gate reopens, so it says so, and
jitters the value so that callers shed at different points during one hold-down
do not all return at the same instant.

**A shed push is refused ahead of everything else.** The threshold is consulted
before the registration gate (§2.2) and before the send path, so a push answered
with 503 never parks at the gate and never contends for the send path — it moves
neither `wsgw.send_lock.wait` nor `wsgw.send_lock.timeouts`.

**Dependencies.**

```mermaid
flowchart TD
    subgraph inbound["inbound hop — app_to_gw"]
        Sig429(["429"])
        Sig503(["503 + Retry-After"])
        Sig502(["502 Bad Gateway"])
        Sig410(["410 Gone"])
    end

    subgraph outbound["outbound hop — gw_to_client"]
        S0["Push waits for connection's\nsend path to drain"]
        S0 --> MetricAvg["wsgw.send_lock.wait\n(metric — leading indicator only)"]
        S0 -->|"still waiting when\nit expires"| KnobSend{{"sendLockTimeout"}}
        KnobSend --> MetricWaitCount["wsgw.send_lock.timeouts\n(metric)"]
        MetricWaitCount -->|"input to"| KnobPreempt{{"sendLockTimeoutCountWindow /\nsendLockTimeoutsPreemptThreshold\n(per connection)"}}
        KnobPreempt -->|"breached"| KnobHoldDown{{"sendLockTimeoutPreemptHoldDown"}}
        KnobHoldDown -->|"expired — re-evaluate the count"| KnobPreempt
        WriteErr["session write error\n(not backpressure)"]
    end

    KnobSend --> Sig429
    KnobHoldDown -->|"shedding; Retry-After =\ntime remaining, jittered"| Sig503
    WriteErr --> Sig502
    Gate[["§2.2: registration gate expired"]] --> Sig410
```

### 2.4 CONNECT — client → app

#### 2.4.1 Inbound hop `client_to_gw` — admission, and where the signals are emitted

**Entry point.** `GET /connect` — the gateway relays the client's connection
request to the app and only completes the WebSocket upgrade if the app accepts.

Unlike PUSH's inbound hop, this one does carry a control of its own: admission.
It is the door, so it is the only place new arrivals can be refused.

**Knobs.**

| Knob | Controls |
|---|---|
| `maxInFlightConnects` | Admission bound on concurrent connection establishments. Compared against `wsgw.connect.inflight` (§2.4.2). |
| `defaultAdmissionHoldDown` | What the admission 503's `Retry-After` falls back to when `wsgw.connect.latency` (§2.4.2) holds no samples to estimate from. Not a hold-down the gateway enforces — see the `Retry-After` discussion below. |
| `connectFailureCountWindow` / `connectFailurePreemptThreshold` | Establishment failures are counted in consecutive windows of `connectFailureCountWindow`; once the count within a window exceeds `connectFailurePreemptThreshold`, the gateway sheds *new* connections with 503. The windows are fixed, not sliding: the count restarts from zero when a window ends, so a burst that straddles two windows is counted as two smaller ones. Two metrics count toward it: `wsgw.connect.timeouts` (§2.4.2) and `wsgw.registration.timeouts` (§2.2). Note this is a different knob pair from §2.3.2's `sendLockTimeoutCountWindow` / `sendLockTimeoutsPreemptThreshold`, which sheds pushes on connections that already exist; the two never refer to each other, and neither one's breach affects the other's flow. |
| `connectPreemptHoldDown` | Once `connectFailurePreemptThreshold` trips, how long the gateway keeps shedding before it looks at the failure rate again. Also the basis for the `Retry-After` it sends while shedding. |

Shedding new connections is the remedy that matches this cause. Establishment is
a transient, bounded activity, so refusing new arrivals lets the pipeline drain,
after which the rate falls and the threshold clears itself.

**That self-clearing is also why the threshold needs a hold-down.** A bare "shed
while the rate is above the threshold" rule oscillates: shedding cuts the
arrival rate, so failures fall, so the threshold clears, so the flood resumes and
trips it again. The gateway therefore stays in shedding mode for the whole of
`connectPreemptHoldDown` once tripped, and only re-evaluates the rate when it expires.
The hold-down is not a second threshold — it is what keeps the first one from
chattering.

**`Retry-After` is the time remaining on the hold-down.** §1 requires
`Retry-After` on 503 because a caller cannot infer when a condition it did not
cause will clear. Here the gateway does know, so it should send what it knows
rather than a constant: a fixed value sends callers back while the gate is still
shut, and one that outlives the hold-down wastes capacity. The value must also
carry jitter — every caller shed in the same window would otherwise return in
lockstep and the herd would re-trip the threshold on the first evaluation after
the gate opens, which is the oscillation the hold-down exists to prevent,
re-entered from the client side.

**`maxInFlightConnects` needs the jitter but not the hold-down.** It bounds a
level that falls as connects complete, so it clears on its own without
chattering, and there is no shedding interval whose remainder could be reported.
But the herd argument is independent of that, and survives intact — every caller
shed while the level is over the bound would otherwise be told the same number,
return in lockstep, and drive the level back over the bound together. So the
admission 503 jitters too, by the same `[0.5, 1.0]` scaling and for the same
reason.

**What it jitters is an estimate, not a remainder.** With no hold-down to read a
remainder off, the gateway sizes the wait from what it does know: the `0.9`
quantile of `wsgw.connect.latency` (§2.4.2), the time it currently takes the app
to acknowledge a connect. That is the timescale on which an in-flight slot
frees, so it is the right order of magnitude — but it is a prediction about the
near future, where `connectPreemptHoldDown`'s remainder is a fact about an
interval already fixed. Two consequences worth stating plainly:

- The estimate is only as good as its evidence. Before any connect has completed
  the timer is empty and there is no estimate at all, which is what
  `defaultAdmissionHoldDown` covers.
- It answers "how long does one connect take", not "how long until *my* turn".
  Under a burst of N shed callers, one slot freeing per estimate-interval cannot
  admit N of them, so some will be shed again on their first retry. The jitter
  spreads that second wave; it does not eliminate it. Sizing the value by queue
  depth rather than by service time is the obvious refinement, and is not
  implemented.

**Signals.**

| Condition | Signal |
|---|---|
| App acknowledgement exceeds `connectWaitTimeout` (§2.4.2) | **504** |
| `connectFailurePreemptThreshold` exceeded within `connectFailureCountWindow` | **503** + `Retry-After` = jittered time remaining on `connectPreemptHoldDown` |
| `wsgw.connect.inflight` exceeds `maxInFlightConnects` | **503** + `Retry-After` = jittered `0.9` quantile of `wsgw.connect.latency`, or jittered `defaultAdmissionHoldDown` when that timer is empty |
| App unreachable (not backpressure) | **502 Bad Gateway** |
| App declined the connect with 401 | **401**, with the gateway's own `WWW-Authenticate` header |
| App answered the connect with anything else but 204 | **502 Bad Gateway**; the app's own status and headers are not passed on |

#### 2.4.2 Outbound hop `gw_to_app` — where the congestion is

**Entry point.** `GET /ws/connect/{connectionId}` on the app.

**Trigger.** The app is slow to acknowledge the connection request.

**Knobs.**

| Knob | Controls |
|---|---|
| `connectWaitTimeout` | How long the gateway waits for the app's connect acknowledgement before failing with 504. The wait includes establishing the HTTP connection to the app: one not established in time is a timeout like any other. |

**Metrics.**

| Metric | Meaning |
|---|---|
| `wsgw.connect.inflight` | Connection establishments currently awaiting the app. Measured here; consumed by `maxInFlightConnects` at the door. |
| `wsgw.connect.latency` | How long the app takes to acknowledge. Its `0.9` quantile sizes the admission 503's `Retry-After` (§2.4.1). |
| `wsgw.connect.timeouts` (tag `phase`) | Connects that exceeded the wait timeout, by the phase they were in when it ran out: `connect` — the HTTP connection to the app was not yet established, so the app was not reached at all; `response` — the app was reached and did not acknowledge in time. A rising `connect` count points at reachability (network, a down or blackholed app), a rising `response` count at a slow app. |

All three meters carry `flow=connect`, `site=gw_to_app`; `wsgw.connect.timeouts`
also carries `phase`.

**`wsgw.connect.latency` times the wait, not the success.** A connect that ends
at `connectWaitTimeout` is recorded alongside one the app answered — same
convention as `wsgw.send_lock.wait` (§2.3.2), and for a sharper reason here:
the timeouts *are* the slow tail. Excluding them would leave the quantile
describing only the connects that were fast enough to survive, at precisely the
moment the gateway consults it to answer a caller it is refusing. That holds for
a connect that ran out the wait while still establishing the HTTP connection to
the app: it burned the whole wait, so it is recorded like any other timeout, and it
counts toward the preempt threshold. A connect that failed at once — refused,
reset, unresolvable (502) — burned nothing and is not recorded: that is a
reachability failure, not a latency sample.

`wsgw.connect.timeouts` and `wsgw.registration.timeouts` (§2.2) both
feed `connectFailurePreemptThreshold`, and both are counts of
establishments that failed — the first observed while waiting for the app's
acknowledgement, the second observed when the registration gate expired. They
differ only in where the failure was noticed. Adding them is therefore sound
rather than a convenience: the sum is the rate at which connection
establishment is not completing, which is precisely what the threshold exists
to watch.

The other two metrics do not feed that threshold, but neither is a bystander:
each is the input to one half of the admission decision. `wsgw.connect.inflight`
is a level rather than a failure count, and it is what `maxInFlightConnects`
compares against to decide *whether* to refuse. `wsgw.connect.latency` decides
*what to say* when refusing — it sizes the `Retry-After`, and is a leading
indicator for the operator besides.

**Dependencies.**

```mermaid
flowchart TD
    subgraph inbound["inbound hop — client_to_gw"]
        Sig504(["504"])
        Sig502(["502 Bad Gateway"])
        Sig401(["401"])
        KnobMaxInFlight{{"maxInFlightConnects"}}
        KnobPreempt{{"connectFailureCountWindow /\nconnectFailurePreemptThreshold"}}
        KnobHoldDown{{"connectPreemptHoldDown"}}
        KnobDefaultHoldDown{{"defaultAdmissionHoldDown"}}
        AdmissionWait["admission Retry-After estimate\n(jittered)"]
        Sig503(["503 + Retry-After"])
        KnobPreempt -->|"breached"| KnobHoldDown
        KnobHoldDown -->|"expired — re-evaluate the rate"| KnobPreempt
        KnobHoldDown -->|"shedding; Retry-After =\ntime remaining, jittered"| Sig503
        KnobMaxInFlight -->|"breached"| Sig503
        KnobDefaultHoldDown -->|"used when the timer\nholds no samples"| AdmissionWait
        AdmissionWait -->|"sizes Retry-After on"| Sig503
    end

    subgraph outbound["outbound hop — gw_to_app"]
        C0["Client connect request relayed to app\n(awaiting acknowledgement)"]
        C0 --> MetricInFlight["wsgw.connect.inflight\n(metric)"]
        C0 -->|"timed whether the app answers\nor the wait expires"| MetricLatency["wsgw.connect.latency\n(metric)"]
        C0 -->|"still waiting when\nit expires"| KnobTimeout{{"connectWaitTimeout"}}
        KnobTimeout --> MetricTimeoutCount["wsgw.connect.timeouts\n(metric)"]
        C0 -->|"app responds in time\nwith 401"| AppDeclined["app declines"]
        C0 -->|"app responds in time with\nneither 204 nor 401"| AppUnexpected["unexpected answer\n(not interpreted)"]
        AppUnreachable["app unreachable\n(not backpressure)"]
    end

    MetricInFlight -->|"input to"| KnobMaxInFlight
    MetricLatency -->|"input to (0.9 quantile)"| AdmissionWait
    MetricTimeoutCount -->|"input to"| KnobPreempt
    ExtTerm[["§2.2: wsgw.registration.timeouts"]] -.->|"input to"| KnobPreempt
    KnobTimeout --> Sig504
    AppDeclined --> Sig401
    AppUnexpected --> Sig502
    AppUnreachable --> Sig502
```

### 2.5 RELAY — client → app

#### 2.5.1 Inbound hop `client_to_gw` — the buffer, and the actions in place of signals

**Entry point.** An inbound WebSocket frame from the client. Each connection has
its own relay buffer, bounded by `appwardDispatcherQueueSize`, which the
receiving side fills and the outbound hop drains.

**Trigger.** The client produces frames faster than the app drains them, so the
connection's relay buffer fills.

**The asymmetry.** By the signal rule (§2.1) this hop is where a signal would be
emitted — but the trigger arrived as a WebSocket frame, so there is no HTTP
request in flight to reject and none of §1's status codes apply. What the
gateway does instead acts on the connection itself, in two steps that occupy the
slot a signal would, aimed back at the producer:

1. **Stop reading the client socket, while a frame waits for buffer space.** A
   frame that finds the buffer full waits, and the gateway reads no further
   frames from that connection meanwhile. The OS flow-control window closes and
   the client's writes stall. This is TCP backpressure: the closest analogue to
   natural backpressure, and it loses no data. It is not an action taken when a
   budget expires; it is the state the connection is in for the whole wait.
2. **Drop the frame, when its wait exceeds `relayEnqueueTimeout`.** The
   waiting frame is discarded and reading resumes. Frames already in the buffer,
   and the one being relayed to the app, are kept.

**RELAY is best-effort.** Messages from client to app may be lost under
congestion and duplicated on retry (§2.5.2); order within a connection is kept
where cheap. The trade is deliberate: a client relays over the same connection
PUSH delivers over, and PUSH is where the gateway's value lies, so RELAY
congestion never closes the WebSocket. Nor is a close needed to protect the
gateway: a client that keeps sending into a full buffer is already contained,
because the buffer is bounded and reading stops.

**Knobs.**

| Knob | Controls |
|---|---|
| `appwardDispatcherQueueSize` | Per-connection relay buffer bound. |
| `relayEnqueueTimeout` | How long a frame may wait for buffer space, with reading stopped, before it is dropped. |

**Metrics.**

| Metric | Meaning |
|---|---|
| `wsgw.relay.buffer.connections` (tag `fill`) | How many of this gateway instance's connections have their relay buffer in each `fill` band (below); summed across the bands, it is the number of connections. The only early warning for this flow. Watch the share of connections in `high` and `full` rather than the counts themselves: a rising share means drains are falling behind, and its size tells a few connections backing up from most of them. Across gateway instances, sum each band's counts before dividing; averaging per-instance shares gives a nearly empty instance the same weight as a busy one. The metric is sampled, so a buffer that fills up and empties between two samples leaves no trace here; `wsgw.relay.enqueue.wait` records every wait a full buffer caused. |
| `wsgw.relay.enqueue.wait` | How long a frame waited for buffer space, with reading stopped. Recorded when the wait ends, so a stall still in progress shows up at most one `relayEnqueueTimeout` late. |
| `wsgw.relay.enqueue.drops` | Frames dropped because their wait exceeded `relayEnqueueTimeout`. |

**Fill bands.** Band edges are fractions of `appwardDispatcherQueueSize`, written
*b*, so they stay put when the bound is re-tuned. `empty` and `full` are fixed by
the buffer itself; the split at half the bound is a convention.

| Band | Buffer holds | Meaning |
|---|---|---|
| `empty` | nothing | The drain is keeping up. |
| `low` | more than 0, at most *b*/2 | Some backlog; normal for bursty traffic. |
| `high` | more than *b*/2, fewer than *b* | Nearing the point where reading stops. |
| `full` | *b* | The next frame waits, and reading from the client stops (step 1 above). |

**Signals.** None over HTTP — see the two steps above. Because relay congestion
cannot turn a request red, it is observable only through the buffer-fill, drop
and retry metrics.

#### 2.5.2 Outbound hop `gw_to_app` — where the congestion is

**Entry point.** `POST /ws/message/{connectionId}` on the app, driven by the
per-connection drain.

**Knobs.**

| Knob | Controls |
|---|---|
| `relayResponseTimeout` | How long the gateway waits for the app to accept a relayed message. On expiry the message is re-sent, up to `maxRelayRetries` times and while `relayRetryBudget` allows; otherwise the message is dropped. |
| `maxRelayRetries` | How many times a message whose timeout expired is re-sent before the gateway drops it. Zero means the first timeout expiry drops the message. `relayRetryBudget` can still refuse a retry this knob allows. |
| `relayRetryInterval` | How long the gateway waits before each retry. Spacing only — it has no bearing on whether a retry is attempted. |
| `relayRetryBudget` | The share of recent relay attempts, first sends and retries alike, that may be retries, e.g. 10–20%, counted per gateway instance. At `0.1`, retries settle at about 1/9 of first sends, which is 10% of all attempts. `wsgw.relay.retries` over `wsgw.relay.attempts` is the quantity this limits. When it is spent, a message whose timeout expired is dropped without a retry, even if `maxRelayRetries` would allow one. A window in which no retry has been made has spent nothing, so the first retry in each window is always allowed. |
| `relayRetryBudgetWindow` | The length of the window over which `relayRetryBudget` is counted. Windows are fixed, not sliding: retries and attempts restart from zero when a window ends, so the share is judged afresh at each restart. Long enough that one short burst of late responses does not spend the budget for the whole window. |

**Metrics.**

| Metric | Meaning |
|---|---|
| `wsgw.relay.latency` (tag `phase`) | How long the app takes to accept one relay attempt. A retried message contributes one sample per attempt. `phase` is the phase the attempt ended in: `response` — the HTTP connection was up, and the app accepted the message or the response timeout ran out; `connect` — the HTTP connection to the app was not established in time. |
| `wsgw.relay.attempts` | Relay attempts made, first sends and retries alike, counted when the attempt starts — so an attempt that never reaches the app counts too. The denominator for the two counters below: `wsgw.relay.retries` over `wsgw.relay.attempts` is the share `relayRetryBudget` limits. |
| `wsgw.relay.retries` | Messages re-sent after a timeout expiry. A rising count means the drain is stalling before the buffer shows it. |
| `wsgw.relay.retry.exhaustions` | Messages dropped because their retries ran out. Every increment is a message the gateway gave up on — possibly processed by the app, possibly lost — so this is a distress signal. |
| `wsgw.relay.retry.budget.drops` | Messages dropped without a retry because `relayRetryBudget` was spent. A rising count means most relays are timing out: the app as a whole is slow, not one instance of it. |
| `wsgw.relay.failures` (tag `reason`) | Relay attempts that did not end in a delivery although the app was not merely slow: `4xx` and `5xx` — the app answered with that status class; `other` — any other non-2xx answer; `unreachable` — no answer at all (refused, reset, unresolvable). Counted per attempt, once, and not retried. Timeout expiries are not failures here: they have the retry counters above. |

All six meters carry `flow=relay`, `site=gw_to_app`; `wsgw.relay.latency` also
carries `phase`, and `wsgw.relay.failures` carries `reason`. They also cover the
disconnect notifications the gateway sends to the app, which are relayed the same
way.

**`wsgw.relay.latency` times the wait, not the success.** Same convention as
`wsgw.connect.latency` (§2.4.2): a relay attempt that ends at
`relayResponseTimeout` is recorded alongside one the app accepted, because the
timeouts are the slow tail — including one that ended while the HTTP connection to
the app was still being established (`phase=connect`), which is retried like any
other expiry. A relay that failed at once (connection refused, reset and the like)
is not recorded — that is a reachability problem, not a latency. Such a relay is
not retried: the message is dropped, and none of the retry counters moves.

**What the gateway makes of the app's answer.** Any 2xx answer is a delivery;
200 is the documented one, and another 2xx is delivered with a warning in the
log. A non-2xx answer is a failed delivery: logged as an error, counted in
`wsgw.relay.failures`, not timed in `wsgw.relay.latency`, and not retried. The
gateway does not yet distinguish among non-2xx answers — a 429, 503 or 504 from
the app is treated like any other refusal, and `Retry-After` is not read.

**Retry is re-delivery.** A timeout expiry does not mean the app failed to
process the message — the response may merely be late. Retrying can therefore
deliver a message twice, so `POST /ws/message/{connectionId}` must be idempotent
or otherwise tolerate duplicates; the gateway attaches no message id to help
tell them apart. That is part of the app-side contract, not an implementation
detail.

**Retries are capped across messages, too.** A late response usually means the
app is still working on the message, and a retry does not stop that work, so
every retry adds load — most of all when the app is already saturated.
`relayRetryBudget` (a retry budget is the term Envoy and Finagle use; unlike the
time budgets elsewhere in this document, it limits a share of traffic) tells the
two cases apart without the gateway knowing which instance answered. If one
instance out of k is slow, about 1/k of relays time out and their retries fit in
the budget. If the app as a whole is slow, most relays time out, the budget is
spent at once, and those messages are dropped instead of piling duplicate work
onto the app.

**Each relay carries its timeout.** With each relay attempt the gateway sends
`relayResponseTimeout` for that attempt, in milliseconds, as a request
header (name not yet decided). An app may note arrival time plus that value as a
local deadline and, when it takes the message off its own queue, drop it
unprocessed if the deadline has passed: by then the gateway has already retried
or dropped it. Honouring the header is optional. The value is relative rather
than an absolute timestamp, so gateway and app clocks need not agree; it leaves
out network and load-balancer transit time, which errs toward the app keeping a
message slightly too long. It reduces duplicate work without preventing
duplicates: a message taken off the app's queue just before its deadline is
still processed, and so is its retry.

**The two relay time budgets interact — across the two hops.** Retries occupy
the connection's single drain path, so the worst-case head-of-line stall is
`(maxRelayRetries + 1) × relayResponseTimeout + maxRelayRetries ×
relayRetryInterval`. A stalled drain is exactly what fills the buffer on the
inbound hop, so if `relayEnqueueTimeout` is shorter than that stall, one slow
message on a busy connection also makes frames drop on the inbound hop, and the
operator sees both hops' drop counts move from one cause. The two budgets have
to be tuned against each other even though they sit on different hops.

**Dependencies.**

```mermaid
flowchart TD
    subgraph inbound["inbound hop — client_to_gw"]
        E1["Inbound WebSocket frame"]
        ActDrop(["drop the waiting frame;\nreading resumes"])
        E1 --> MetricFill["wsgw.relay.buffer.connections\n(metric — tag fill: empty/low/high/full)"]
        MetricFill -->|"input to"| KnobQueueSize{{"appwardDispatcherQueueSize"}}
        KnobQueueSize -->|"buffer full"| ActStopRead(["stop reading the client socket\nwhile the frame waits\n(TCP backpressure)"])
        ActStopRead --> KnobEnqueueTimeout{{"relayEnqueueTimeout"}}
        KnobEnqueueTimeout -->|"still waiting when\nit expires"| ActDrop
        ActStopRead --> MetricWait["wsgw.relay.enqueue.wait\n(metric)"]
        ActDrop --> MetricDrops["wsgw.relay.enqueue.drops\n(metric)"]
    end

    subgraph outbound["outbound hop — gw_to_app"]
        E0["Buffered frame relayed to app"]
        ActDropMessage(["drop the message"])
        E0 --> MetricLatency["wsgw.relay.latency\n(metric — leading indicator only)"]
        E0 --> MetricAttempts["wsgw.relay.attempts\n(metric)"]
        E0 -->|"app hasn't accepted when\nit expires"| KnobTimeout{{"relayResponseTimeout"}}
        KnobTimeout --> KnobRetries{{"maxRelayRetries /\nrelayRetryInterval"}}
        KnobRetries -->|"retries remain"| KnobBudget{{"relayRetryBudget /\nrelayRetryBudgetWindow"}}
        KnobBudget -->|"budget left,\nspaced by the interval"| E0
        KnobRetries -->|"retries exhausted"| ActDropMessage
        KnobBudget -->|"budget spent"| ActDropMessage
        KnobRetries --> MetricRetries["wsgw.relay.retries /\nwsgw.relay.retry.exhaustions\n(metrics)"]
        KnobBudget --> MetricBudgetDrops["wsgw.relay.retry.budget.drops\n(metric)"]
    end

    E1 -->|"drained by"| E0
```

---

## 3. Cross-effects

The flows are not independent; the matrix in §4 exists to keep the couplings
visible.

- **The registration gate couples CONNECT to both message flows.** §2.2 is
  reached by a push that must wait, and its expiry costs a connection that the
  client was also using to reach the app. So slow establishment does not merely
  delay pushes; it destroys connections, and each loss forces a client to
  reconnect, which feeds more work back into the same slow CONNECT flow. That
  loop is why `wsgw.registration.timeouts` is an input to §2.4's
  `connectFailurePreemptThreshold`: shedding new connections is what breaks it.

  This is distinct from PUSH congestion proper (§2.3.2), which answers 429 and
  leaves the connection intact. The two are told apart by which metric moves: a
  spike in `wsgw.registration.timeouts` points at establishment, a spike
  in `wsgw.send_lock.wait` points at the `gw_to_client` hop. Both surface
  on the same inbound hop, which is exactly why they need different metrics to
  be distinguishable.

- **Slow RELAY has no request-level symptom.** Unable to emit a signal, relay
  congestion stays invisible to HTTP callers and shows only in buffer fill and
  drop counts. Operators must watch those metrics directly.

- **The two relay time budgets straddle RELAY's own two hops** — see §2.5.2.

---

## 4. Congestion matrix (operator quick-reference)

| Flow / site | Hop | Trigger | HTTP request to answer? | Knobs | Key metrics | Signal (when) |
|---|---|---|---|---|---|---|
| **registration gate** (shared) | — (connection state) | Connection not usable by the gateway yet | No — answered on whichever inbound hop is waiting | `registrationWaitTimeout` | `wsgw.registration.waits`; `wsgw.registration.timeouts`; `wsgw.connections{state="awaiting_termination"}` | 410 via PUSH's inbound hop; connection flagged, closed 1013 |
| **PUSH** app→client | `app_to_gw` | — (answers only) | Yes — `POST /message/{id}` | — | — | 429; 410; 503+`Retry-After`; 502 |
| **PUSH** app→client | `gw_to_client` | Delivery exceeds budget (slow client link) | No | `sendLockTimeout`; `sendLockTimeoutCountWindow` / `sendLockTimeoutsPreemptThreshold` (per connection); `sendLockTimeoutPreemptHoldDown` | `wsgw.send_lock.wait`; `wsgw.send_lock.timeouts` | — (surfaces on `app_to_gw`) |
| **CONNECT** client→app | `client_to_gw` | Too many arrivals, or too many recent failures | Yes — `GET /connect` | `maxInFlightConnects`; `defaultAdmissionHoldDown`; `connectFailureCountWindow` / `connectFailurePreemptThreshold`; `connectPreemptHoldDown` | — (consumes the three below) | 503+`Retry-After` (admission: jittered connect-latency estimate; threshold: jittered rest of the hold-down) |
| **CONNECT** client→app | `gw_to_app` | App slow to ack | No | `connectWaitTimeout` | `wsgw.connect.inflight`; `wsgw.connect.latency`; `wsgw.connect.timeouts` | — (surfaces on `client_to_gw` as 504) |
| **RELAY** client→app | `client_to_gw` | Client outpaces app drain; buffer fills | **No** — WebSocket frame | `appwardDispatcherQueueSize`; `relayEnqueueTimeout` | `wsgw.relay.buffer.connections`; `wsgw.relay.enqueue.wait`; `wsgw.relay.enqueue.drops` | none over HTTP → stop reading socket → drop frame |
| **RELAY** client→app | `gw_to_app` | App slow to accept a relayed message | No | `relayResponseTimeout`; `maxRelayRetries`; `relayRetryInterval`; `relayRetryBudget` / `relayRetryBudgetWindow` | `wsgw.relay.latency`; `wsgw.relay.attempts`; `wsgw.relay.retries`; `wsgw.relay.retry.exhaustions`; `wsgw.relay.retry.budget.drops`; `wsgw.relay.failures` | none over HTTP → retry → drop message |

---

## 5. Implementation & current status

This layer records how much of the contract above is live today and the internal
mechanics behind it. Status tags: `[implemented]`, `[partial]`, `[planned]`.

### 5.1 The registration gate

Handled by `WsConnection.waitForSessionRegistrationToComplete`, reached through
`WsConnections.push`.

- **`registrationWaitTimeout`** — `[implemented]`. The *patient* wait absorbing the
  push-before-register race (Tomcat runs `onOpen` after the 101 is flushed). Fed
  from `Configuration.getRegistrationWaitTimeout()`: a settable field, default 10s,
  read from `WSGW_REGISTRATION_WAIT_TIMEOUT`. `sendLockTimeout` has the same default,
  but the two are independent: each has its own field and its own `Timeouts`
  component.
- **Race count** — `[implemented]`. A Micrometer `Counter`,
  `wsgw.registration.waits` tagged `flow=connect`, `site=registration`,
  registered eagerly in the `WsConnections` constructor (so the series reads 0
  rather than missing before the first race) and incremented once per raced
  connection. Exported like every other meter (§5.5).
- **Termination workflow on registration timeout** — `[partial]`. Today, on timeout,
    1. the connection is flagged for termination (`registrationTooLate`) and the
       app's push request is rejected with HTTP 410 *Gone*.
    2. a flagged connection is closed with **1013** (`TRY_AGAIN_LATER`) and
       a short reason phrase.
- **Counted once per flagged connection** — `[implemented]`. Both meters, and
  `CircuitBreaker.increment()`, are driven from the *transition* into
  `registrationTooLate` rather than from a `ConnectionGone` catch:
  `WsConnection` takes an `onRegistrationTimeout` `Runnable` (supplied by
  `WsConnections.createWsConnection` as `this::onRegistrationTimeout`) and runs
  it at the one place the flag is set, inside `registrationLock`. This is the
  same per-connection-vs-per-push distinction `wsgw.registration.waits` already
  makes. It matters because `waitForSessionRegistrationToComplete` throws
  `ConnectionGone` on *every subsequent* push to an already-flagged connection —
  counting the exception counted one flagged connection N times over, inflating
  `wsgw.registration.timeouts` and over-feeding the circuit breaker. The flagged
  *population* is not tallied at all any more: `wsgw.connections` derives each
  state from the connection itself, so it has no increment/decrement pair that
  could drift away from the registry it describes. Pinned by
  `ConnectTest.flaggedConnectionCountedOncePerConnection`.

### 5.2 PUSH

Handled by `WsConnections.push`, invoked from the `MessageRequest` filter.

- **429 on `sendLockTimeout`** — `[partial]`. `MessageRequest` returns 429
  (`"Retry later"`) when `push` throws `SendLockWaitTimedOut`. No `Retry-After`
  header yet.
- **`sendLockTimeout`** — `[implemented]`. The *fast-fail* wait on the
  per-session send lock (a `ReentrantLock`), read from
  `Configuration.getSendLockTimeout()` — a settable field, default 10s. It
  reaches `WsConnection` as the `Timeouts.sendLockWaitTimeout()` component; the
  record component kept the older name, so the two spellings refer to one
  value.
- **`wsgw.send_lock.wait`** — `[implemented]`. A Micrometer `Timer`,
  tagged `flow=push`, `site=gw_to_client`, wraps the
  `sendLock.tryLock` call in `WsConnection.sendMessage` and records the wait
  whether it succeeds or times out.
- **`wsgw.send_lock.timeouts`** — `[implemented]`. A Micrometer `Counter`, same tags,
  incremented on the `tryLock` failure. The same failure
  also feeds the per-connection send-lock breaker below.
- **`sendLockTimeoutCountWindow` / `sendLockTimeoutsPreemptThreshold` /
  `sendLockTimeoutPreemptHoldDown` and the 503** — `[implemented]`. Each
  `WsConnection` owns its **own** `CircuitBreaker`,
  produced by the `Supplier<CircuitBreaker>` that `Wsgw.getWsConnections` passes
  to `WsConnections` and invoked once per connection in
  `WsConnections.createWsConnection`. So count, threshold and hold-down are all
  per connection — unlike CONNECT's single shared instance (§5.3), and the reason
  the supplier is injected rather than the breaker itself. The breaker's lifetime
  is the holder's: `WsConnections.close` drops the holder, so a client that
  reconnects gets a fresh count and no inherited hold-down.
  `WsConnection.sendMessageSessionAssumed` calls `increment()` on the same
  `tryLock` failure that moves `wsgw.send_lock.timeouts`.
  `WsConnection.sendMessage` then checks `jitteredRemaining()` **first**, before
  the registration wait and before the send lock, and throws `RetryAfter`
  (carrying the remaining whole seconds) while it is non-null;
  `MessageRequest.doFilter` maps `RetryAfter` to **503** (`"Client overloaded"`)
  with `Retry-After` set to those seconds. `RetryAfter` extends
  `ConnectionException`, so it is caught ahead of the generic `Exception` → 502
  arm. All three knobs are settable fields: `sendLockTimeoutCountWindow` 30s,
  `sendLockTimeoutsPreemptThreshold` 3, `sendLockTimeoutPreemptHoldDown` 30s.

### 5.3 CONNECT

Handled by the `ConnectionRequest` filter (`registerWithApp`).

- **504 on connect timeout** — `[implemented]`. `ConnectionRequest` passes
  `connectWaitTimeout` (from `Configuration.getConnectWaitTimeout()`, default 10s)
  as the request timeout on the `Request.send` call to the app. When the app does
  not respond in time, `HttpTimeoutException` is caught and mapped to **504**
  (`"request timed out"`). That includes `HttpConnectTimeoutException`, a
  subclass the JDK throws when the request timeout runs out while the HTTP
  connection to the app is still being established. Any other failure to reach the
  app maps to **502**.
  A 401 from the app is answered with 401 and a `WWW-Authenticate` header set by the
  gateway; every other answer but 204 becomes a **502**, including a 429 or 503, whose
  `Retry-After` is lost.
- **`maxInFlightConnects` + 503 + `Retry-After`** — `[implemented]`.
  `ConnectionRequest` reads `maxInflightConnections` (from `Configuration.getMaxInFlightConnects()`,
  default 10 000) and answers **503** (`"Too many connect requests in-flight"` —
  distinct from the breaker's `"Too many connect requests"`, so the two 503s are
  tellable apart in a log) when the in-flight count exceeds it.
  `ConnectionRequest.jitteredAdmissionHoldDown` sizes the `Retry-After`:
  `connectLatencyTailSeconds()` reads the `ADMISSION_QUANTILE` (0.9) value out of
  the estimating timer's `takeSnapshot().percentileValues()` (see
  `wsgw.connect.latency` below), falls back to
  `Configuration.getDefaultAdmissionHoldDown()` (10s) when that comes back 0, and
  scales the result by a random fraction in `[MIN_ADMISSION_HOLD_DOWN_JITTER_FRACTION, 1.0]`.
  One constant, `ADMISSION_QUANTILE`, binds the quantile the timer is *built* to
  track (`publishPercentiles`) to the one that is *read back*; they have to agree,
  since a quantile Micrometer was not asked to track reads back as absent.

  The arithmetic stays in `double` seconds until the end, so the jitter applies to
  the full-precision estimate and there is exactly one rounding, floored at 1 —
  `Retry-After` is whole seconds by protocol, so 1 is the smallest value that
  still means "wait". Without that floor a sub-second tail, which is the ordinary
  case when the bound is breached by an arrival burst against a *healthy* app,
  would round to `Retry-After: 0` and invite the immediate retry the jitter exists
  to prevent.

  This jitter draws from `ThreadLocalRandom` inline, where
  `CircuitBreaker.jitteredRemaining()` takes an injected `DoubleSupplier`. That is
  a difference in what the two are, not an inconsistency: `CircuitBreaker` is a
  reusable component with unit tests that pin the jitter range exactly at both
  ends (`CircuitBreakerTest`), while this is one call site inside a filter that has
  no unit-test level at all, so `ConnectIT` asserts the range over real HTTP. The
  two sites accordingly keep their own min-fraction constants; §2.4.1 describes
  them as sharing a `[0.5, 1.0]` scaling because they currently do, not because
  anything binds them together.
- **`wsgw.connect.inflight`** — `[implemented]`. A Micrometer `Gauge` backed by an
  `AtomicInteger` in `ConnectionRequest`, tagged `flow=connect`, `site=gw_to_app`;
  incremented on entry, decremented in `finally`.
- **`wsgw.connect.timeouts`** — `[implemented]`. Micrometer `Counter`s in
  `ConnectionRequest`, same tags plus `phase`, one per `TimeoutPhase`, incremented
  when `HttpTimeoutException` is caught; the phase is read off the exception
  type (`TimeoutPhase.of`).
- **`connectFailureCountWindow` / `connectFailurePreemptThreshold`, `connectPreemptHoldDown`, jittered `Retry-After`** — `[implemented]`.
  `CircuitBreaker` holds the windowed failure count (`connectFailureCountWindow`,
  `connectFailurePreemptThreshold`) as decision state separate from the export
  meters above. Both `wsgw.connect.timeouts` (in `ConnectionRequest`, on
  `HttpTimeoutException`) and `wsgw.registration.timeouts` (in
  `WsConnections.push`, on `ConnectionGone`) feed the same shared instance via
  `increment()`. Once the count exceeds the threshold, `CircuitBreaker` sheds for
  `connectPreemptHoldDown` and does not re-arm until it elapses — further increments
  during hold-down don't extend it. `ConnectionRequest.doFilter` checks
  `CircuitBreaker.jitteredRemaining()` first and answers **503** with
  `Retry-After` set to that value while shedding. `jitteredRemaining()` scales
  the true remaining hold-down by a random fraction in `[0.5, 1.0]` so callers
  shed at different points during the same hold-down don't all retry at the
  instant the gate reopens (which would just re-trip the threshold). Both feeds
  are one increment per failed establishment — see §5.1 for why the registration
  side counts the flagging rather than the `ConnectionGone` throws.
- **`wsgw.connect.latency`** — `[implemented]`. A Micrometer `Timer` in
  `ConnectionRequest`, same tags. Recorded around the `registerWithApp` call on
  both the success path and the `HttpTimeoutException` path, so the slow tail is
  in the distribution rather than excluded from it; the 502 "app unreachable"
  path records nothing.

  The admission `Retry-After` above does not read the exported timer. Every sample
  is also recorded in a second timer, built with
  `publishPercentiles(ADMISSION_QUANTILE)` in a `SimpleMeterRegistry` that
  `ConnectionRequest` keeps to itself, and the 0.9 value is read back from that.
  So the estimate does not depend on the registry the gateway exports through:
  `OpenTelemetryMeterRegistry`, as `Main` builds it, drops `publishPercentiles`,
  so its `takeSnapshot().percentileValues()` comes back empty
  ([fixed issue](issues/fixed/admission-retry-after-ignores-latency.md)).
  `ConnectIT` runs the admission 503 under both registries. This is the same
  split as `CircuitBreaker`'s decision state, kept apart from the export meters.

  The estimating timer's quantile covers a sliding window (Micrometer's default:
  2 minutes, in 3 rotating buffers), so the estimate follows the app's current
  latency, and once connects have stopped for that long it is empty again and
  `defaultAdmissionHoldDown` applies. The value is also bucketed: Micrometer's
  default `percentilePrecision` gives roughly a percent of relative error, which
  is why `ConnectIT` asserts the derived `Retry-After` with a tolerance rather
  than exactly.

### 5.4 RELAY

Handled per connection by `Relay` / `Dispatcher` (a single virtual thread
draining a bounded `LinkedBlockingQueue`), created via `Relays`.

- **Bounded buffer** — `[implemented]`. `appwardDispatcherQueueSize`
  (`WSGW_APPWARD_DISPATCHER_QUEUE_SIZE`, default 1024) bounds the queue.
  1024 was the gateway's default from the start; `66637fc` lowered it to 20 by
  accident ([fixed issue](issues/fixed/relay-buffer-default-dropped-to-20.md)).
  No measurement backs either value. A high bound costs memory only while frames
  are actually waiting: a `LinkedBlockingQueue` allocates nothing in advance.
- **Connections by relay buffer fill** — `[implemented]`. `Relays.createMeters`
  registers four `wsgw.relay.buffer.connections` gauges (`flow=relay`,
  `site=client_to_gw`, `fill=empty|low|high|full`), each counting relays whose
  `Relay.queueSize()` falls in that band: `empty` at 0, `low` at
  `(0, queueSize/2]`, `high` at `(queueSize/2, queueSize)`, `full` at
  `queueSize` or above.
- **Relay enqueue timeout, stop-reading and drop** — `[implemented]`.
  `Dispatcher.accept` first tries a plain `queue.offer(dispatch)`; when the
  queue is full, it calls `queue.offer(dispatch, relayEnqueueTimeout,
  NANOSECONDS)`, which blocks the WebSocket-receiving thread for up to the
  timeout; while it blocks, no further frames are read from that connection,
  which is §2.5.1's stop-reading step. It reports the result as an
  `EnqueueStatus`: `ENQUEUED`, `ENQUEUED_AFTER_WAIT` or `DROPPED`. The timeout
  comes from `Configuration.getRelayEnqueueTimeout()`, a settable field, default
  40s: one slow message's worst-case stall at the default retry knobs is
  3 × 10s + 2 × 0.5s = 31s (§2.5.2), so 40s keeps it from also causing drops on
  this hop.
- **`wsgw.relay.enqueue.wait` / `wsgw.relay.enqueue.drops`** — `[implemented]`.
  `Relays.createMeters` registers a `Timer` and a `Counter` (`flow=relay`,
  `site=client_to_gw`); `Relay.dispatcherAccept` records the wait on
  `ENQUEUED_AFTER_WAIT` and `DROPPED`, and increments the counter on `DROPPED`.
  A frame that finds space at once records no wait.
- **`POISON` exempt from the enqueue timeout** — `[implemented]`.
  `Relay.sendDisconnect` no longer goes through `Dispatcher.accept`. It starts a
  virtual thread that enqueues the disconnect notification and then
  `Dispatcher.POISON` with `Dispatcher.blockUntilAccepted` (`queue.put`), which
  waits for space without a timeout and so can never drop either of them. A
  dropped `POISON` would leave the dispatcher's thread blocked in `queue.take()`
  and the relay in `Relays`, because only the dispatcher's `done` callback
  removes it. Running on its own thread keeps the WebSocket-receiving thread
  from blocking on close. No test pins this down directly; `ShutdownIT` sizes
  its queue to leave room for both entries.
- **`relayResponseTimeout`** — `[implemented]`. `Configuration.getRelayResponseTimeout()`
  (default 10s) flows through `Relays` and `Relay` into `Request.send`, which sets
  it as the per-request `HttpRequest` timeout, so a relay the app never answers is
  bounded. `Relay.relayToApp` treats the resulting `HttpTimeoutException` as an
  expiry event: it records the latency sample and goes to the retry decision.
- **Retry-then-drop escalation** — `[implemented]`. `Relay.relayToApp` loops over
  attempts; after an expiry, `Relay.Retries.tryReserveRetry` decides, in this
  order: `maxRelayRetries` reached → increment `wsgw.relay.retry.exhaustions` and
  drop; `RetryBudget.tryReserveRetry` refuses → it increments
  `wsgw.relay.retry.budget.drops` and the message is dropped; otherwise sleep
  `relayRetryInterval` and re-send. Defaults: 2 retries, 500ms apart. A dropped
  message is logged at `warn`. The loop runs on the connection's dispatcher
  thread, so it is the head-of-line stall §2.5.2 sizes `relayEnqueueTimeout`
  against. Only an expiry (`HttpTimeoutException`, which includes the
  connect-phase `HttpConnectTimeoutException`) is retried: any other `IOException`
  and an interrupt end the relay at once, reported through the dispatcher's error
  channel; the message is not retried and the retry counters do not move. Any
  answer from the app ends the relay too, a refusal included (see
  `wsgw.relay.failures` below). Disconnect notifications go through the same loop.
- **Relay retry budget** — `[implemented]`. One `RetryBudget` per gateway
  instance, created in `Relays` and shared by all connections; defaults 0.1 and
  30s. It keeps its own counts, apart from the exported meters: attempts
  (`recordAttempt` before every send, retries included) and retries within a
  window of `relayRetryBudgetWindow`, and grants a retry while `retries + 1 <=
  floor((attempts + 1) × relayRetryBudget)`. A window with no retry yet has spent
  nothing, so its first retry is granted without the share check. The window is a
  fixed one: the first `recordAttempt` or `tryReserveRetry` after it expires
  zeroes both counts and starts a new window from that moment (§2.5.2). Work
  arriving at a restart is counted in the new window like any other.
- **`wsgw.relay.latency`** — `[implemented]`. `Relays.createRelayMeters` registers
  a `Timer` per `TimeoutPhase` (`flow=relay`, `site=gw_to_app`, `phase`);
  `Relay.relayToApp` records the time `Request.send` took, on acceptance
  (`phase=response`) and on a timeout expiry (the phase read off the exception
  type). Covered by `RelayIT.deliveredRelaysAreTimed` and
  `ConnectPhaseTimeoutTest`.
- **`wsgw.relay.attempts` / `wsgw.relay.retries` / `wsgw.relay.retry.exhaustions` /
  `wsgw.relay.retry.budget.drops`** — `[implemented]`. Registered in `Relays` with
  `flow=relay`, `site=gw_to_app`. `attempts` is incremented in
  `Relay.relayToApp` before each send; `retries` and `budget.drops` by the
  `RetryBudget` through injected counters; `exhaustions` by `Relay.Retries`.
  Covered by `RelayIT.retriesMaxNTimesAfterTimeout` and
  `RelayIT.retriesWithinBudgetAfterTimeout`.
- **`wsgw.relay.failures`** — `[implemented]`. Registered in `Relays` with
  `flow=relay`, `site=gw_to_app`, one `Counter` per `FailureReason`
  (`reason=4xx|5xx|other|unreachable`). `Relay.relayToApp` reads the status of the
  app's answer: a non-2xx increments the counter for its class, logs an error and
  ends the attempt without a latency sample; an `IOException` other than a timeout
  (a relay that never got an answer) increments `unreachable`. A 2xx other than
  200 logs a warning and is timed. The answer is observed, not acted on: `sent`
  still becomes true on any answer, and nothing is retried on a refusal. Covered
  by `RelayIT.Answers`, except for `reason=unreachable`.
- **Relay timeout header** — `[planned]`. Nothing sets it; `Request.send` adds
  only the client's relayed headers. Header name not decided.

### 5.5 Metric tags and export

`flow` and `site` are applied at meter registration in
`WsConnections.Meters.create` and `ConnectionRequest.Meters.create`. They
replace an earlier single `leg` tag, which named a flow but was applied as if it
named a hop — which is how the registration meters came to be tagged `push`
despite counting establishment failures (§2.2).

`phase` (`connect` | `response`) is a third tag, carried by `wsgw.connect.timeouts`
and `wsgw.relay.latency`. It is the phase of the exchange with the app that a
timeout ended in (`TimeoutPhase`). The JDK reports the phase the exchange was in
when a timer fired, not which of the client's two timers fired, so it is the same
whether `connectTimeout` or the request timeout expired. A reader of one of these
meters that wants the total sums over `phase`.

`reason` (`4xx` | `5xx` | `other` | `unreachable`) is a further tag, carried by
`wsgw.relay.failures` only (`FailureReason`). A status class rather than a code,
so the tag stays bounded.

`Main` passes `Wsgw` an `OpenTelemetryMeterRegistry`, so every meter is exported
together with its tags. Export is a push over OTLP, every 5 seconds by default;
the gateway has no scrape endpoint of its own. It is configured with the standard
`OTEL_*` environment variables (`Otel`, `OtelConfigCheck`): the gateway refuses to
start without an OTLP endpoint and a service name, unless the SDK or the OTLP
metrics exporter is turned off. That registry is write-only, so tests that read
meters back pass `Wsgw` a `SimpleMeterRegistry` instead.

### 5.6 Traceability: contract element → code → status

Each row anchors one §1–§4 contract element to the code that implements it (or
would), so an implementor can jump straight from "what's missing" to the site to
touch.

| Contract element | Code site | Status | Gap |
|---|---|---|---|
| §2.2 `registrationWaitTimeout` (gate budget) | `Timeouts.registrationWaitTimeout()`; value from `Configuration.getRegistrationWaitTimeout()` | `[implemented]` | settable field, default 10s; independent of `sendLockTimeout` |
| §2.2 `wsgw.registration.waits` | `WsConnections.push` (`registrationWaits` counter, `flow=connect`/`site=registration`) | `[implemented]` | |
| §2.2 `wsgw.registration.timeouts` | `WsConnection.waitForSessionRegistrationToComplete` (tombstone via `registrationTooLate`, which runs `onRegistrationTimeout`) + `WsConnection.registerSession` (1013 close on late arrival) + `WsConnections.onRegistrationTimeout` (`registrationTimeouts` counter) | `[implemented]` | |
| §2.1/§2.2 `wsgw.connections` (tag `state`) | `WsConnections.Meters.create` (one `Gauge` per `WsConnection.State`, over the `conns` map); the state itself in `WsConnection.state()`, read from `registeredSession` and `registrationTooLate` | `[implemented]` | derived rather than tallied, so the states cannot drift apart from the registry (§5.1) |
| §2.1 `wsgw.push.duration` (tag `status`) / `wsgw.push.inflight` | `MessageRequest.doFilter` (`Timer` / `DistributionSummary`, both with histogram buckets), around `MessageRequest.handlePush` | `[implemented]` | covered by `PushMetersTest` |
| §2.2 close code 1013 on termination | `WsConnection.registerSession` | `[implemented]` | |
| §2.3.1 signal 410 (connection flagged) | `MessageRequest.doFilter` (`ConnectionGone` → 410) | `[implemented]` | |
| §2.3.1 signal 429 (send-lock timeout) | `MessageRequest.doFilter` (`SendLockWaitTimedOut` → 429) | `[partial]` | no `Retry-After` |
| §2.3.1 signal 503 (send-lock breaker shedding) | `MessageRequest.doFilter` (`RetryAfter` → 503 + `Retry-After`); thrown by `WsConnection.sendMessage` | `[implemented]` | |
| §2.3.2 `sendLockTimeout` (send-desaturation budget) | `Timeouts.sendLockWaitTimeout()`; value from `Configuration.getSendLockTimeout()` | `[implemented]` | settable field, default 10s; the `Timeouts` component still spells it `sendLockWaitTimeout` |
| §2.3.2 metric `wsgw.send_lock.wait` | `WsConnection.sendMessage` (`Timer`, `flow=push`/`site=gw_to_client`); registry from `Wsgw.meterRegistry` | `[implemented]` | |
| §2.3.2 metric `wsgw.send_lock.timeouts` | `WsConnection.sendMessage` → `wsgw.send_lock.timeouts` (`Counter`, same tags) | `[implemented]` | the same `tryLock` failure also increments the per-connection breaker |
| §2.3.2 `sendLockTimeoutCountWindow` / `sendLockTimeoutsPreemptThreshold` / `sendLockTimeoutPreemptHoldDown` | per-connection `CircuitBreaker` from the `Supplier<CircuitBreaker>` built in `Wsgw.getWsConnections`, instantiated in `WsConnections.createWsConnection`; incremented and checked in `WsConnection` | `[implemented]` | breaker state is per connection and dies with it, so it is not exported anywhere (§5.2) |
| §2.4.1 `maxInFlightConnects` + 503 signal | `ConnectionRequest.doFilter` (`inFlights > maxInflightConnections` → 503) | `[implemented]` | |
| §2.4.1 `defaultAdmissionHoldDown` + jittered admission `Retry-After` | `ConnectionRequest.jitteredAdmissionHoldDown` / `connectLatencyTailSeconds`; value from `Configuration.getDefaultAdmissionHoldDown()` (10s) | `[implemented]` | random fraction in `[0.5, 1.0]` of the `ADMISSION_QUANTILE` connect latency, rounded once and floored at 1s; drawn from `ThreadLocalRandom` inline rather than an injected `DoubleSupplier`, since unlike `CircuitBreaker` this is a single call site with no unit-test level (§5.3). The estimate is service time, not queue wait — see §2.4.1 for what that does not cover |
| §2.4.1 `connectFailureCountWindow` / `connectFailurePreemptThreshold` / `connectPreemptHoldDown` | `CircuitBreaker` (windowed count as decision state, separate from the export meters); constructed in `Wsgw` from `Configuration.getConnectFailureCountWindow()` / `getConnectFailurePreemptThreshold()` / `getConnectPreemptHoldDown()`; checked and incremented from `ConnectionRequest.doFilter` and `WsConnections.onRegistrationTimeout` | `[implemented]` | |
| §2.4.1 `Retry-After` = jittered remainder | `CircuitBreaker.jitteredRemaining()`; read by `ConnectionRequest.doFilter` when answering 503 | `[implemented]` | random fraction in `[0.5, 1.0]` of `CircuitBreaker.remaining()`, via an injectable `DoubleSupplier` (mirrors the `Clock` injection already used for the window/hold-down math). Sizes the *breaker's* 503 only — the admission 503 has its own estimate, two rows above |
| §2.4.2 `connectWaitTimeout` + 504 signal | `ConnectionRequest`: `connectWaitTimeout` from `Configuration.getConnectWaitTimeout()` (default 10s); passed as request timeout to `Request.send`; `HttpTimeoutException` → 504 | `[implemented]` | |
| §2.4.2 metric `wsgw.connect.inflight` | `ConnectionRequest` → `Gauge` over `AtomicInteger` (`flow=connect`/`site=gw_to_app`) | `[implemented]` | |
| §2.4.2 metric `wsgw.connect.timeouts` (tag `phase`) | `ConnectionRequest` → one `Counter` per `TimeoutPhase` (otherwise the same tags); incremented on `HttpTimeoutException` | `[implemented]` | also feeds `CircuitBreaker`, the preempt threshold's decision state; covered by `ConnectIT.timeoutsOnAppWith504` and `ConnectPhaseTimeoutTest` |
| §2.4.2 metric `wsgw.connect.latency` | `ConnectionRequest.doFilter` → `Timer` (same tags); recorded around `registerWithApp` on both the success and the `HttpTimeoutException` path | `[implemented]` | each sample is also recorded in a private `Timer` with `publishPercentiles(ADMISSION_QUANTILE)`, which the admission `Retry-After` reads, so the estimate does not depend on the export registry (§5.3) |
| §2.5.1 `appwardDispatcherQueueSize` | `Configuration` (`WSGW_APPWARD_DISPATCHER_QUEUE_SIZE`, 1024) → `Dispatcher` queue | `[implemented]` | |
| §2.5.1 metric connections by relay buffer fill | `Relays.createMeters` → four `wsgw.relay.buffer.connections` `Gauge`s (`flow=relay`/`site=client_to_gw`/`fill=empty\|low\|high\|full`), each over `Relay::queueSize` | `[implemented]` | covered by `RelayIT.assertBandsEventually` |
| §2.5.1 relay enqueue timeout, stop-reading and drop | `Dispatcher.accept` (`queue.offer` with the timeout, result as `EnqueueStatus`); value from `Configuration.getRelayEnqueueTimeout()` | `[implemented]` | settable field, default 40s (covers the 31s worst-case stall at default retry knobs, §2.5.2) |
| §2.5.1 metrics `wsgw.relay.enqueue.wait` / `wsgw.relay.enqueue.drops` | `Relays.createMeters` → `Timer` / `Counter` (`flow=relay`/`site=client_to_gw`); recorded in `Relay.dispatcherAccept` | `[implemented]` | covered by `RelayIT.dropsFramesOnRelayEnqueueTimeout` |
| §2.5.2 `relayResponseTimeout` | `Configuration.getRelayResponseTimeout()` → `Relays` → `Relay.relayToApp` → `Request.send` (`HttpRequest` timeout) | `[implemented]` | settable field, default 10s; expiry is an event the retry decision hangs off |
| §2.5.2 `maxRelayRetries` / `relayRetryInterval`, retry-then-drop | `Relay.relayToApp` (loop) and `Relay.Retries.tryReserveRetry`; values from `Configuration.getMaxRelayRetries()` / `getRelayRetryInterval()` | `[implemented]` | settable fields, defaults 2 and 500ms; only a timeout expiry is retried, connect-phase expiries included; other `IOException`s (refused, reset) drop the message without retry; relies on the app tolerating duplicates (§2.5.2); covered by `RelayIT.retriesMaxNTimesAfterTimeout` and `ConnectPhaseTimeoutTest.relayRetriesConnectPhaseExpiry` |
| §2.5.2 metric `wsgw.relay.latency` (tag `phase`) | `Relays.createRelayMeters` → one `Timer` per `TimeoutPhase` (`flow=relay`/`site=gw_to_app`); recorded in `Relay.relayToApp` | `[implemented]` | covered by `RelayIT.deliveredRelaysAreTimed` and `ConnectPhaseTimeoutTest` |
| §2.5.2 metric `wsgw.relay.attempts` | `Relays.createRelayMeters` → `Counter` (`flow=relay`/`site=gw_to_app`); incremented in `Relay.relayToApp` before each send | `[implemented]` | covered by `RelayIT.retriesMaxNTimesAfterTimeout` |
| §2.5.2 metric `wsgw.relay.failures` (tag `reason`) | `Relays.createRelayMeters` → `Counter` per `FailureReason` (`flow=relay`/`site=gw_to_app`/`reason=4xx\|5xx\|other\|unreachable`); incremented in `Relay.relayToApp` | `[implemented]` | covered by `RelayIT.Answers`, except for `reason=unreachable`. Observed only: a refusal is not retried, and its `Retry-After` is not read |
| §2.5.2 metrics `wsgw.relay.retries` / `wsgw.relay.retry.exhaustions` / `wsgw.relay.retry.budget.drops` | `Relays.createRelayMeters` / `Relays.RetryBudgetDropCountIncrementor` → three `Counter`s (`flow=relay`/`site=gw_to_app`); incremented in `RetryBudget.tryReserveRetry` and `Relay.Retries.tryReserveRetry` | `[implemented]` | covered by `RelayIT.retriesMaxNTimesAfterTimeout` and `RelayIT.retriesWithinBudgetAfterTimeout` |
| §2.5.2 `relayRetryBudget` / `relayRetryBudgetWindow` | `RetryBudget`, created in `Relays.createRetryBudget`; values from `Configuration.getRelayRetryBudget()` / `getRelayRetryBudgetWindow()` | `[implemented]` | settable fields, defaults 0.1 and 30s; per gateway instance, no coordination between instances. The budget is cold at every window restart, so only the first-retry allowance applies until attempts accumulate; covered by `RetryBudgetTest` and `RelayIT.retriesWithinBudgetAfterTimeout` |
| §2.5.2 relay timeout header | — | `[planned]` | header name not decided; needs `Request.send` to take the per-attempt timeout |
| §1 uniform `Retry-After` on 429/503 | — | `[planned]` | |
