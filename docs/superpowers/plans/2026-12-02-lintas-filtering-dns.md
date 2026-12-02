# DNS Penyaring Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the user point Lintas at a filtering DNS resolver so ads and trackers are blocked, without leaving the WARP tunnel or adding a DoH/DoT proxy.

**Architecture:** A stored IPv4 address becomes the DNS server Lintas hands to Android in `establishTun()`. A pure-Kotlin helper owns the preset list, address validation, and the server list handed to the TUN builder, so all of it is unit-testable. The UI is a dialog in Dokumen following the Split tunnel row pattern.

**Tech Stack:** Kotlin, Jetpack Compose, Android `VpnService.Builder`, JUnit4.

**Spec:** `docs/superpowers/specs/2026-12-02-lintas-filtering-dns-design.md`

## Global Constraints

- UI copy is Indonesian; code, comments, and docs are English.
- Default resolver is `1.1.1.1`; behaviour must not change for users who never open the setting.
- Reject non-IPv4 and private/loopback/link-local addresses (`10.`, `172.16`–`172.31`, `192.168.`, `127.`, `169.254.`).
- Do not register the IPv6 DNS server when a custom resolver is in use.
- No new dependencies.
- Never add an in-app APK updater; never request `REQUEST_INSTALL_PACKAGES`.
- Keep `setMetered(false)`.
- A stored value that fails validation falls back to default on read.

## Review Focus

- A typo that yields a syntactically valid but unreachable address: every name stops resolving, and the user has to find the setting to recover. The read path must still hand Android a working resolver, and the dialog must offer a way back to default.
- Private DNS in strict mode silently overriding the configured resolver: the UI must say so instead of leaving the user to guess.
- IPv6 still pointing at Cloudflare while a custom IPv4 resolver is set: filtered queries would leak around the chosen resolver.
- A stored value written by an older build, or corrupted: reading must not crash and must not produce an empty DNS list.
- Changing the setting while connected: the tunnel must keep running until the user reconnects, matching how Protokol behaves.

---

### Task 1: Resolver list and validation

**Files:**
- Create: `app/src/main/java/app/lintas/vpn/DnsResolver.kt`
- Test: `app/src/test/java/app/lintas/vpn/DnsResolverTest.kt`

**Interfaces:**
- Consumes: nothing.
- Produces:
  - `data class DnsPreset(val label: String, val address: String)`
  - `object DnsResolver { const val DEFAULT_ADDRESS = "1.1.1.1"; const val DEFAULT_IPV6_ADDRESS = "2606:4700:4700::1111"; val presets: List<DnsPreset>; fun isValidAddress(value: String): Boolean; fun normalize(value: String): String; fun tunServers(address: String, includeIpv6: Boolean): List<String> }`

- [ ] **Step 1: Write the failing test**

```kotlin
class DnsResolverTest {
    @Test fun acceptsPublicIpv4() {
        assertTrue(DnsResolver.isValidAddress("94.140.14.14"))
        assertTrue(DnsResolver.isValidAddress("1.1.1.3"))
    }

    @Test fun rejectsNonIpv4Text() {
        assertFalse(DnsResolver.isValidAddress("dns.adguard.com"))
        assertFalse(DnsResolver.isValidAddress("1.1.1"))
        assertFalse(DnsResolver.isValidAddress("1.1.1.256"))
        assertFalse(DnsResolver.isValidAddress(""))
    }

    @Test fun rejectsPrivateAndSpecialRanges() {
        assertFalse(DnsResolver.isValidAddress("192.168.1.10"))
        assertFalse(DnsResolver.isValidAddress("10.0.0.1"))
        assertFalse(DnsResolver.isValidAddress("172.16.0.1"))
        assertFalse(DnsResolver.isValidAddress("172.31.255.254"))
        assertFalse(DnsResolver.isValidAddress("127.0.0.1"))
        assertFalse(DnsResolver.isValidAddress("169.254.1.1"))
    }

    @Test fun acceptsPublicAddressesJustOutsidePrivateRanges() {
        assertTrue(DnsResolver.isValidAddress("172.15.0.1"))
        assertTrue(DnsResolver.isValidAddress("172.32.0.1"))
    }

    @Test fun normalizeTrimsWhitespace() {
        assertEquals("9.9.9.9", DnsResolver.normalize("  9.9.9.9  "))
    }

    @Test fun tunServersUsesOnlyIpv4ForCustomResolver() {
        assertEquals(listOf("94.140.14.14"), DnsResolver.tunServers("94.140.14.14", true))
    }

    @Test fun tunServersAddsIpv6ForDefaultResolver() {
        assertEquals(
            listOf("1.1.1.1", "2606:4700:4700::1111"),
            DnsResolver.tunServers("1.1.1.1", true),
        )
        assertEquals(listOf("1.1.1.1"), DnsResolver.tunServers("1.1.1.1", false))
    }

    @Test fun invalidAddressFallsBackToDefaultServers() {
        assertEquals(
            listOf("1.1.1.1", "2606:4700:4700::1111"),
            DnsResolver.tunServers("not-an-address", true),
        )
    }

    @Test fun presetsIncludeTheDocumentedResolvers() {
        assertEquals(
            listOf("1.1.1.1", "1.1.1.3", "94.140.14.14", "9.9.9.9"),
            DnsResolver.presets.map { it.address },
        )
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew :app:testDebugUnitTest --tests 'app.lintas.vpn.DnsResolverTest'`
Expected: FAIL — `Unresolved reference: DnsResolver`

