# Changelog

## 1.1.6 - 2026-12-26

- Restrict WireGuard to UDP port 2408 only; fallback ports 500, 1701, and
  4500 are no longer attempted.
- Split GitHub Actions into CI (tests, lint, and debug build) and tag-driven
  CD (build, sign, and attach the APK and `SHA256SUMS` to a draft release).
- Remove the automatic changelog generator and CI changelog commits.

## 1.1.5 - 2026-12-26

- Serialize transport transitions with a session epoch so switching protocol
  during a reconnect cannot close the tunnel or leak a native handle.
- Parse the MASQUE private key in memory instead of writing plaintext PEM files
  to cache, remove stale legacy key files, and make native stop release its
  handle.
- Remove the unused MASQUE pin override path that could abort on malformed
  input and lacked hostname verification.
- Merge WARP identity updates atomically by revision so stale account status
  responses cannot revert WARP+ licenses or MASQUE enrollment.
- Fail WARP API, endpoint DNS, and update checks when no underlying network is
  available instead of silently routing through the tunnel.
- Add state-machine, identity-merge, and routing tests; enable R8 and resource
  shrinking (unsigned release APK 67.0 MB -> 13.0 MB).
- Add GitHub Actions CI that builds release APK artifacts, optionally signs
  them when signing secrets are configured, and maintains an auto-generated
  changelog.

## 1.1.4 - 2026-12-13

- Move DNS settings from a dialog to a full page. A summary card follows the
  edited selection, the four presets became described cards, and the address
  list is monospaced with inline validation. The dialog had to scroll, shrank
  under the keyboard, and left no room for the Private DNS warning.
- Move update checking into a bottom sheet shaped like the WARP+ license sheet.
  Release notes are rendered as headings, bullets, bold spans, and code blocks
  instead of eight lines of raw Markdown.
- Share one settings-page header between split tunnel, DNS, and the update
  surface, so every sub-page has the same back arrow, title, and text action.
- 86 Kotlin tests, `lintDebug`, and `assembleRelease` pass. Emulator: the new
  DNS page renders, preset selection updates the summary, saving persists
  AdGuard, back discards changes, and the update sheet opens over settings.

## 1.1.3 - 2026-12-13

- Pad WireGuard transport packets to a 16-byte multiple, capped at the 1280
  byte tunnel MTU. The spec requires it, the official Rust implementation does
  it, and full-size packets are unchanged because 1280 is already a multiple.
- Give boringtun the source address of each datagram. Under a handshake flood
  it can now answer with a cookie instead of dropping the handshake, and an
  authenticated packet from a new address can move the peer endpoint as
  WireGuard's roaming rules allow. Handshake replies and cookies go back to the
  datagram's source; keepalives and data go to the current endpoint.

## 1.1.2 - 2026-12-12

- Pin both ends of the Beranda status wave while its middle travels. Moving
  the whole path made the left edge bob and read as the line sliding sideways.

## 1.1.1 - 2026-12-12

- Animate the status wave on Beranda: a slow drift while connected and a faster
  one while connecting. It stays static when the system reports animations
  off.
- Combine the download and upload counters into one Data tile on Beranda. Long
  values such as `1.1 GB` were truncated in the three-column layout; Sesi
  still shows both directions.

## 1.1.0 - 2026-12-12

- Replace the paper/passport interface with the Material 3 Expressive
  direction chosen for Lintas. One shell now holds all four pages: tonal
  surfaces, large type, a short navigation bar, pill actions, and the green
  stamp colour as the primary. The passport metaphors and page numbering are
  gone; UI copy stays Indonesian.
- Beranda: one status block, live duration/upload/download tiles, a transport
  control that distinguishes the preferred protocol from the active session,
  the resolved route, and a pinned action. Disconnecting asks for confirmation
  in a Material bottom sheet.
- Rute: status chip, a three-stop path (device, Cloudflare, internet), the
  endpoint and WARP address, resolver and Private DNS rows, and the DNS probe.
- Sesi: live duration, download/upload/speed/packet tiles, and checks for the
  TUN interface, the Rust core, and the active transport.
- Pengaturan: WARP identity and registration, WARP+, transport, split tunnel,
  DNS, cache, diagnostics, update, and version.
- The DNS, update, WARP+, disconnect, and split-tunnel surfaces now use the
  same theme. The old `Theme.kt`, `LintasApp.kt`, and the debug preview
  activity are removed.
- 80 Kotlin tests, `lintDebug`, and `assembleRelease` pass. Emulator: WARP
  registration, WireGuard and MASQUE connect and disconnect, the disconnect sheet, DNS and
  update dialogs, split tunnel, and dark mode.

## 1.0.35 - 2026-12-11

