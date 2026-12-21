# Issues: known bugs

In order of priority.

1. [The admission 503's `Retry-After` ignores the measured connect latency](fixed/admission-retry-after-ignores-latency.md).
   Fixed.
2. [The default relay buffer size dropped from 1024 to 20](fixed/relay-buffer-default-dropped-to-20.md). Fixed: back to 1024.
3. [The gateway keeps running when it can't open its port](fixed/gateway-runs-without-its-port.md). Fixed.
4. [The gateway warns about every disconnect notification of the e2e app](relay-warns-about-204.md). Open; decided in 5.
5. [Accept any 2xx from the app](accept-any-2xx-from-the-app.md). Open: decided, not done. Needed for the cross test
   with the Go gateway's e2e app.
6. [The gateway answers a successful push with 200, the Go gateway with 204](push-answers-200.md). Open: decided, not
   done. Needed for the cross test with the Go gateway's e2e app.
