# e2e-app: stopping while a bulk send is running

Draft, 2026-12-19, as of commit `5eb2c9d` plus the uncommitted `MessageSender` changes
(`fanOut` renamed to `fanOutExecutor`). **No code was changed.** Line numbers are those of that
working tree. Tomcat and JDK behaviour below was read from the sources of Tomcat 11.0.22 and
JDK 25.0.5.

Wait for step 3 of [the HTTP/1.1 plan](e2e-http1-vs-http2-plan.md) before designing this: that
step replaces the shared 4-thread pool this draft is about (see section 4).

## 1. What happens today

The question was whether the uninterruptible `CompletableFuture.allOf(...).join()` in
`MessageSender.sendToRecipients` (`MessageSender.java:104`) defeats graceful shutdown. It
doesn't, because nothing in e2e-app interrupts anything:

- `App.stop()` runs from a JVM shutdown hook (`Main.java:23`), so on SIGTERM.
- `tomcat.stop()` pauses the connectors (no new requests), then stops the engine.
  `StandardWrapper.unload` polls up to `unloadDelay` (2 s by default) for servlet calls still
  running, then carries on anyway.
- The connector then stops its executor. `AbstractEndpoint.shutdownExecutor()` calls
  `shutdownNow()` only on a `ThreadPoolExecutor`. e2e-app sets `useVirtualThreads`
  (`EmbeddedTomcat.java:22`), so the executor is a `VirtualThreadExecutor`. It doesn't track
  its threads, and its `shutdownNow()` is just `shutdown()`. **The request thread is never
  interrupted.**
- The request thread (in `BulkMessagesServlet`) keeps waiting in `join()` for the current
  message's sends.
- `App.stop()` then calls `messageSender.close()`, which is `ExecutorService.close()`:
  `shutdown()`, then wait for termination. `shutdown()` still runs the sends already queued.
  `close()` only switches to `shutdownNow()` if the thread calling it is interrupted, and the
  shutdown hook thread isn't.
- Once `shutdown()` has run, the request thread's next `runAsync` (the next message in
  `sendAll`) throws `RejectedExecutionException`. `BulkMessagesServlet.java:51` logs it at
  ERROR and sets a 500 status on a response that has most likely lost its client by then.

So stopping only drains, and nothing forces an end. The stop takes as long as the sends still
queued in `fanOutExecutor` at that moment: about ⌈queued recipients / 4⌉ × connections per
user × `REQUEST_TIMEOUT` (10 s, `WsgwClient.java:27`) at worst. Messages after the current
one are not sent. The `InterruptedException` branch in `sendToUserDevices`
(`MessageSender.java:120`) can't be reached.

No `terminationGracePeriodSeconds` is set under `e2e/`, so in Kubernetes the default of 30 s
applies, followed by SIGKILL.

## 2. Two traps for any fix

- **`shutdownNow()` leaves `CompletableFuture`s that never complete.** `runAsync` queues a
  `CompletableFuture.AsyncRun`, and only its `run()` completes the future it returned
  (`CompletableFuture.java:1819-1830`). `shutdownNow()` removes queued tasks without running
  them, so those futures never complete, and a `join()` waiting on them never returns.
  Cancelling the `AsyncRun` objects that `shutdownNow()` returns doesn't help: that cancels
  the task, not the future.
- **`Future.get()` doesn't wait for a cancelled task to stop.** After `cancel(true)`, a
  `FutureTask` from `submit` throws `CancellationException` from `get()` straight away, even
  if its thread is still in the middle of the HTTP call. "Cancel, then wait until the tasks
  have actually stopped" needs something else that does the waiting.

What an interrupt does reach: `HttpClient.send` cancels its exchange when interrupted, then
rethrows (`HttpClientImpl.java:903-907`). So interrupting a fan-out thread does stop its push.

## 3. Options

**A. Force the stop after a grace period, in `MessageSender.close()`.**

- `shutdown()`, then `awaitTermination(grace)`, then `shutdownNow()`, which interrupts the
  running sends.
- Using the shared executor is fine here, because the whole app is stopping.
- Because of the first trap, the queued tasks that `shutdownNow()` returns must have their
  futures completed somehow, or the request thread hangs in `join()`. With `runAsync`, that
  means keeping the futures yourself and calling `completeExceptionally` on them.
- This is the option that addresses what actually happens in section 1.

**B. Cancel-then-wait per request, when the request thread is interrupted.**

- On `InterruptedException`, cancel this message's sends, wait for them to stop, and set the
  interrupt flag again.
- This only matters if something interrupts request threads. With `useVirtualThreads`,
  nothing does today. It would start to matter if the connector ran on platform threads, since
  Tomcat then calls `shutdownNow()` on its pool.
- On the shared fixed pool, the second trap makes this awkward: the waiting needs per-message
  bookkeeping that also copes with tasks cancelled before they started.
- With a per-message executor, B comes for free:
  `try (var exec = Executors.newVirtualThreadPerTaskExecutor()) { ... }`.
  `ExecutorService.close()` already does interrupt, then `shutdownNow()`, then wait, then set
  the flag again (`ExecutorService.java:388-407`).

## 4. How step 3 of the HTTP/1.1 plan changes this

Updated 2026-12-19, after step 3 was implemented. `fanOutExecutor` is still one executor shared by the whole
app, but it now starts every send at once on a virtual thread of its own. The limit is a semaphore per message,
which each send acquires first (`MessageSender.sendOnceSlotIsFree`). The `join()` is unchanged.

- **Stopping still only drains** (section 1): `close()` waits for the sends already started, which now include
  those waiting for a slot. The limit being per message, the worst case is about ⌈recipients of the largest
  message / limit⌉ × connections per user × `REQUEST_TIMEOUT`, rather than all queued recipients / 4.
- **A keeps its target**, the shared executor, and its first trap is gone: nothing is queued in the executor, so
  `shutdownNow()` has no tasks to drop. It interrupts every send, including those waiting for a slot
  (`acquire()` is interruptible), and every future completes, so the `join()` returns.
- **B doesn't come for free**: that would take an executor per message. On the shared one, it needs per-message
  bookkeeping for cancelling a message's sends and waiting for them, and the second trap still applies.

## 5. Open questions

- Should `sendAll` stop between messages on its own when the sender is stopping, instead of
  ending with a `RejectedExecutionException` logged as an ERROR plus a 500?
- How long a grace period for A? It has to fit inside the 30 s default together with Tomcat's
  own 2 s.
- Does an e2e run ever stop e2e-app mid-send in practice, or only on a redeploy? That decides
  whether this is worth more than a log message.