- Stop parking the MASQUE transport thread in `recv` when the DATAGRAM send
  queue is full. While the queue was full the TUN stayed readable, so the loop
  called a blocking `recv` to serve ACKs; on a path that stopped answering
  there was no ACK to wake it, so keepalive, liveness, and `stop` could not
  run, and `NativeCore.stop()` joined a thread that never returned. The TUN is
  now removed from the poll interest set until the queue drains past a
  low-water mark, so the loop sleeps on ACKs and timers and the kernel queue
  back-pressures the app.
- Make the TUN and tunnel sockets non-blocking and remove the `poll()` check
  before every packet. A batch now ends on EAGAIN, which saves two syscalls per
  packet and means no `read`/`write`/`send` can park the only thread that runs
  the transport timers.
- Add a 15 s WireGuard handshake watchdog. boringtun keeps retrying for 90 s
  after `KEEPALIVE_TIMEOUT + REKEY_TIMEOUT`, then Lintas added another 30 s of
  recovery, so a dead path showed "connected" with no traffic for over two
  minutes. An initiation that goes unanswered for 15 s now hands the path back
  to the service.
- Count packets that were dropped instead of pretending they arrived:
  `rx_bytes` is added only after a successful TUN write, and `STATS` now carries
  `udpErr`, `txInvalid`, and `rxInvalid`.
- Fix the IPv4 header checksum for packets with IP options: the checksum was
  computed over the first 20 bytes even when IHL was larger, so the receiver
  dropped them.
- Drain CONNECT-IP capsules from the H3 request stream instead of leaving them
  buffered and consuming connection-level flow control.
- Allow 31 s for a MASQUE handshake in the service. The native side allows 15 s
  for QUIC and 15 s for CONNECT, but the service tore the attempt down at 15 s,
  which could churn on a slow link.
- Expire resolved endpoint addresses after 10 minutes. A long-lived service
  otherwise kept dialing an address from before a DNS or anycast change.
- Remove the unused `packet_loop` and `NativeCore.start` spike.
- 35 Rust tests and 80 Kotlin tests pass; `lintDebug` is clean and
  `assembleRelease` builds. MASQUE connected and the service stopped in 0.3 s
  on the emulator, with `udpErr=0` and `rxInvalid=0`. WireGuard could not be
  exercised because the emulator's WARP UDP path did not answer on any of the
  four ports.

## 1.0.34 - 2026-12-08

- Compile with the Android 17 SDK: `compileSdk` 37.1, `targetSdk` 37, build
  tools 37.0.0. The Compose 1.13 libraries are built against 37.1, so
  `compileSdkMinor = 1` is required; without it the AAR metadata check fails
  and suggests 37.2 as if it were the minimum.
- Move to AGP 9.4.1 and Gradle 9.8.1. AGP 9 has built-in Kotlin, so the
  `org.jetbrains.kotlin.android` plugin is gone and `kotlinOptions` became
  `kotlin.compilerOptions`. 9.4.1 and 9.8.1 are the newest versions Kotlin 2.5.0
  is documented as fully supporting; AGP 9.5 requires Gradle 9.6 or newer,
  which is fine, but KGP 2.5.0 lists AGP support only up to 9.4.1.
- Kotlin 2.1.21 to 2.5.0.
- BouncyCastle 1.80 to 1.87. 1.80 is inside the affected range of
  CVE-2026-8763 (critical) and CVE-2026-13506 (high); both are fixed in 1.85.
  The 1.85+ jars each ship `META-INF/LICENSE.md`, `NOTICE.md` and HTML copies,
  which collide at merge, so packaging excludes them.
- OkHttp 4.12.0 to 5.5.1. No source changes: the `Dns` override still
  compiles, and `body` stays nullable.
- AndroidX: core-ktx 1.19.1, activity-compose 1.13.0, lifecycle 2.11.1,
  Compose BOM 2026.12.00 (Compose UI 1.13.1, Material3 1.5.0),
  kotlinx-coroutines 1.11.0.
- `jni` 0.21 to 0.22. This is a breaking release: `JNIEnv` became
  `EnvUnowned` for native method arguments, and the env-dependent array and
  string accessors moved onto the reference types. The seven JNI entry points
  now open the frame with `with_env` and resolve through
  `ThrowRuntimeExAndDefault`; `jboolean` maps to a real `bool`. The exported
  symbol names are unchanged, so `NativeCore.java` needed no edits.
- Rust: anyhow 1.0.105, cc 1.13.0, memchr 2.8.4. `libc` stays at 0.2.189
  because `clang-sys` (through `boring-sys`) caps it below 0.2.190.
- Verified on the emulator: MASQUE handshake, ping 0% loss, and a WireGuard
  handshake, both on the new JNI bindings. 30 Rust tests, 79 Kotlin tests, lint
  clean.

## 1.0.33 - 2026-12-08

