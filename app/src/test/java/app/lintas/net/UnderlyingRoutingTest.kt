package app.lintas.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException

class UnderlyingRoutingTest {
    @Test fun missingNetworkThrowsInsteadOfUsingDefaultRoute() {
        var bound = false
        assertThrows(IOException::class.java) {
            createBoundSocket<String>(null) { _, _ -> bound = true }
        }
        assertFalse(bound)
    }

    @Test fun bindFailureThrowsAndClosesTheSocket() {
        var attempted: Socket? = null
        val error = assertThrows(IOException::class.java) {
            createBoundSocket("wifi") { _, socket ->
                attempted = socket
                throw IOException("bind rejected")
            }
        }
        assertTrue(error.message!!.contains("di luar VPN"))
        assertTrue(attempted!!.isClosed)
    }

    @Test fun successfulBindReturnsTheBoundSocket() {
        var chosen: String? = null
        val socket = createBoundSocket("cell") { network, candidate ->
            chosen = network
            assertFalse(candidate.isClosed)
        }
        assertEquals("cell", chosen)
        assertFalse(socket.isClosed)
        socket.close()
    }

    @Test fun missingNetworkForLookupThrowsWithoutCallingSystemResolver() {
        var lookedUp = false
        assertThrows(UnknownHostException::class.java) {
            resolveOnUnderlying<String>(null) {
                lookedUp = true
                emptyList()
            }
        }
        assertFalse(lookedUp)
    }

    @Test fun lookupFailureThrowsInsteadOfFallingBack() {
        val error = assertThrows(UnknownHostException::class.java) {
            resolveOnUnderlying("wifi") { throw IOException("lookup failed") }
        }
        assertTrue(error.cause is IOException)
    }

    @Test fun lookupSuccessReturnsTheUnderlyingNetworkAnswers() {
        val addresses = listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)))
        val result = resolveOnUnderlying("wifi") { addresses }
        assertSame(addresses, result)
    }
}
