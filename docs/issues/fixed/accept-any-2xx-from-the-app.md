# Accept any 2xx from the app

Found on 2026-12-21, while porting the backpressure handling to the Go gateway (`pdkovacs/wsgw`,
`doc/issues/port-backpressure-from-jakarta.md`, decision 1). Fixed. Settles
[the warnings about 204](relay-warns-about-204.md), with the option recommended there.

## The problem
Each gateway expects its own success status from the app, and each e2e app answers what its own gateway expects:

| Request from the gateway | This gateway | The Go gateway, before | Go, now |
|---|---|---|---|
| `GET /ws/connect/{connectionId}` | 204 only; anything else but 401 is a 502 | 200 only | any 2xx |
| `POST /ws/message/{connectionId}` | any 2xx, with a warning if not 200 | 200 only | any 2xx |
| `POST /ws/disconnected/{connectionId}` | any 2xx, with a warning if not 200 | 200 only | any 2xx |

So in the cross test (the Go e2e app with this gateway), the Go app's 200 to the connect is refused with 502, and every
connection fails. The comment next to the check in `ConnectionRequest` ("parity with Go wsgw") was never true of the
status itself.

## Decision
Any 2xx is a success, on all three requests, in both gateways. The Go gateway does so since `5c5b88c` there.

## Fix
- `ConnectionRequest.doFilter`: accept `appStatus` in `200..299` instead of `SC_NO_CONTENT` only, and correct the
  comment.
- `Relay`: drop `EXPECTED_STATUS` and the warning (see [the warnings about 204](relay-warns-about-204.md)).
- README, "Expected from the backend": "any 2xx" on all three rows, and in the diagram. `docs/backpressure.md` likewise,
  in §2.4.1, §2.4.2 (diagram), §2.5.2 and §5.3.
- Tests: a connect accepted with 200 (`ConnectIT`), through a new `connectResponseStatus` of the fake app. `RelayIT`
  already has a test that a 204 counts as a delivery.