- Verify the MASQUE endpoint inside the TLS handshake instead of after it. A
  quiche/boring verify callback now checks the pinned key while the handshake
  runs, so a wrong key fails the connection before any application data is
  queued; previously the handshake completed first and was rejected afterwards.
- Pin three keys instead of one. The same gateways serve more than one key, so a
  single pin would reject legitimate connections when Cloudflare rotates one.
  The first pin is the key the live endpoint presents; the set is cross-checked
  against the pins Aether ships.
- Raise `max_idle_timeout` from 30 s to 120 s, so a quiet tunnel is not torn
  down and rebuilt after a pause.
- Raise the DATAGRAM send queue from 64 to 1024 frames. This mirrors what Aether
  effectively runs: it passes 65 536 to quiche, but its internal channel is
  capped by `sysprofile::channel_capacity()` at 128, 512 or 1024 depending on
  the machine, so 1024 is the deepest value it actually reaches.
- Measured on the emulator, same session, ping through the tunnel: 64 frames
  gave 4/55/114 ms (min/avg/max), 1024 gave 8/26–42/94–116 ms, and 65 536 gave
  43/2086/4128 ms. With a 60 MB download running at 1024, ping stayed at
  5–126 ms with `dropped=0`, `deferred=0`. One early 1024 sample read 1376 ms
  average; that was a transient right after the handshake and is not the steady
  state.
- Pinning now needs a direct `boring` dependency, since quiche does not
  re-export it and the callback carries its types. `pem` and `x509-parser` are
  no longer used and were dropped.
- Verified both directions: a correct pin connects and carries traffic, a wrong
  pin logs `pinned key mismatch` and fails the handshake. 30 Rust tests.

## 1.0.31 - 2026-12-07

- Authenticate the MASQUE endpoint. The client had `verify_peer(false)`, the
  same setting quiche's example ships with a warning not to use in production,
  and the "pin" beside it could never match: the WARP registration returns
  WireGuard's 32-byte public key in `public_key`, while the check compared it
  against a certificate's SubjectPublicKeyInfo. Nothing was verified at all,
  which would let anyone able to intercept UDP/443 impersonate the endpoint.
- The endpoint certificate is Cloudflare **self-signed**, so CA validation can
  never succeed and pinning is the correct scheme. The client now pins the
  SPKI SHA-256 and refuses the tunnel on any mismatch.
- Fixed the SNI at the same time: it sent
  `consumer-masque.cloudflareclient.com` while the certificate is issued for
  `masque.cloudflareclient.com`. Pinning a key under a name the certificate was
  not issued for would protect the wrong key.
- Verified both ways on the emulator: the real certificate connects and carries
  traffic (3/3 pings), and a deliberately wrong pin is rejected with the
  endpoint's actual digest in the log.
- `none` can be passed as the pin to fall back to platform CA verification, and
  the Android root store directories are loaded for that path (OpenSSL's
  defaults point at `/etc/ssl/certs`, which does not exist on Android).

## 1.0.30 - 2026-12-07

- Go back to CUBIC, the congestion control 1.0.25 ran and the last version
  reported as smooth. BBR2 is still an experimental path inside quiche, and the
  upload problem turned out to be the loss *threshold* rather than the
  algorithm: with the threshold widened, CUBIC reaches the same figures. The
  relaxed loss threshold from 1.0.29 stays, and so do the pacing and socket
  handling.
- Stop parsing every packet for DNS on the MASQUE path. Since 1.0.26 both
  directions took the cache mutex and ran a DNS parse on the transport thread
  for every packet, where WireGuard has always had a cheap guard. A bulk
  transfer now pays a port comparison instead.
- Measured against a 1.0.25 build from its tag, same emulator, alternating:

  | Path | 1.0.25 | 1.0.30 |
  |---|---|---|
  | Clean, download 12 MB | 207–394 Mbps | 275–334 Mbps |
  | Clean, upload 8 MB | 9 Mbps | 20 Mbps |
  | 150 ms ± 20 ms, download | 87–126 Mbps | 92–104 Mbps |
  | 150 ms ± 20 ms, upload | 3 Mbps | 3 Mbps |

- Honest limit: uploads on the emulated jitter path stayed at 3 Mbps, and
  WireGuard measured 2–3 Mbps on that same path, so the emulator caps uploads
  there regardless of transport. The jitter benefit claimed in 1.0.29 could not
  be demonstrated here and still needs confirmation on a real cellular network.

## 1.0.29 - 2026-12-07

- Fix slow MASQUE uploads on cellular networks. With a mobile-like path in the
  emulator (20 Mbps, 150 ms RTT, ±20 ms jitter, no loss), a 12 MB upload ran at
  1 Mbps and now runs at 4–13 Mbps; WireGuard on the same path does 19 Mbps.
