package com.eoslink.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CcapiLocatorTest {

    @Test
    fun `extracts storage names from bare names and locators`() {
        assertEquals("card1", CcapiLocator.storageName("card1"))
        assertEquals("card1", CcapiLocator.storageName("/ccapi/ver100/contents/card1"))
        assertEquals("sd", CcapiLocator.storageName("http://192.168.1.2:8080/ccapi/ver100/contents/sd/"))
    }

    @Test
    fun `extracts directory display names for ver130 and ver140`() {
        assertEquals("100CANON", CcapiLocator.directoryDisplayName("/ccapi/ver130/contents/card1/100CANON"))
        assertEquals("DCIM/100CANON", CcapiLocator.directoryDisplayName("/ccapi/ver140/contents/card1/DCIM/100CANON"))
        assertEquals(
            "100CANON",
            CcapiLocator.directoryDisplayName("http://192.168.1.2:8080/ccapi/ver100/contents/sd/100CANON"),
        )
    }

    @Test
    fun `extracts and decodes file names`() {
        assertEquals(
            "IMG_0001.JPG",
            CcapiLocator.fileName("http://192.168.1.2:8080/ccapi/ver100/contents/sd/100CANON/IMG_0001.JPG"),
        )
        assertEquals(
            "IMG 0001.JPG",
            CcapiLocator.fileName("/ccapi/ver140/contents/card1/DCIM/100CANON/IMG%200001.JPG?kind=main"),
        )
    }

    @Test
    fun `absolutizes relative locators and rewrites foreign hosts`() {
        assertEquals(
            "http://192.168.1.2:8080/ccapi/ver130/contents/card1/100CANON",
            CcapiLocator.absolutize("http://192.168.1.2:8080", "/ccapi/ver130/contents/card1/100CANON"),
        )
        assertEquals(
            "http://192.168.1.2:8080/ccapi/ver100/contents/sd/100CANON/IMG_0001.JPG?kind=thumbnail",
            CcapiLocator.absolutize(
                "http://192.168.1.2:8080/",
                "http://10.0.0.9:9999/ccapi/ver100/contents/sd/100CANON/IMG_0001.JPG?kind=thumbnail",
            ),
        )
    }

    @Test
    fun `adds or replaces query parameters`() {
        assertEquals(
            "http://cam/ccapi/ver130/contents/card1/100CANON?kind=list&page=2",
            CcapiLocator.withQuery(
                "http://cam/ccapi/ver130/contents/card1/100CANON?kind=number",
                "kind",
                "list",
            ).let { CcapiLocator.withQuery(it, "page", "2") },
        )
    }

    @Test
    fun `extracts endpoint suffix from discovery paths`() {
        assertEquals("contents", CcapiLocator.endpointSuffix("ccapi/ver110/contents"))
        assertEquals("shooting/liveview/flip", CcapiLocator.endpointSuffix("ccapi/ver110/shooting/liveview/flip"))
        assertEquals(
            "contents/card1/DCIM/100CANON",
            CcapiLocator.endpointSuffix("/ccapi/ver140/contents/card1/DCIM/100CANON/"),
        )
        assertNull(CcapiLocator.endpointSuffix("not-an-api"))
        assertNull(CcapiLocator.endpointSuffix(null))
    }
}