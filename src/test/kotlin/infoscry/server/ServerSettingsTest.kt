package infoscry.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Whose address a request counts as, with and without a reverse proxy in front. */
class ServerSettingsTest {

    private val behindProxies = ServerSettings(trustedProxies = setOf("127.0.0.1", "10.0.0.2", "::1"))

    @Test
    fun `the client is the last address no trusted proxy added`() {
        assertEquals("203.0.113.7", behindProxies.clientAddress("127.0.0.1", listOf("203.0.113.7")))
        assertEquals("203.0.113.7", behindProxies.clientAddress("127.0.0.1", listOf("203.0.113.7, 10.0.0.2")))
        assertEquals("203.0.113.7", behindProxies.clientAddress("127.0.0.1", listOf("203.0.113.7", "10.0.0.2")), "repeated headers are one list")
        assertEquals("203.0.113.7", behindProxies.clientAddress("127.0.0.1", listOf("192.0.2.1, 203.0.113.7")), "what the client wrote itself is not believed")
        assertEquals("2001:db8:0:0:0:0:0:1", behindProxies.clientAddress("0:0:0:0:0:0:0:1", listOf("2001:db8::1")), "one address has one spelling")
    }

    @Test
    fun `the peer is the client when it is no trusted proxy or forwards nothing usable`() {
        assertEquals("192.0.2.9", behindProxies.clientAddress("192.0.2.9", listOf("203.0.113.7")))
        assertEquals("127.0.0.1", ServerSettings().clientAddress("127.0.0.1", listOf("203.0.113.7")))
        assertEquals("127.0.0.1", behindProxies.clientAddress("127.0.0.1", emptyList()))
        assertEquals("127.0.0.1", behindProxies.clientAddress("127.0.0.1", listOf("203.0.113.7, unknown")))
        assertEquals("127.0.0.1", behindProxies.clientAddress("127.0.0.1", listOf("10.0.0.2")))
    }

    @Test
    fun `trusted proxies come from the environment and must be addresses`() {
        val settings = ServerSettings.fromEnvironment(mapOf("INFOSCRY_TRUSTED_PROXIES" to " 127.0.0.1, ::1 ,"))
        assertEquals("203.0.113.7", settings.clientAddress("0:0:0:0:0:0:0:1", listOf("203.0.113.7")))
        assertEquals(emptySet(), ServerSettings.fromEnvironment(emptyMap()).trustedProxies)
        assertFailsWith<IllegalArgumentException> {
            ServerSettings.fromEnvironment(mapOf("INFOSCRY_TRUSTED_PROXIES" to "proxy.example.org"))
        }
    }
}
