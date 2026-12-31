package com.audiosync.dual

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAudioServerTest {

    @Test
    fun rfc6455AcceptKeyMatchesStandardVector() {
        val accept = WebAudioServer.computeWsAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", accept)
    }

    @Test
    fun generatedTokensAreUniqueAndUrlSafe() {
        val t1 = WebAudioServer.generateToken()
        val t2 = WebAudioServer.generateToken()
        assertNotEquals(t1, t2)
        assertTrue(t1.length >= 20)
        assertTrue(t1.matches(Regex("^[A-Za-z0-9_-]+$")))
    }
}
