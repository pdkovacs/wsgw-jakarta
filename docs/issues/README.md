# Issues: known bugs

In order of priority.

1. [The admission 503's `Retry-After` ignores the measured connect latency](fixed/admission-retry-after-ignores-latency.md).
   Fixed.
2. [The default relay buffer size dropped from 1024 to 20](fixed/relay-buffer-default-dropped-to-20.md). Fixed: back to 1024.
3. [The gateway keeps running when it can't open its port](gateway-runs-without-its-port.md). Open; the fix is clear.
4. [The gateway warns about every disconnect notification of the e2e app](relay-warns-about-204.md). Open; needs a decision.
