package com.eoslink.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DigestAuthTest {

    @Test
    fun `parses a typical camera digest challenge`() {
        val challenge = DigestAuth.parseChallenge(
            """Digest realm="CameraControlApi", nonce="abc123", qop="auth", algorithm=MD5, opaque="xyz""""
        )
        assertNotNull(challenge)
        assertEquals("CameraControlApi", challenge!!.realm)
        assertEquals("abc123", challenge.nonce)
        assertEquals("auth", challenge.qop)
        assertEquals("xyz", challenge.opaque)
        assertEquals("MD5", challenge.algorithm)
    }

    @Test
    fun `parses challenge without qop or opaque`() {
        val challenge = DigestAuth.parseChallenge("""Digest realm="CameraControlApi", nonce="n1"""")
        assertNotNull(challenge)
        assertEquals("n1", challenge!!.nonce)
        assertNull(challenge.qop)
        assertNull(challenge.opaque)
    }

    @Test
    fun `ignores non digest headers`() {
        assertNull(DigestAuth.parseChallenge("Basic realm=\"x\""))
        assertNull(DigestAuth.parseChallenge("Bearer token"))
        assertNull(DigestAuth.parseChallenge(null))
    }

    @Test
    fun `matches the RFC 2617 qop=auth example`() {
        val header = DigestAuth.buildAuthorization(
            username = "Mufasa",
            password = "Circle Of Life",
            method = "GET",
            uri = "/dir/index.html",
            challenge = DigestChallenge(
                realm = "testrealm@host.com",
                nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093",
                qop = "auth",
                opaque = "5ccc069c403ebaf9f0171e9517f40e41",
                algorithm = "MD5",
            ),
            nc = 1,
            cnonce = "0a4f113b",
        )
        assertTrue(header.startsWith("Digest "))
        assertTrue(header.contains("response=\"6629fae49393a05397450978507c4ef1\""))
        assertTrue(header.contains("username=\"Mufasa\""))
        assertTrue(header.contains("qop=auth"))
        assertTrue(header.contains("nc=00000001"))
        assertTrue(header.contains("cnonce=\"0a4f113b\""))
        assertTrue(header.contains("uri=\"/dir/index.html\""))
        assertTrue(header.contains("opaque=\"5ccc069c403ebaf9f0171e9517f40e41\""))
    }

    @Test
    fun `supports RFC 2069 legacy response without qop`() {
        val header = DigestAuth.buildAuthorization(
            username = "Mufasa",
            password = "Circle Of Life",
            method = "GET",
            uri = "/dir/index.html",
            challenge = DigestChallenge(
                realm = "testrealm@host.com",
                nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093",
                qop = null,
                opaque = null,
                algorithm = null,
            ),
            nc = 1,
            cnonce = "unused",
        )
        assertTrue(header.contains("response=\"670fd8c2df070c60b045671b8b24ff02\""))
        assertTrue(!header.contains("qop="))
    }
}