- The cause is jitter, not loss. quiche's default loss threshold is 9/8 RTT, so
  on a 150 ms path a packet that arrives more than about 19 ms late is declared
  lost. Jitter of ±20 ms crosses that line almost every round: the window was
  cut and data that had already arrived was sent again. With identical delay,
  removing only the jitter dropped detected losses from 1 115 to 5 and raised
  throughput from 2–4 Mbps to 9 Mbps.
- `set_enable_relaxed_loss_threshold(true)` widens the threshold by 1/8 RTT.
  Detected losses fell to 97–421 and the window grew from 37 KB to 765 KB.
  WireGuard has no outer loss detection, which is why it was never affected.
- Ruled out along the way, each measured: CUBIC instead of BBR2 (still 4 Mbps),
  a 1000-frame DATAGRAM queue (worse, 0 Mbps), and disabling pacing (8 Mbps,
  unchanged).

## 1.0.28 - 2026-12-07

- Stop idling while the DATAGRAM queue is full on an upload. The loop used to
  sleep for up to 2 ms per blocked packet, and a 40 MB upload logged 8 191
  deferrals: about 16 of its 20 seconds were spent waiting while the ACKs that
  would drain the queue sat unread in the socket buffer. The loop now serves the
  socket in that state instead. Deferrals on the same upload fell to 1 284.
- This did not change upload throughput on the emulator, and that is expected:
  the emulator caps uploads at roughly 16–24 Mbps on every path, WireGuard
  included, so it cannot be used to compare the transports.
- The reported gap ("MASQUE upload far below WireGuard") could not be
  reproduced: on a clean path both measured 16–24 Mbps, and with 1% loss and
  60 ms of added delay both fell to about 1 Mbps, which comes from TCP inside
  the tunnel rather than from either transport. A temporary probe showed the
  pacer never held a packet (`gap=None`), the window stayed healthy at 51–62 KB,
  and the queue stayed shallow during an upload. Confirming the cause needs
  `STATS` lines from the phone while the slow upload is happening.

## 1.0.27 - 2026-12-06

- Switch the MASQUE congestion control from CUBIC to BBR2, and make the loop
  honour quiche's pacing schedule. MASQUE carries every flow the phone has over
  one QUIC connection, so with CUBIC a single random packet loss cut the shared
  window and slowed everything at once. Loss inside the tunnel is absorbed by
  the inner TCP; loss outside it hit that one window. BBR2 follows bandwidth and
  RTT instead of loss.
- Measured on the emulator against 1.0.26, with an 80 MB download running and 25
  interactive 15 KB requests: p90 wait fell from 1448–2655 ms to 487–685 ms and
  the worst case from 6150–7471 ms to 779–1151 ms. That tail is what felt like
  "some images take seconds while others load at once". Throughput was
  unchanged (13–15 vs 8–12 in the same helper) and idle CPU stayed at 2% of one
  core, so pacing did not turn into spinning.
- Round poll timeouts up instead of truncating them. A 0.7 ms wait became a zero
  timeout, so a paced loop would have spun at full speed rather than sleeping.
- A change that capped the DATAGRAM queue at one congestion window was measured
  and reverted: stopping the TUN read at one window made BBR2 treat every round
  as app-limited, its bandwidth estimate never grew, the window stuck at the
  10-packet initial value, and first-byte latency rose to 4.6–8.9 s. The queue
  stays at 64 frames. Recorded in the design doc so it is not retried.

## 1.0.26 - 2026-12-06

- Add a DNS cache inside the tunnel, off by default, with a switch on the
  Dokumen page. Android's own resolver cache sits in front of the app and
  expires on the same TTL, so a passive cache would almost never answer
  anything; this one is warm. It learns every answer that passes, answers a
  repeat lookup while the entry is fresh, and re-resolves a name shortly before
  its TTL runs out, so the next lookup is already in the cache. Measured on the
  emulator through MASQUE with a 60-second record: the refresh fired at 40 s and
  50 s, and at 80 s — twenty seconds after the original answer expired — every
  query returned in 0 ms.
- The cache fails open everywhere: malformed packets, truncated answers,
  negative answers, fragments, and DNS over anything but UDP to a registered
  resolver are all forwarded untouched. TCP, DoT (Private DNS), and DNSSEC
  answers are not reused across query variants: the DNSSEC-OK bit is part of
  the cache key, since a validating client must not receive a plain answer.
- Fix the Dokumen page eating vertical space with a custom resolver. The DNS
  row printed every address inline, which squeezed the "DNS" title into a
  one-letter column and pushed the update row off the bottom; the page also only
  scrolled on short screens, so on a tall phone the content was simply clipped.
  The row now shows the resolver name and the server count, and the page always
  scrolls.

