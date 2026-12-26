# AGENTS.md

Android VPN client for Cloudflare WARP: Kotlin/Jetpack Compose UI plus a Rust
data plane. Two transports share one WARP identity.

## Android emulator: stop it when done

The Android emulator is heavy (several GB of RAM and a full CPU core) and it
keeps running after the work that needed it ends. Always stop it when you are
finished using it.

Stop it as soon as the emulator is no longer needed:

```bash
adb emu kill
```

Then confirm nothing is left running:

```bash
adb devices            # emulator-5554 must be gone
pgrep -af "emulator.*-avd"   # no output means it is stopped
```

Rules:

- Stop the emulator at the end of any task that started one, even if the task
  succeeded and there is nothing left to test.
- Never leave an emulator running between tasks "for later". Starting it again
  takes under a minute; leaving it on for hours costs the machine.
- If you started the emulator with `-no-window`, it leaves no visible window, so
  nobody notices it is still running. Treat this as the default risk.
- If the user already had an emulator running before you started, do not kill it
  without asking. Check first with `adb devices` and `pgrep -af emulator`.
- When a task needs repeated test/build cycles, keep the emulator up for that
  task, then stop it when the task ends. Do not stop and restart it between
  individual steps.

## Commands

```bash
# Rust core (arm64 + x86_64), then copy the shared C++ runtime
export ANDROID_NDK_HOME=/opt/android-sdk/ndk/27.0.12077973
cd core
cargo ndk -t arm64-v8a -t x86_64 -P 29 \
  -o ../app/src/main/jniLibs build --release
cp "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" \
  ../app/src/main/jniLibs/arm64-v8a/
cp "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/x86_64-linux-android/libc++_shared.so" \
  ../app/src/main/jniLibs/x86_64/

# Rust tests
cd core && cargo test --target x86_64-unknown-linux-gnu

# Kotlin tests, lint, release APK
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew \
  :app:testDebugUnitTest :app:lintDebug :app:assembleRelease

# Sign a release APK (keystore lives outside the repo)
store_pass=$(sed -n 's/^storePassword=//p' "$HOME/.config/lintas/release.properties")
key_pass=$(sed -n 's/^keyPassword=//p' "$HOME/.config/lintas/release.properties")
LINTAS_STORE_PASS="$store_pass" LINTAS_KEY_PASS="$key_pass" \
/opt/android-sdk/build-tools/37.0.0/apksigner sign \
  --ks "$HOME/.config/lintas/lintas-release.jks" \
  --ks-key-alias lintas --ks-pass env:LINTAS_STORE_PASS --key-pass env:LINTAS_KEY_PASS \
  --out dist/lintas-<version>.apk app/build/outputs/apk/release/app-release-unsigned.apk
```

Build the Rust core before Gradle whenever `core/` changed; Gradle does not
build it.

Release identity (`lintasVersionCode` and `lintasVersionName`) lives in
`gradle.properties`. Validate it against `CHANGELOG.md`, tags, and the built
APK before publishing:

```bash
./scripts/check-release.sh --apk app/build/outputs/apk/release/app-release-unsigned.apk
```

CI (`.github/workflows/ci.yml`) runs the Rust tests, Kotlin unit tests,
`lintDebug`, `assembleDebug`, and the release metadata check on pushes to `main`
and pull requests. It uploads no artifacts and does not write to the repository.

CD (`.github/workflows/release.yml`) runs on pushes of `v*` tags. It builds the
Rust core and release APK, runs the tests and lint, verifies the tag and
`CHANGELOG.md` metadata, signs the APK with key alias `lintas`, and creates or
updates a draft GitHub Release containing `lintas-<version>.apk` and
`SHA256SUMS`. Signing requires the repository secrets
`LINTAS_KEYSTORE_BASE64`, `LINTAS_STORE_PASSWORD`, and `LINTAS_KEY_PASSWORD`.
Complete the draft's release notes as described below before publishing it.

## Release notes

The GitHub release body is user-facing copy, so it is written in Indonesian,
like the UI. `CHANGELOG.md` stays English and stays the engineering record: the
two must agree on facts, but neither is a translation of the other. Do not
rewrite the notes of a release that is already published.

Every release body uses these four sections, in this order, with these
headings, and nothing else. The bracketed parts below describe what goes
there; everything outside brackets is the literal Indonesian copy.

````markdown
<1-3 sentences: what this version means for the user, not a list>

## Yang berubah

- **<Effect the user feels>.** <The mechanism, a sentence or two.>

## Cara memasang

- **Dari <previous version>:** <only what differs from the README, such as
  identity or Play Protect>. Memasang update memutus VPN; sambungkan kembali
  setelahnya.
- Android 10 (API 29) atau lebih baru.

## Verifikasi

- <N> tes Rust, <N> tes Kotlin, `lintDebug` 0 error, `assembleRelease` sukses.
- <Device>: <what was actually exercised, with numbers>.
- **Belum diverifikasi:** <what was not tested, and why>.
- Sertifikat penanda tangan: `<certificate SHA-256>`.

## SHA-256

```text
<the line copied verbatim from SHA256SUMS>  lintas-<version>.apk
```
````

Rules:

- No `#` heading in the body. GitHub already prints the release name, so the
  old `# Lintas v1.0.11` line rendered the title twice.
- Keep the section order fixed. If a section has nothing to say, keep it and
  say so; do not invent a section per release.
- Lead each bullet with the effect, then the cause. A reader on a phone decides
  from the first clause.
- Put a CVE or a breaking change above the opening paragraph as a blockquote:
  `> **Wajib baca sebelum memperbarui** — ...`.
- `Cara memasang` does not repeat the README. It carries only what is specific
  to this version. A WARP identity survives an install-over, so say it when
  that is the point.
- Every number comes from a measurement. If something was not measured, write
  it under `Belum diverifikasi` rather than estimating; the section is required
  even when its answer is "tidak ada".
- `dist/SHA256SUMS` must cover every local `dist/lintas-*.apk` and match each
  file. Refresh it with
  `(cd dist && sha256sum lintas-*.apk | sort -k2 -V > SHA256SUMS)` and copy
  this version's line into the body. File names in that file are bare, without
  the `dist/` prefix. Run `./scripts/check-release.sh` before publishing.

The Release workflow's job summary provides the signer certificate digest, APK
SHA-256, and `SHA256SUMS` line for the tag build; use those values in the notes.
For a local build, gather them with:

```bash
sha256sum dist/lintas-<version>.apk
/opt/android-sdk/build-tools/37.0.0/apksigner verify --print-certs \
  dist/lintas-<version>.apk | grep "SHA-256 digest"
```

Push the tag to start CD; it builds, signs, and attaches `lintas-<version>.apk`
and `SHA256SUMS` to a draft GitHub Release. Fill the draft with the notes, then
publish it and download the published assets back and check them, since a wrong
hash in the body is a user following a command that fails. `gh` needs `-R` here
because the check runs outside the repository:

```bash
git tag v<version>
git push origin v<version>

# after the Release workflow finishes
gh release edit v<version> -R hafizhlf/lintas-vpn \
  --notes-file /var/tmp/notes-<version>.md --draft=false

mkdir -p /var/tmp/verify-<version> && cd /var/tmp/verify-<version>
gh release download v<version> -R hafizhlf/lintas-vpn
sha256sum -c --ignore-missing SHA256SUMS
```

## Emulator

- AVD: `lintas_test`, headless (`-no-window -no-audio -gpu swiftshader_indirect`).
- Start: `/opt/android-sdk/emulator/emulator -avd lintas_test -no-window -no-audio -gpu swiftshader_indirect -no-snapshot-save &`
- Wait for `adb shell getprop sys.boot_completed` to print `1`.
- The emulator is x86_64, so both ABIs must be built before installing.

## Testing on the emulator

- Install: `adb install -r <apk>`.
- Read UI state with `adb shell uiautomator dump` plus a small parser; screens are
  Compose, so there are no view IDs.
- Simulate network handover: `adb shell svc wifi disable` / `svc wifi enable`,
  and `svc data disable` / `svc data enable`.
- Simulate a blocked port: `adb shell "iptables -I OUTPUT -p udp --dport <port> -j DROP"`.
  Remove every rule you add with `iptables -D` before you finish.
- Read the app log:
  `adb shell 'cat /sdcard/Android/data/app.lintas/files/lintas-diagnostics.log'`.
- Private DNS is testable with
  `adb shell settings put global private_dns_mode hostname` plus
  `private_dns_specifier one.one.one.one`. Restore it afterwards with
  `private_dns_mode opportunistic` and `settings delete global private_dns_specifier`.

## Architecture

- `app/src/main/java/app/lintas/vpn/LintasVpnService.kt` — VpnService, reconnect
  state machine, transport lifecycle, hold/backoff, notifications.
- `app/src/main/java/app/lintas/vpn/SessionState.kt` — transition epoch and
  session/hold state machine used by the service.
- `app/src/main/java/app/lintas/vpn/VpnController.kt` — `TunnelState` published
  to the UI.
- `app/src/main/java/app/lintas/vpn/UnderlyingNetworkMonitor.kt` — usable
  underlying network snapshot.
- `app/src/main/java/app/lintas/warp/` — WARP registration, identity, endpoint
  resolution and candidate ordering.
- `app/src/main/java/app/lintas/ui/expressive/App.kt` — the four-page Material 3
  Expressive UI.
- `core/src/lib.rs` — JNI surface, WireGuard transport loop.
- `core/src/masque.rs` — QUIC/HTTP3 CONNECT-IP transport via quiche.

## Conventions

- UI copy is Indonesian; code, comments, and docs are English.
- Keep the tunnel up during a failed reconnect after the first successful
  connect. Only a first connect that never succeeded fails visibly.
- Route endpoint DNS and WARP API calls over the underlying network, never
  through the tunnel, so recovery cannot depend on the thing that is down.
- Call `setUnderlyingNetworks` whenever the underlying network changes; Private
  DNS validation depends on it.
- Keep `setMetered(false)` on the tunnel.
- Never add an in-app APK updater or installer, and never request
  `REQUEST_INSTALL_PACKAGES`.
- MASQUE has no port fallback (QUIC/UDP 443); WireGuard retries ports
  2408/500/1701/4500.
