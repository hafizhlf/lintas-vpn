package app.lintas.warp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

class WarpEndpointResolverTest {
    @Test fun resolvesIpLiteralWithoutDns() {
        val resolver = WarpEndpointResolver(timeoutMs = 100L)
        try {
            assertEquals("127.0.0.1", resolver.resolve("127.0.0.1")?.hostAddress)
        } finally {
            resolver.shutdown()
        }
    }

    @Test fun ignoresBlankHost() {
        val resolver = WarpEndpointResolver(timeoutMs = 100L)
        try {
            assertNull(resolver.resolve("  "))
        } finally {
            resolver.shutdown()
        }
    }

    @Test fun usesInjectedLookup() {
        val resolver = WarpEndpointResolver(timeoutMs = 100L) { InetAddress.getByName("127.0.0.2") }
        try {
            assertEquals("127.0.0.2", resolver.resolve("fallback.invalid")?.hostAddress)
        } finally {
            resolver.shutdown()
        }
    }

    @Test fun cachesFailedLookupUntilCleared() {
        var calls = 0
        val resolver = WarpEndpointResolver(timeoutMs = 100L) {
            calls += 1
            null
        }
        try {
            assertNull(resolver.resolve("fallback.invalid"))
            assertNull(resolver.resolve("fallback.invalid"))
            assertEquals(1, calls)
            resolver.clearFailures()
            assertNull(resolver.resolve("fallback.invalid"))
            assertEquals(2, calls)
        } finally {
            resolver.shutdown()
        }
    }

    @Test fun successfulLookupExpires() {
        var calls = 0
        val resolver = WarpEndpointResolver(timeoutMs = 100L, successTtlMs = 40L) {
            calls += 1
            InetAddress.getByName("127.0.0.2")
        }
        try {
            assertEquals("127.0.0.2", resolver.resolve("fallback.invalid")?.hostAddress)
            assertEquals("127.0.0.2", resolver.resolve("fallback.invalid")?.hostAddress)
            assertEquals(1, calls)
            Thread.sleep(70L)
            assertEquals("127.0.0.2", resolver.resolve("fallback.invalid")?.hostAddress)
            assertEquals(2, calls)
        } finally {
            resolver.shutdown()
        }
    }
}