Verified on the emulator: all four addresses of a custom resolver registered on
the VPN network, the DNS row reads "Kustom · 4 server" on one line, and
PEMBARUAN plus the version footer are visible without scrolling. With the cache
on, direct queries to the registered resolver returned 0 ms on every repeat and
the STATS line reports `dnsHits`, `dnsEntries`, and `dnsRefresh`.

## 1.0.25 - 2026-12-03

- Give every DNS resolver a full set: primary and secondary, IPv4 and IPv6.
  Only one address used to be registered, and Android asks the registered
  servers in order, so a resolver that dropped a query had nothing to fall back
  to and every lookup waited for a timeout. Measured through the tunnel with
  AdGuard, `94.140.14.14` answered at p50 19 ms but p90 2595 ms, with some
  queries timing out entirely; Quad9 at the same moment was p90 52 ms. A preset
  now fills in four addresses, and the IPv6 pair is registered whenever the
  tunnel has an IPv6 address, so an IPv6-only app is not translated to IPv4.
  Custom input accepts several addresses separated by commas or spaces, and an
  address from an older build is kept rather than discarded.
- Point the connection test at the resolver the tunnel actually registered,
  and show which address was tested. It used to query `1.1.1.1` regardless,
  so a healthy Cloudflare probe could sit next to a failing user-chosen
  resolver and still report OK.

Verified on the emulator: `dumpsys connectivity` shows all four AdGuard
addresses registered on the VPN network, and with `94.140.14.14` blocked by
`iptables` the system resolver kept answering through `94.140.15.15` and both
IPv6 addresses.

## 1.0.24 - 2026-12-03

- Reconnect when the proxy ends the MASQUE tunnel. RFC 9484 makes the
  CONNECT-IP request stream the tunnel itself, and the proxy tears it down by
  closing or resetting that stream while it may leave the QUIC connection open.
  The loop ignored those H3 events, so it kept sending datagrams into a flow the
  proxy no longer forwarded. Keepalive ACKs still arrived, which satisfied the
  liveness check, so the app showed a connected tunnel that carried almost
  nothing until the user reconnected by hand. That matches the report of a
  session still running after 13 hours at 52 B/s. The transport now ends when
  the CONNECT-IP stream is closed or reset, and the service reconnects.
- Log quiche's own path metrics in the STATS line: `rtt=`, `cwnd=`, `lost=`,
  `retrans=`. Throughput alone cannot tell a collapsed congestion window from a
  rising RTT or a dead flow, and each needs a different fix.

Verified on the emulator with a 500 MB MASQUE download: `rtt=13–32ms`,
`cwnd=30–68 KB`, `dropped=0`, about 2 MB/s, and the new counters appear in
every STATS line. The stream-close path itself was not reproduced end to end:
forcing Cloudflare to abandon a live flow is not something the client can do.
It is covered by unit tests on the event classifier the loop calls, and the
bail reason is written to the diagnostics log as `native stopped error=...`
so the next report can confirm it.

## 1.0.23 - 2026-12-02

- Stop losing packets when the MASQUE send queue is full. 1.0.22 checked the
  queue after reading the packet out of the TUN, so a full queue threw that
  packet away: the `txDrop` counter reported real loss, a few hundred packets
  during a bulk transfer. The check now happens before the read, so the packet
  stays in the kernel queue and the socket simply becomes unreadable, which is
  what applies back-pressure to the app.
- Rename that counter from `txDrop` to `deferred` in the diagnostics log,
  because nothing is dropped there any more. `dropped=` still reports genuine
  loss, which only happens when the TUN is not writable and the loop chooses to
  discard a packet rather than park.
- Wait up to 2 ms when the send queue is full instead of immediately retrying.
  The TUN stays readable in that state, so the loop was spinning: measured 15%
  CPU during a transfer and 612,788 deferrals in one run, against 117 and the
  same throughput after the wait was added.

Verified on the emulator with a 1 GB download: `dropped=0`, `deferred=117`,
throughput about 2 MB/s, interactive connects 19–130 ms.

## 1.0.22 - 2026-12-02

- Fix the tunnel answering several seconds late on MASQUE. The QUIC DATAGRAM
  send queue was allowed to hold 1000 frames, so under load packets waited
  behind a backlog while congestion control worked through it. Nothing was
  lost, which is why it felt like "not responsive" rather than "slow": measured
  round-trip times rose from 16 ms to 4–10 s the moment a bulk transfer ran.
  The queue is now 64 frames, about 100 ms of traffic, and the loop stops
  reading the TUN when it is full so the kernel queue provides the pacing.
- Write to the TUN only when it is writable. The fd is blocking, so one full
  kernel queue parked the only loop that reads ACKs and runs the QUIC timers,
  freezing the whole connection until the app drained.
