# The default relay buffer size dropped from 1024 to 20

Found on 2026-12-20, while bringing the docs in line with the code. Present since `66637fc` (2026-10-16). Open: needs a
decision on which default is right.

## The problem
`appwardDispatcherQueueSize` limits how many client frames the gateway buffers per connection while the app is busy
([backpressure.md](../backpressure.md) §2.5.1). Unless `WSGW_APPWARD_DISPATCHER_QUEUE_SIZE` is set, a running gateway
now buffers 20 frames per connection. Until `66637fc` it buffered 1024.

## Cause
There used to be two defaults:

| Default | Value | Used by |
|---|---|---|
| In `Configuration.fromEnv()` | 1024 | the running gateway |
| Of the field in `Configuration` | 20 | `new Configuration()`, so only tests |

`66637fc` ("Complete `Configuration.fromEnv()`") made `fromEnv()` use the field's default for every optional setting.
This was the only setting where the two differed, so it was the only one whose value changed.

## Was it intended?
Probably not, but nothing settles it:
- The commit message doesn't mention a new default.
- The same commit renamed the variable in the README's table and left 1024 next to it.
- On the other hand, the difference was known: `backpressure.md` had noted since `290feca` (2026-10-04) that the two
  defaults differ.

## Impact
- When the app is slow, the gateway stops reading from a client after 20 waiting frames instead of 1024. At one frame
  per second, that is after about 20 seconds. A single message that times out on every attempt can hold up its
  connection for 31 seconds with the default settings.
- Frames are still not lost until one has waited 40 seconds for space (`relayEnqueueTimeout`). With a smaller buffer,
  that point is reached sooner.
- The `low` and `high` bands of `wsgw.relay.buffer.connections` now meet at 10 frames instead of 512, so values from
  before and after the change can't be compared.
- In favor of 20: the memory that a slow app can tie up per connection is about 50 times smaller.
- The e2e deployment doesn't set the variable, so it runs with 20 too.

## Options
1. **Go back to 1024 (recommended).** Set it as the field's default, so that there is still only one. It was the
   gateway's default from the start, and no reason for changing it is recorded.
2. **Keep 20**, and record why in `backpressure.md`. The docs already give 20 as the default.

No measurement backs either value yet.

## Done when
- The default is decided, and set only in the field.
- A test checks what `Configuration.fromEnv()` returns when the variable is not set. `ConfigurationServerPortTest` does
  this for the port.
- The README's table and `backpressure.md` (§5.4 and §5.6) give the same value.
