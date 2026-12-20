package com.eoslink.app.data

import java.net.URLDecoder

/**
 * Pure helpers for Canon CCAPI locators and URLs.
 *
 * Depending on the camera's API version, locators look like:
 *  - ver100: `http://192.168.1.2:8080/ccapi/ver100/contents/sd/100CANON/IMG_0001.JPG`
 *  - ver110+: `/ccapi/ver130/contents/card1/100CANON/IMG_0001.JPG`
 *  - ver140: `/ccapi/ver140/contents/card1/DCIM/100CANON/IMG_0001.JPG` (extra folder segment)
 */
object CcapiLocator {

    /** Returns the storage name from either `card1` or `/ccapi/ver100/contents/card1`. */
    fun storageName(locator: String): String {
        val path = locator.substringBefore('?').trim().trimEnd('/')
        return path.substringAfterLast('/')
    }

    /** Human readable directory name: `DCIM/100CANON` on ver140, `100CANON` on older APIs. */
    fun directoryDisplayName(locator: String): String {
        val clean = locator.substringBefore('?').trim().trimEnd('/')
        val decoded = percentDecode(clean)
        val marker = "/contents/"
        val index = decoded.indexOf(marker)
        if (index < 0) return decoded.substringAfterLast('/')
        val rest = decoded.substring(index + marker.length)
        val segments = rest.split('/').filter { it.isNotBlank() }
        return if (segments.size <= 1) rest else segments.drop(1).joinToString("/")
    }

    /** File name extracted from a content locator, URL-decoded. */
    fun fileName(locator: String): String {
        val clean = locator.substringBefore('?').trim().trimEnd('/')
        return percentDecode(clean.substringAfterLast('/'))
    }

    /** Makes sure a locator can be fetched from our configured camera origin. */
    fun absolutize(origin: String, locator: String): String {
        val base = origin.trimEnd('/')
        val trimmed = locator.trim()
        return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            val schemeEnd = trimmed.indexOf("://") + 3
            val pathStart = trimmed.indexOf('/', schemeEnd)
            if (pathStart < 0) base + "/" else base + trimmed.substring(pathStart)
        } else {
            base + "/" + trimmed.trimStart('/')
        }
    }

    /** Adds or replaces a query parameter on an absolute URL string (keeps other params). */
    fun withQuery(url: String, key: String, value: String): String {
        val base = url.substringBefore('?')
        val existing = url.substringAfter('?', "")
        val params = existing.split('&').filter { it.isNotBlank() && it.substringBefore('=') != key }.toMutableList()
        params.add("$key=$value")
        return base + "?" + params.joinToString("&")
    }

    /** Extracts the endpoint suffix after `ccapi/verNNN/`, e.g. `contents/card1` — used by discovery. */
    fun endpointSuffix(location: String?): String? {
        if (location.isNullOrBlank()) return null
        val match = Regex("ccapi/ver\\d+/(.+)$").find(location) ?: return null
        return match.groupValues[1].trimEnd('/')
    }

    private fun percentDecode(value: String): String {
        return try {
            URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            value
        }
    }
}