- Lower the tunnel socket buffer from 4 MB to 1 MB. A large buffer does not
  drop, it queues, and queued packets become latency instead of throughput.
- Log `burst=` (largest datagram batch per wakeup), `dropped=` (packets
  discarded because the TUN was not writable) and `txDrop=` (packets refused
  because the QUIC send queue was full), so an unresponsive tunnel can be told
  apart from a slow one in the diagnostics log.

Measured on the emulator with a 200 MB download in parallel: interactive TCP
connects went from 4–10 s to 16–34 ms, with throughput unchanged at about
2 MB/s on a 20 Mbps link.

## 1.0.21 - 2026-12-02

- Choose the DNS resolver the tunnel uses, from **Dokumen → Preferensi → DNS**.
  Pick Cloudflare, Cloudflare Family, AdGuard, or Quad9, or enter any public
  IPv4 resolver such as NextDNS. A filtering resolver blocks ads and trackers
  for every app without leaving the tunnel, so no DoH or DoT client is needed.
- The setting applies to the next connection; the row says so while a session
  is running, matching Protokol.
- Private and loopback addresses are rejected. WARP is a full tunnel, so a
  resolver on the home network (Pi-hole, AdGuard Home) would be sent into the
  tunnel and never answer; the dialog explains this instead of failing silently.
- The Cloudflare IPv6 server is left out when a custom resolver is chosen.
  Keeping it would let queries fall through to an unfiltered resolver and
  quietly bypass the one the user picked.
- The dialog warns when strict Private DNS is active. Since Android 10 that
  resolver takes precedence over the VPN's DNS servers, so the setting would
  otherwise appear to do nothing.
- The Rute page now shows the resolver actually stored instead of a hardcoded
  `1.1.1.1`, and the diagnostics log records `tunnel resolver=` on connect.

## 1.0.20 - 2026-12-02

- Check for updates on the underlying network instead of through the tunnel.
  GitHub rate limits anonymous requests to 60 per hour **per source IP**, and
  WARP egress is shared by many users, so a check could be answered with
  HTTP 429 even though this device sent one request. The dialog then reported
  "Batas pemeriksaan GitHub tercapai" with a reset time, and a manual retry
  failed the same way until GitHub's window rolled over or the tunnel was
  turned off. This also brings the update check in line with the existing rule
  that WARP API traffic never travels through the tunnel.
- A check now also works while the tunnel is broken or Private DNS is strict,
  which is when an update is most likely to be needed.
- The network pick never falls back to the VPN: a validated non-VPN network is
  preferred, then an unvalidated one, and only if neither exists does the check
  use the default route.

## 1.0.19 - 2026-12-02

- Make the data path carry more than one packet per wakeup. Both transports
  read a single datagram from the TUN device and a single datagram from the
  socket each time `poll` returned, so throughput was capped no matter how fast
  the link was. Each loop now drains a bounded batch of 64, checking with a
  zero-timeout `poll` that more data is queued before each extra read; the TUN
  fd is blocking, so that check is what keeps the loop from parking and
  stalling its own timers.
- Ask for a 4 MB send and receive buffer on the tunnel UDP socket. Android
  defaults to roughly 64 KB, which a bulk transfer overruns, and the kernel
  then drops packets in a way that looks like a slow tunnel. The kernel clamps
  the request to its own maximum; the log line now records the effective size
  next to the bound network.
- Log throughput instead of only cumulative counters. The `STATS` line now
  reports `txRate` and `rxRate` in bytes per second over a 10 s window, which is
  what makes "slow" measurable in a diagnostics log.
- Treat a long suspend as a dead path on MASQUE. quiche times its connection
  with `CLOCK_MONOTONIC`, which stops while the device sleeps, so a connection
  the server had already dropped still looked healthy. The loop now measures
  the gap with `CLOCK_BOOTTIME`; a gap longer than the advertised 30 s idle
  timeout rebuilds the connection instead of sending into a dead path, which is
  what made the tunnel feel slow for a while after waking the phone.
- Reuse one buffer per outgoing MASQUE datagram instead of allocating a `Vec`
  for every packet in the bulk path.

## 1.0.18 - 2026-12-02

- Update quiche from 0.22.0 to 0.30.1, the current release.
  - quiche 0.30 dropped the built-in `boringssl-vendored` feature and builds
    BoringSSL through the `boring` crate instead, so the dependency is now
    `quiche = { version = "0.30", default-features = false, features =
    ["boringssl-boring-crate"] }`.
  - `Connection::dgram_send_vec` and `dgram_recv_vec` are gone. Sending uses
    `dgram_send`, and receiving copies into a reused buffer through
    `dgram_recv`.
  - MASQUE handshake, CONNECT-IP, datagrams, keepalive, and liveness checks are
    otherwise unchanged.
