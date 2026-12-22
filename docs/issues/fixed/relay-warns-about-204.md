# The gateway warns about every disconnect notification of the e2e app

Found on 2026-12-20 in the gateway's log, after the load tests. Fixed with
[accept any 2xx from the app](accept-any-2xx-from-the-app.md), the recommended option below.

## The problem
After each load test, the gateway logs one warning per user:

```
WARN  app accepted relayed request with unexpected status (expected 200)   status=204  path=/ws/disconnected
```

## Cause
The contract in the [README](../../../README.md#expected-from-the-backend) asks the backend for different statuses:

| Request from the gateway | Success, by the contract | Our e2e app answers |
|---|---|---|
| `GET /ws/connect/{connectionId}` | 204 | 204 |
| `POST /ws/message/{connectionId}` | 200 | **204** |
| `POST /ws/disconnected/{connectionId}` | 200 | **204** |

`Relay` accepts any 2xx as a success, but logs a warning if it isn't 200 (`EXPECTED_STATUS`, since `6e9260a`). The e2e
app sends 204 in `WsDisconnectServlet` and `WsMessageServlet`. The load test sends no messages from the clients, so only
the disconnect notifications show up.

## Impact
- None on delivery: the notification counts as a success, is timed, and isn't retried.
- The warnings hide real ones. A backend that answers client messages with 204 gets one for every message.

## Options
- **Accept 200 and 204 alike (recommended).** 204 is the natural answer when there is nothing to return, and the contract
  already asks for it on connect. That the two differ is easy to miss: our own app got it wrong. Change the README to "any
  2xx", and drop the warning and `EXPECTED_STATUS`. `RelayIT` already has a test that a 204 counts as a delivery.
- **Make the e2e app answer 200.** It then follows the contract as it is, but other backends can fall into the same trap.
