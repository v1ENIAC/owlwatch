package tr.net.projecttienediagadv.owlwatch.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpStreamViewerClientTest {

    @Test
    fun parseHostPort_handlesSharedTextAndSchemes() {
        assertEquals(
            Pair("192.168.1.42", 41890),
            HttpStreamViewerClient.parseHostPort("Owlwatch: 192.168.1.42:41890")
        )
        assertEquals(
            Pair("10.0.0.5", 50000),
            HttpStreamViewerClient.parseHostPort("HTTP://10.0.0.5:50000/frame")
        )
        assertEquals(
            Pair("192.168.1.10", 41890),
            HttpStreamViewerClient.parseHostPort("/192.168.1.10:41890")
        )
        assertEquals(
            Pair("192.168.1.10", 41890),
            HttpStreamViewerClient.parseHostPort("192.168.1.10")
        )
    }

    @Test
    fun parseHostPort_rejectsInvalidInputs() {
        assertNull(HttpStreamViewerClient.parseHostPort(""))
        assertNull(HttpStreamViewerClient.parseHostPort("   "))
        assertNull(HttpStreamViewerClient.parseHostPort("192.168.1.10:70000"))
        assertNull(HttpStreamViewerClient.parseHostPort("192.168.1.10:0"))
    }

    @Test
    fun isPrivateLanIpv4_recognizesRfc1918AndLoopback() {
        assertTrue(ClosedNetworkTransport.isPrivateLanIpv4("192.168.1.103"))
        assertTrue(ClosedNetworkTransport.isPrivateLanIpv4("10.0.0.5"))
        assertTrue(ClosedNetworkTransport.isPrivateLanIpv4("172.16.0.1"))
        assertTrue(ClosedNetworkTransport.isPrivateLanIpv4("127.0.0.1"))
        assertTrue(ClosedNetworkTransport.isPrivateLanIpv4("/192.168.1.50"))
        assertFalse(ClosedNetworkTransport.isPrivateLanIpv4("8.8.8.8"))
        assertFalse(ClosedNetworkTransport.isPrivateLanIpv4("fe80::1"))
    }
}