- Bundle `libc++_shared.so` for both ABIs. `boring-sys` pins
  `CMAKE_ANDROID_STL_TYPE=c++_shared` on Android, so the new BoringSSL links
  against the shared C++ runtime. Without it the APK failed to load
  `liblintas_core.so` on the device.

## 1.0.17 - 2026-12-02

- Report the underlying network to Android with `setUnderlyingNetworks`, on
  every network change and again after a handshake. Lintas never called this,
  so after a Wi-Fi to cellular handover the system still believed the VPN rode
  on the old Wi-Fi. Private DNS validation then failed and name resolution
  stopped even though the tunnel carried packets.
- Make **Uji koneksi** resolve a name through the system resolver as well as
  querying 1.1.1.1 over the tunnel. Strict Private DNS can leave the tunnel
  healthy while every lookup fails, and the old probe reported
  **KONEKSI OK** anyway.
- Name the Private DNS mode and host in **Dokumen → Rute**, so a strict
  resolver that cannot be reached is visible instead of looking like a dead
  VPN.
- A failed system-DNS check, and the error message, explain how to recover:
  set Private DNS to Automatic or turn it off for the tunnel.

## 1.0.16 - 2026-12-01

- Notice a WireGuard tunnel that has gone dead. boringtun reports
  `ConnectionExpired` after 9 minutes without a handshake; the loop used to
  ignore it, so the app kept showing **Terlindungi** on a tunnel that carried
  nothing until the network changed. The expired session now restarts a
  handshake, and if the peer does not answer within 30 seconds the transport
  stops so the service reconnects through the normal retry path.
- Survive a WireGuard poll or socket error instead of stopping silently: the
  reason now reaches `lastError` and the service log.
- Report a transport as connected only once it actually carries traffic.
  MASQUE previously counted any received UDP datagram, including QUIC
  handshake packets, so the app could show **Terlindungi** before CONNECT-IP
  was accepted. WireGuard now waits for a handshake response or data packet.
- Give MASQUE 15 seconds for its handshake instead of 5. QUIC/TLS and then the
  CONNECT-IP request need more than one round trip, so slow links used to be
  torn down mid-handshake.
- Move the handshake timeout and established rules into `TransportHandshake`,
  with unit tests.

## 1.0.15 - 2026-12-01

- Reset the foreground notification back to **Tunnel Lintas berjalan** once a
  held session reconnects. It used to stay on **Menyambung ulang** even while
  the app showed **Terlindungi**.
- Drop the retry counter from the notification and the app. The reconnecting
  state now just says **Menyambung ulang**, with a countdown only in the app.

## 1.0.14 - 2026-12-01

- Keep the tunnel up when the network fails instead of dropping the VPN.
  After a session has connected once, a failed reconnect now holds the
  session, shows **Menyambung ulang** / **Menahan rute**, and keeps retrying
  until the network returns or the user presses **Hentikan**.
- Retry rounds back off from 5 to 30 seconds, and a network that comes back
  triggers an immediate retry instead of waiting out the timer.
- Resolve endpoint hosts through the underlying network, since the default
  resolver points into the dead tunnel while holding.
- Route WARP API calls over the underlying network too, so switching protocol
  while holding works without tearing the tunnel down.
- Offer **COBA WIREGUARD** / **COBA MASQUE** during a hold, switching protocol
  in place.
- The main button stays active while reconnecting and acts as **Hentikan**.
- A first connect that never succeeded still fails with a visible error rather
  than holding, so a broken setup does not hang.

## 1.0.13 - 2026-11-26

- Keep network handovers visible as **Menyambung ulang** and wait up to 20
  seconds for a usable network instead of leaving the app on **Menyiapkan izin**
  indefinitely.
- Resolve WireGuard and MASQUE endpoint hosts with a 2-second deadline, so a
  slow DNS server no longer delays the first handshake by 20+ seconds.
- Retry MASQUE up to three times after a handshake failure.
- After a network change, try the last working WireGuard endpoint/port first
  and once more at the end of the retry list.
- Add a 60-second connect watchdog and surface unexpected connect errors
  instead of silently staying in the connecting state.

## 1.0.12 - 2026-11-26

- Retry WireGuard automatically with fallback ports and endpoint hosts when
  the handshake gets no response. Candidates now include UDP 2408, 500, 1701,
  and 4500, plus `engage.cloudflareclient.com`.
- Keep the VPN service alive briefly after a failure so **Coba lagi** reuses a
  clean instance instead of racing the previous service teardown.
- Use `stopSelf(startId)` and cancel the connect job during failure cleanup.
- Offer **COBA MASQUE** when WireGuard cannot complete a handshake.

## 1.0.11 - 2026-11-24

- Remove in-app APK download and installation. **Dokumen → Pembaruan** now
  opens the GitHub release page for a manual install.
