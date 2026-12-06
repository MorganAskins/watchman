package watchman.relay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class RelayTest {
    @Test fun requestRoundTrip() {
        val out = ByteArrayOutputStream()
        writeRequest(out, Request("POST", "/talk", mapOf("Content-Type" to "audio/mp4", "Accept" to OGG_FIRST), byteArrayOf(1, 2, 3)))
        val r = readRequest(ByteArrayInputStream(out.toByteArray()))
        assertEquals("POST", r.method)
        assertEquals("/talk", r.path)
        assertEquals("audio/mp4", r.header("content-type"))
        assertEquals(OGG_FIRST, r.header("ACCEPT"))
        assertArrayEquals(byteArrayOf(1, 2, 3), r.body)
    }

    @Test fun responseRoundTripKeepsMetadata() {
        val out = ByteArrayOutputStream()
        val headers = mapOf("Content-Type" to "audio/ogg", "X-Transcript" to "hi%20there", "X-Answer" to "yes",
            "Server-Timing" to "stt;dur=900, total;dur=2000")
        writeResponse(out, Response(200, headers, ByteArray(100_000) { it.toByte() }))
        val r = readResponse(ByteArrayInputStream(out.toByteArray()))
        assertEquals(200, r.code)
        assertEquals("hi%20there", r.header("x-transcript"))
        assertEquals("stt;dur=900, total;dur=2000", r.header("server-timing"))
        assertEquals(100_000, r.body.size)
        assertEquals(null, r.header("x-text"))
    }

    @Test(expected = IOException::class) fun truncatedStreamFails() {
        val out = ByteArrayOutputStream()
        writeResponse(out, Response(200, emptyMap(), ByteArray(10)))
        readResponse(ByteArrayInputStream(out.toByteArray().copyOf(out.size() - 3)))
    }

    @Test(expected = IOException::class) fun oversizedBodyRefused() {
        val b = ByteArrayOutputStream()
        java.io.DataOutputStream(b).apply { writeInt(VERSION); writeInt(200); writeInt(0); writeInt(MAX_BODY_BYTES + 1) }
        readResponse(ByteArrayInputStream(b.toByteArray()))
    }

    @Test(expected = IOException::class) fun wrongVersionRefused() {
        val b = ByteArrayOutputStream()
        java.io.DataOutputStream(b).writeInt(99)
        readRequest(ByteArrayInputStream(b.toByteArray()))
    }

    @Test fun onlyWatchRequestsAreRelayed() {
        assertTrue(relayable("GET", "/ping"))
        assertTrue(relayable("POST", "/talk"))
        assertTrue(relayable("POST", "/device"))
        assertTrue(relayable("GET", "/message/0123456789abcdef0123456789abcdef"))
        assertFalse(relayable("GET", "/config"))
        assertFalse(relayable("PUT", "/config"))
        assertFalse(relayable("GET", "/status"))
        assertFalse(relayable("POST", "/notify"))
        assertFalse(relayable("GET", "/talk"))
        assertFalse(relayable("GET", "/message/../config"))
        assertFalse(relayable("GET", "/message/0123456789ABCDEF0123456789ABCDEF"))
        assertFalse(relayable("GET", "http://elsewhere/ping"))
    }

    @Test fun forwardedHeadersAreFiltered() {
        val req = forwardRequestHeaders(mapOf("Content-Type" to "a", "Accept" to "b", "Authorization" to "Bearer t", "Host" to "evil", "Cookie" to "c"))
        assertEquals(setOf("content-type", "accept", "authorization"), req.keys)
        val resp = forwardResponseHeaders(mapOf("Content-Type" to "audio/ogg", "X-Transcript" to "t", "X-Answer" to "a", "X-Text" to "x", "X-Confirm" to "1",
            "Server-Timing" to "s", "Set-Cookie" to "no", "Content-Length" to "9"))
        assertEquals(setOf("content-type", "x-transcript", "x-answer", "x-text", "x-confirm", "server-timing"), resp.keys)
    }

    @Test fun phoneFirstThenTheDirectRoute() {
        assertEquals(listOf(Route.PHONE, Route.WIFI), routes(phoneNearby = true, wifi = true))
        assertEquals(listOf(Route.PHONE, Route.BLUETOOTH), routes(phoneNearby = true, wifi = false))
        assertEquals(listOf(Route.WIFI), routes(phoneNearby = false, wifi = true))
        assertEquals(listOf(Route.BLUETOOTH), routes(phoneNearby = false, wifi = false))
        assertEquals("phone", Route.PHONE.label)
    }

    @Test fun talkIsNotResentOnceDelivered() {
        assertTrue(mayFallBack("POST", "/talk", delivered = false))
        assertFalse(mayFallBack("POST", "/talk", delivered = true))
        assertTrue(mayFallBack("GET", "/ping", delivered = true))
        assertTrue(mayFallBack("GET", "/message/0123456789abcdef0123456789abcdef", delivered = true))
        assertTrue(mayFallBack("POST", "/device", delivered = true))
    }

    @Test fun cancelledRequestsNeverFallBack() {
        // Abandoned by the user: no direct-route retry, so no server turn for a question nobody will hear.
        assertFalse(mayFallBack("POST", "/talk", delivered = false, cancelled = true))
        assertFalse(mayFallBack("GET", "/message/0123456789abcdef0123456789abcdef", delivered = true, cancelled = true))
        assertFalse(mayFallBack("GET", "/ping", delivered = false, cancelled = true))
    }

    @Test fun cancelBeforeTheChannelOpensIsRemembered() {
        val call = RelayCall()
        call.cancel()                        // tapped while openChannel was still pending
        var closed = false
        assertFalse(call.attach { closed = true }) // the channel that opens afterwards is refused...
        assertTrue(closed)                   // ...and closed at once
    }

    @Test fun cancelAfterTheChannelOpensClosesIt() {
        val call = RelayCall()
        var closed = 0
        assertTrue(call.attach { closed++ })
        call.cancel()
        call.cancel()
        assertEquals(1, closed)
        assertTrue(call.cancelled)
    }

    @Test fun timeoutsMatchTheServerStages() {
        assertEquals(60_000, readTimeoutMs("/talk"))
        assertEquals(30_000, readTimeoutMs("/message/0123456789abcdef0123456789abcdef"))
        assertEquals(10_000, readTimeoutMs("/ping"))
    }

    @Test fun watchWaitsLongerThanThePhoneCanTake() {
        // Both base URLs failing to connect, then the server's full read timeout, plus slack for Bluetooth.
        assertEquals(60_000 + 2 * CONNECT_TIMEOUT_MS + 15_000L, relayWaitMs("/talk"))
    }
}
