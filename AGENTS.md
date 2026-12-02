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
/opt/android-sdk/build-tools/36.0.0/apksigner sign \
  --ks "$HOME/.config/lintas/lintas-release.jks" \
  --ks-key-alias lintas --ks-pass env:LINTAS_STORE_PASS --key-pass env:LINTAS_KEY_PASS \
  --out dist/lintas-<version>.apk app/build/outputs/apk/release/app-release-unsigned.apk
```

Build the Rust core before Gradle whenever `core/` changed; Gradle does not
build it.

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
- `app/src/main/java/app/lintas/vpn/VpnController.kt` — `TunnelState` published
  to the UI.
- `app/src/main/java/app/lintas/vpn/UnderlyingNetworkMonitor.kt` — usable
  underlying network snapshot.
- `app/src/main/java/app/lintas/warp/` — WARP registration, identity, endpoint
  resolution and candidate ordering.
- `app/src/main/java/app/lintas/ui/LintasApp.kt` — the four-page paper UI.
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