- Remove the `REQUEST_INSTALL_PACKAGES` permission and the update
  `FileProvider`. This removes the self-updater pattern that Play Protect may
  flag as harmful.

## 1.0.10 - 2026-11-24

- Report the VPN network as unmetered. Android no longer treats the tunnel as
  limited data, so apps can use Wi-Fi normally while connected.
- Match WireGuard Android's behavior: the tunnel is reported unmetered even
  when the underlying network is cellular.

## 1.0.9 - 2026-11-24

- Redesign the interface as **Buku Lintas**: paper and passport visual language,
  serif/mono typography, booklet navigation, and paper-style dialogs.
- Rename **Aktivitas** to **Sesi** and **Setelan** to **Dokumen**; reorganize
  the four pages around the current journey.
- Show the current download speed from tunnel receive bytes. Packet counters and
  session history are no longer shown.
- Add a confirmation sheet for ending a session, a speed seal on Sesi, and a
  matching WARP+ sheet.
- Restyle split tunneling, diagnostics, and update dialogs to match the new
  book. The light paper theme now extends through the status and navigation bars.

## 1.0.8 - 2026-11-23

- Fix the update row's error action: **Coba lagi** now triggers a fresh check.
- Log installer launch failures to the diagnostic log.
- Handle GitHub 429 and secondary rate limits, including `Retry-After`.
- Clear the "Diperbarui ke" notice when a newer release is available.
- Show feedback when the release link cannot be opened.
- Add unit tests for the APK verification rules and update UI labels.
- Clarify README and spec wording for optional SHA-256 and error messages.

## 1.0.7 - 2026-11-23

- Add in-app updates from GitHub Releases. The app checks automatically at most
  once per 24 hours and can be checked manually from Settings.
- Download the APK in-app, verify its SHA-256 (when provided), package name,
  version, and signing certificate, then open the Android installer.
- Keep a verified download across process death and installer cancellation;
  discard it from the update dialog.
- Known limitation: downloads run only while Lintas is open. Installing an
  update disconnects the VPN and does not reconnect automatically.

## 1.0.6 - 2026-11-23

- Add per-app split tunneling: selected launcher apps bypass the WARP tunnel
  while all other apps stay protected.
- Apply selection changes on the next full disconnect and reconnect; the active
  tunnel is not interrupted automatically.
- Resolve saved packages before applying exclusions; uninstalled or invisible
  packages are skipped and recorded in the diagnostic log.

## 1.0.5 - 2026-11-23

- Add an optional persistent diagnostic log, including native transport errors,
  network changes, reconnect reasons, handshakes, probe results, and periodic
  traffic statistics.
- Add a Cloudflare account status check and show the WARP+ expiry when the API
  provides it.
- Fix WARP+ detection: use `account_type` instead of the misleading
  `warp_plus` field, which Cloudflare also returns for free accounts.
- Allow replacing a license key while WARP+ is displayed as active.
- Add `warp_account_check.py` for repeatable registration and entitlement checks.

## 1.0.4 - 2026-11-22

- Count inbound and outbound traffic in the `Data` counter.
- Show the traffic split on the Activity screen.
- Add real feedback to `Uji koneksi`: latency on success, timeout or error on
  failure, with a running state on the button.
- Send the connection probe through the active tunnel.

## 1.0.3 - 2026-11-22

- Keep the MASQUE QUIC path alive with a PING every 15 seconds while idle.
- Set a 30-second QUIC idle timeout and reconnect automatically when the
  transport stops receiving responses for 45 seconds.
- Bind the tunnel UDP socket to the selected underlying network so it follows
  Wi-Fi/cellular handovers.

## 1.0.2 - 2026-11-22

- Keep the TUN/VPN interface open during a network handover and restart only
  the transport socket and handshake, so existing TCP sessions survive.
- Track the selected active network path with hysteresis instead of reacting to
  every validated secondary network.
- Preserve session duration across a transport restart.
- Add network selection and reconnect diagnostics.

## 1.0.1 - 2026-11-22

- Restart WireGuard or MASQUE automatically when the underlying network changes.
- Detect a stopped native transport thread and reconnect.
- Re-resolve the endpoint and recreate the transport socket after a handover.

## 1.0.0 - 2026-11-22

- WireGuard WARP and MASQUE (HTTP/3 / CONNECT-IP) transports.
- One WARP identity shared by both transports, with protocol switching.
- Protocol selector in Settings; Home connect uses the selected protocol.
- WARP+ license activation via Settings.
- Encrypted identity and license storage with Android Keystore.
- Polished Home, Route, Activity, and Settings screens.

Known limitations: no split tunneling, kill switch, or automatic reconnect
yet. A valid WARP+ license key is required to activate WARP+.
