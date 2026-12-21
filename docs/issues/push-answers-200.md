# The gateway answers a successful push with 200, the Go gateway with 204

Found on 2026-12-21, while porting the backpressure handling to the Go gateway (`pdkovacs/wsgw`,
`doc/issues/port-backpressure-from-jakarta.md`, decision 2). Open: decided, not done.

## The problem
`POST /message/{connectionId}` answers **200** with an empty body when the push is delivered: `MessageRequest` sets no
status, so Tomcat's default goes out. The Go gateway answers **204**, and the Go e2e app accepts nothing else
(`test/e2e/app/internal/services/messaging.go` in `pdkovacs/wsgw`). In the cross test (the Go e2e app with this gateway),
every push would count as failed.

The README doesn't say what a successful push answers.

## Decision
**204**, as in Go: there is nothing to return. The Go gateway's `POST /disconnect/{id}` answers 204 too, for the same
reason; this gateway answers 200 there as well (`DisconnectRequest`).

## Suggested fix
- `MessageRequest.handlePush`: `res.setStatus(SC_NO_CONTENT)` once `messagePusher.push` returns.
- `DisconnectRequest.doFilter`: the same, once `closeSession` returns, also for an unknown connection.
- Tests that expect 200: `MessageIT` (line 127, and `WsTestClient.postFromApp`'s callers), `DisconnectIT` (line 106),
  `PushMetersTest` (the `status` tag of `wsgw.push.duration`).
- README: the success status of both endpoints.
- The Java e2e apps don't look at the success status, only at 404 and 410, so they need no change.