- [ ] **Step 3: Implement `DnsResolver` in `app/src/main/java/app/lintas/vpn/DnsResolver.kt`**

Parse with `runCatching { InetAddress.getByName(value) }` guarded by a strict IPv4 shape check first, so a hostname is never resolved. Reject private ranges by reading the first octet and the `172.16`–`172.31` window. `tunServers` returns the single IPv4 address when it differs from `DEFAULT_ADDRESS`, and the IPv4 plus optional IPv6 pair for the default. An address failing `isValidAddress` is replaced by `DEFAULT_ADDRESS` before the list is built.

- [ ] **Step 4: Run test to verify it passes**

Run: `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew :app:testDebugUnitTest --tests 'app.lintas.vpn.DnsResolverTest'`
Expected: PASS, 9 tests

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/app/lintas/vpn/DnsResolver.kt app/src/test/java/app/lintas/vpn/DnsResolverTest.kt
git commit -m "Add filtering DNS resolver list and address validation"
```

---

### Task 2: Persist the chosen resolver

**Files:**
- Modify: `app/src/main/java/app/lintas/vpn/VpnProtocol.kt` (the `VpnPreferences` object)
- Test: `app/src/test/java/app/lintas/vpn/VpnPreferencesDnsTest.kt`

**Interfaces:**
- Consumes: `DnsResolver.isValidAddress`, `DnsResolver.normalize`, `DnsResolver.DEFAULT_ADDRESS`.
- Produces:
  - `fun loadDnsResolver(context: Context): String`
  - `fun saveDnsResolver(context: Context, address: String)`
  - `fun resetDnsResolver(context: Context)`

- [ ] **Step 1: Write the failing test**

Android `SharedPreferences` is unavailable in plain JUnit, so this test covers the decision the read path makes. Add an internal pure function and test that instead.

```kotlin
class VpnPreferencesDnsTest {
    @Test fun validStoredValueIsKept() {
        assertEquals("94.140.14.14", resolveStoredDns("94.140.14.14"))
    }

    @Test fun missingValueFallsBackToDefault() {
        assertEquals("1.1.1.1", resolveStoredDns(null))
        assertEquals("1.1.1.1", resolveStoredDns(""))
    }

    @Test fun corruptedValueFallsBackToDefault() {
        assertEquals("1.1.1.1", resolveStoredDns("hello"))
        assertEquals("1.1.1.1", resolveStoredDns("192.168.1.1"))
    }

