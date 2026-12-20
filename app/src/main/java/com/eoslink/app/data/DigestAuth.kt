package com.eoslink.app.data

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * HTTP Digest authentication (RFC 2617) used by Canon CCAPI when a user name and
 * password are configured on the camera (`realm="CameraControlApi"`, MD5, qop=auth).
 *
 * The heavy lifting lives in pure functions so it can be unit-tested without a camera.
 */
object DigestAuth {
    private val cnonceRandom = SecureRandom()

    fun md5Hex(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (b in digest) out.append(String.format("%02x", b))
        return out.toString()
    }

    /** Parses a `WWW-Authenticate` header. Returns null when it is not a usable Digest challenge. */
    fun parseChallenge(header: String?): DigestChallenge? {
        if (header.isNullOrBlank()) return null
        val trimmed = header.trim()
        if (!trimmed.startsWith("Digest", ignoreCase = true)) return null
        val params = mutableMapOf<String, String>()
        val body = trimmed.substring("Digest".length)
        // Split on commas that are outside of quoted strings.
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false
        for (ch in body) {
            when {
                ch == '"' -> {
                    inQuotes = !inQuotes
                    current.append(ch)
                }
                ch == ',' && !inQuotes -> {
                    parts.add(current.toString())
                    current.setLength(0)
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotBlank()) parts.add(current.toString())
        for (part in parts) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val key = part.substring(0, eq).trim().lowercase()
            var value = part.substring(eq + 1).trim()
            if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length - 1)
            }
            params[key] = value
        }
        val realm = params["realm"] ?: return null
        val nonce = params["nonce"] ?: return null
        val qop = params["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it.equals("auth", ignoreCase = true) }
        return DigestChallenge(
            realm = realm,
            nonce = nonce,
            qop = qop,
            opaque = params["opaque"],
            algorithm = params["algorithm"],
        )
    }

    fun makeCnonce(): String {
        val bytes = ByteArray(8)
        cnonceRandom.nextBytes(bytes)
        val out = StringBuilder(16)
        for (b in bytes) out.append(String.format("%02x", b))
        return out.toString()
    }

    /**
     * Builds the `Authorization: Digest ...` header value.
     *
     * @param uri request path + query exactly as sent on the request line.
     * @param nc nonce count, starting at 1 and incrementing for every request that reuses the nonce.
     */
    fun buildAuthorization(
        username: String,
        password: String,
        method: String,
        uri: String,
        challenge: DigestChallenge,
        nc: Int,
        cnonce: String,
    ): String {
        val ha1 = md5Hex("$username:${challenge.realm}:$password")
        val ha2 = md5Hex("${method.uppercase()}:$uri")
        val ncValue = String.format("%08x", nc)
        val response = if (challenge.qop != null) {
            md5Hex("$ha1:${challenge.nonce}:$ncValue:$cnonce:${challenge.qop}:$ha2")
        } else {
            md5Hex("$ha1:${challenge.nonce}:$ha2")
        }
        val fields = ArrayList<String>()
        fields.add("username=\"$username\"")
        fields.add("realm=\"${challenge.realm}\"")
        fields.add("nonce=\"${challenge.nonce}\"")
        fields.add("uri=\"$uri\"")
        fields.add("response=\"$response\"")
        if (challenge.algorithm != null) fields.add("algorithm=${challenge.algorithm}")
        if (challenge.opaque != null) fields.add("opaque=\"${challenge.opaque}\"")
        if (challenge.qop != null) {
            fields.add("qop=${challenge.qop}")
            fields.add("nc=$ncValue")
            fields.add("cnonce=\"$cnonce\"")
        }
        return "Digest " + fields.joinToString(", ")
    }
}

/**
 * OkHttp [Authenticator] that answers the camera's Digest challenge.
 * Basic auth is also supported for completeness, although Canon CCAPI uses Digest.
 */
class CameraAuthenticator(
    private val username: String,
    private val password: String,
) : Authenticator {
    private val nonceCount = AtomicInteger(0)

    override fun authenticate(route: Route?, response: Response): Request? {
        if (username.isEmpty()) return null
        if (responseCount(response) >= 2) return null

        val header = response.header("WWW-Authenticate")
        val challenge = DigestAuth.parseChallenge(header)
        val authorization = if (challenge != null) {
            val nc = if (nonceCount.get() == 0) 1 else nonceCount.incrementAndGet()
            DigestAuth.buildAuthorization(
                username = username,
                password = password,
                method = response.request.method,
                uri = response.request.url.encodedPath + (response.request.url.encodedQuery?.let { "?$it" } ?: ""),
                challenge = challenge,
                nc = nc,
                cnonce = DigestAuth.makeCnonce(),
            )
        } else if (header?.trim()?.startsWith("Basic", ignoreCase = true) == true) {
            Credentials.basic(username, password)
        } else {
            return null
        }
        return response.request.newBuilder()
            .header("Authorization", authorization)
            .build()
    }

    private fun responseCount(response: Response): Int {
        var count = 1
        var prior = response.priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }
}