    @Test fun surroundingWhitespaceIsTrimmed() {
        assertEquals("9.9.9.9", resolveStoredDns(" 9.9.9.9 "))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew :app:testDebugUnitTest --tests 'app.lintas.vpn.VpnPreferencesDnsTest'`
Expected: FAIL — `Unresolved reference: resolveStoredDns`

- [ ] **Step 3: Implement the preference accessors**

Add `KEY_DNS_RESOLVER = "dns_resolver"` to `VpnPreferences`, plus `loadDnsResolver`, `saveDnsResolver`, and `resetDnsResolver` (`remove`). Put the read decision in a top-level `internal fun resolveStoredDns(stored: String?): String` in the same file that trims, validates with `DnsResolver.isValidAddress`, and returns `DnsResolver.DEFAULT_ADDRESS` otherwise.

- [ ] **Step 4: Run test to verify it passes**

Run: `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew :app:testDebugUnitTest --tests 'app.lintas.vpn.VpnPreferencesDnsTest'`
Expected: PASS, 4 tests

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/app/lintas/vpn/VpnProtocol.kt app/src/test/java/app/lintas/vpn/VpnPreferencesDnsTest.kt
git commit -m "Persist the chosen DNS resolver with a safe fallback"
```

---

### Task 3: Hand the chosen resolver to the TUN

**Files:**
- Modify: `app/src/main/java/app/lintas/vpn/LintasVpnService.kt:884-895` (`establishTun`)

**Interfaces:**
- Consumes: `VpnPreferences.loadDnsResolver`, `DnsResolver.tunServers`.
- Produces: nothing new; behaviour change only.

- [ ] **Step 1: Replace the fixed server registration**

In `establishTun`, read `val dnsAddress = VpnPreferences.loadDnsResolver(this)` once, then register every entry of `DnsResolver.tunServers(dnsAddress, includeIpv6 = ipv6.isNotBlank())` with `builder.addDnsServer(...)`. Remove the two hardcoded `addDnsServer` calls, and keep the IPv6 address registration itself unchanged.

- [ ] **Step 2: Log the resolver in use**

Next to the existing `DNS` log line for strict Private DNS, log `dns resolver=$dnsAddress` so a "filtering does not work" report can be checked from the diagnostics log.

- [ ] **Step 3: Build and run the existing suite**

Run: `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew :app:assembleDebug :app:testDebugUnitTest`
Expected: BUILD SUCCESSFUL, all tests pass

- [ ] **Step 4: Commit**

```bash
git add app/src/main/java/app/lintas/vpn/LintasVpnService.kt
git commit -m "Use the configured resolver for the tunnel DNS servers"
```

---

### Task 4: Setting UI in Dokumen

**Files:**
- Modify: `app/src/main/java/app/lintas/ui/LintasApp.kt` (Settings page, next to the Split tunnel row around line 2411; Rute detail row at line 1587)
- Create: `app/src/main/java/app/lintas/ui/DnsResolverDialog.kt`

**Interfaces:**
- Consumes: `DnsResolver.presets`, `DnsResolver.isValidAddress`, `DnsResolver.normalize`, `VpnPreferences.loadDnsResolver`, `VpnPreferences.saveDnsResolver`, `VpnPreferences.resetDnsResolver`.
- Produces: `@Composable fun DnsResolverDialog(current: String, privateDnsStrict: Boolean, onSave: (String?) -> Unit, onDismiss: () -> Unit)` where `null` means reset to default.

- [ ] **Step 1: Build the dialog**

Mirror the Split tunnel row's paper styling. Contents: the preset chips, a text field prefilled with `current`, an inline error when `isValidAddress` is false, a `Simpan` action disabled while invalid, and a `Kembali ke default` action. When `privateDnsStrict` is true, show the warning that Private DNS ketat ignores this setting until it is set to Otomatis.

- [ ] **Step 2: Add the row**

Add a `DetailRow("DNS", ...)` showing the current address or `Default (1.1.1.1)`, opening the dialog. Reuse the existing `privateDnsStrictHost()`-style read already present in `LintasApp.kt` to pass the strict flag.

- [ ] **Step 3: Replace the hardcoded Rute row**

Line 1587 of `LintasApp.kt` still shows `DetailRow("DNS", "1.1.1.1 · tunnel")`. Replace the literal with the stored address so the Rute page cannot claim a resolver the tunnel is not using.

- [ ] **Step 4: Build and verify by hand on the emulator**

Run: `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew :app:assembleDebug`
Install, open Dokumen, set `94.140.14.14`, reconnect, and confirm the diagnostics log shows `dns resolver=94.140.14.14`. Then set an invalid value and confirm the Simpan action stays disabled.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/app/lintas/ui/LintasApp.kt app/src/main/java/app/lintas/ui/DnsResolverDialog.kt
git commit -m "Add the DNS resolver setting to Dokumen"
```

---

### Task 5: Release 1.0.21

**Files:**
- Modify: `app/build.gradle.kts` (versionCode 31, versionName 1.0.21)
- Modify: `CHANGELOG.md`, `README.md`

- [ ] **Step 1: Bump the version and write the changelog entry**

Follow the existing entry format, one section for 1.0.21.

- [ ] **Step 2: Build, lint, test**

Run: `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease`
Expected: BUILD SUCCESSFUL

- [ ] **Step 3: Sign, checksum, update `dist/SHA256SUMS` and the README line**

Use the existing keystore commands from `AGENTS.md`. Verify the certificate is still `0fa1eb30…`.

- [ ] **Step 4: Verify on the emulator with a filtering resolver**

Install the release APK, select `1.1.1.3`, reconnect, and confirm a known ad domain no longer resolves while ordinary names still do. Then restore `1.1.1.1`. Stop the emulator afterwards with `adb emu kill`.

- [ ] **Step 5: Commit, tag, push, release**

```bash
git add -A
git commit -m "Release 1.0.21 with a configurable filtering DNS resolver"
git tag -a v1.0.21 -m "Lintas 1.0.21"
git push origin main && git push origin v1.0.21
gh release create v1.0.21 dist/lintas-1.0.21.apk dist/SHA256SUMS --title "Lintas 1.0.21" --notes "..."
```
