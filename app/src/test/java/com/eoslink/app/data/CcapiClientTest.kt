package com.eoslink.app.data

import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Drives [CcapiClient] against a local MockWebServer that imitates a Canon camera's
 * CCAPI endpoints, covering discovery, version resolution, listing, paging, downloads,
 * shutter, live view, Digest auth and error mapping without needing real hardware.
 */
class CcapiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: CcapiClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = CcapiClient(server.url("/").toString())
    }

    @After
    fun tearDown() {
        client.close()
        server.shutdown()
    }

    private fun json(body: String, code: Int = 200): MockResponse =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun bytesResponse(bytes: ByteArray): MockResponse =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/octet-stream").setBody(Buffer().write(bytes))

    private fun bodyOf(request: okhttp3.mockwebserver.RecordedRequest): JSONObject =
        JSONObject(request.body.readUtf8())

    @Test
    fun `discovers capabilities and resolves each endpoint version separately`() = runBlocking {
        server.enqueue(json(DISCOVERY))
        server.enqueue(
            json(
                """{"manufacturer":"Canon Inc.","productname":"Canon EOS M50 Mark II","guid":"guid-1",
                   "serialnumber":"SN123","macaddress":"00:11:22:33:44:55","firmwareversion":"1.0.3"}"""
            )
        )
        server.enqueue(
            json(
                """{"storagelist":[{"name":"card1","path":"/ccapi/ver110/contents/card1",
                   "accesscapability":"readwrite","maxsize":68719476736,"spacesize":34359738368,"contentsnumber":42}]}"""
            )
        )
        server.enqueue(json("""{"name":"LP-E12","kind":"battery","level":"full","quality":"good"}"""))

        assertEquals("ver120", client.discover())
        assertTrue(client.supports("contents"))
        assertTrue(client.supports("shooting/liveview"))
        assertTrue(client.supports("shooting/liveview/flip"))
        assertTrue(client.supports("shooting/control/shutterbutton"))
        assertFalse(client.supports("shooting/control/recbutton"))

        val device = client.getDeviceInformation()
        assertEquals("Canon EOS M50 Mark II", device.productName)
        assertEquals("Canon Inc. Canon EOS M50 Mark II", device.displayName)
        assertEquals("1.0.3", device.firmwareVersion)

        val storages = client.getStorages()
        assertEquals(1, storages.size)
        assertEquals("存储卡 1", storages[0].displayName)
        assertEquals(42, storages[0].contentsNumber)
        assertEquals(34_359_738_368L, storages[0].spaceSizeBytes)

        val battery = client.getBattery()
        assertNotNull(battery)
        assertEquals("满电", battery!!.levelText)

        assertEquals("/ccapi/ver100/topurlfordev", server.takeRequest().path)
        assertEquals("/ccapi/ver120/deviceinformation", server.takeRequest().path)
        assertEquals("/ccapi/ver110/devicestatus/storage", server.takeRequest().path)
        assertEquals("/ccapi/ver100/devicestatus/battery", server.takeRequest().path)
    }

    @Test
    fun `lists storages, directories and pages of contents`() = runBlocking {
        server.enqueue(json(DISCOVERY))
        client.discover()
        assertEquals("/ccapi/ver100/topurlfordev", server.takeRequest().path)

        server.enqueue(json("""{"path":["/ccapi/ver110/contents/card1"]}"""))
        assertEquals(listOf("card1"), client.listStorages())
        assertEquals("/ccapi/ver110/contents", server.takeRequest().path)

        server.enqueue(
            json("""{"path":["/ccapi/ver130/contents/card1/100CANON","/ccapi/ver130/contents/card1/101CANON"]}""")
        )
        val dirs = client.listDirectories("card1")
        assertEquals(listOf("100CANON", "101CANON"), dirs.map { it.displayName })
        assertEquals("card1", dirs[0].storageName)
        assertEquals("/ccapi/ver110/contents/card1", server.takeRequest().path)

        server.enqueue(json("""{"contentsnumber":4,"pagenumber":2}"""))
        val number = client.getContentsNumber(dirs[0])
        assertEquals(4, number.contentsNumber)
        assertEquals(2, number.pageNumber)
        assertEquals("/ccapi/ver130/contents/card1/100CANON?kind=number", server.takeRequest().path)

        server.enqueue(
            json(
                """{"path":["/ccapi/ver130/contents/card1/100CANON/IMG_0001.JPG",
                   "/ccapi/ver130/contents/card1/100CANON/IMG_0002.CR3",
                   "/ccapi/ver130/contents/card1/100CANON/MVI_0003.MP4"]}"""
            )
        )
        val page1 = client.listContentsPage(dirs[0], 1)
        assertEquals(3, page1.size)
        assertEquals(MediaKind.PHOTO, page1[0].mediaKind)
        assertEquals(MediaKind.PHOTO, page1[1].mediaKind)
        assertEquals(MediaKind.VIDEO, page1[2].mediaKind)
        assertEquals("MVI_0003.MP4", page1[2].name)
        assertEquals("/ccapi/ver130/contents/card1/100CANON?kind=list&page=1", server.takeRequest().path)

        server.enqueue(json("""{"path":["/ccapi/ver130/contents/card1/100CANON/IMG_0004.JPG"]}"""))
        val page2 = client.listContentsPage(dirs[0], 2)
        assertEquals(1, page2.size)
        assertEquals("/ccapi/ver130/contents/card1/100CANON?kind=list&page=2", server.takeRequest().path)
    }

    @Test
    fun `reads content info, thumbnails, previews and streams downloads`() = runBlocking {
        server.enqueue(json(DISCOVERY))
        client.discover()
        server.takeRequest()

        val item = ContentItem(
            name = "IMG_0001.JPG",
            locator = "/ccapi/ver130/contents/card1/100CANON/IMG_0001.JPG",
            mediaKind = MediaKind.PHOTO,
        )

        server.enqueue(json("""{"filesize":1234567,"protect":"","rotate":"0","lastmodifieddate":"20261220T101010"}"""))
        val info = client.getContentInfo(item)
        assertEquals(1_234_567L, info.fileSize)
        assertEquals("20261220T101010", info.lastModifiedDate)
        assertEquals("/ccapi/ver130/contents/card1/100CANON/IMG_0001.JPG?kind=info", server.takeRequest().path)

        val thumb = ByteArray(64) { it.toByte() }
        server.enqueue(bytesResponse(thumb))
        assertArrayEquals(thumb, client.fetchBytes(item, "thumbnail"))
        assertEquals("/ccapi/ver130/contents/card1/100CANON/IMG_0001.JPG?kind=thumbnail", server.takeRequest().path)

        // Preview falls back from display -> thumbnail when display is unavailable.
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"not found"}"""))
        server.enqueue(bytesResponse(thumb))
        assertArrayEquals(thumb, client.fetchPreview(item))
        assertEquals("/ccapi/ver130/contents/card1/100CANON/IMG_0001.JPG?kind=display", server.takeRequest().path)
        assertEquals("/ccapi/ver130/contents/card1/100CANON/IMG_0001.JPG?kind=thumbnail", server.takeRequest().path)

        // Videos never use kind=display; they go straight to the thumbnail.
        val video = ContentItem("MVI_0003.MP4", "/ccapi/ver130/contents/card1/100CANON/MVI_0003.MP4", MediaKind.VIDEO)
        server.enqueue(bytesResponse(thumb))
        assertArrayEquals(thumb, client.fetchPreview(video))
        assertEquals("/ccapi/ver130/contents/card1/100CANON/MVI_0003.MP4?kind=thumbnail", server.takeRequest().path)

        val payload = Random(7).nextBytes(300_000)
        server.enqueue(bytesResponse(payload))
        val out = ByteArrayOutputStream()
        val progress = ArrayList<Pair<Long, Long>>()
        client.downloadTo(item, out) { done, total -> progress.add(done to total) }
        assertArrayEquals(payload, out.toByteArray())
        assertEquals(payload.size.toLong() to payload.size.toLong(), progress.last())
        assertTrue(progress.size >= 2)
        assertEquals("/ccapi/ver130/contents/card1/100CANON/IMG_0001.JPG", server.takeRequest().path)
    }

    @Test
    fun `presses shutter, starts and stops live view and fetches frames`() = runBlocking {
        server.enqueue(json(DISCOVERY))
        client.discover()
        server.takeRequest()

        server.enqueue(json("{}"))
        client.pressShutter(af = true)
        val shutterRequest = server.takeRequest()
        assertEquals("POST", shutterRequest.method)
        assertEquals("/ccapi/ver100/shooting/control/shutterbutton", shutterRequest.path)
        assertEquals(true, bodyOf(shutterRequest).getBoolean("af"))

        server.enqueue(json("{}"))
        client.startLiveView("medium", "keep")
        val startRequest = server.takeRequest()
        assertEquals("POST", startRequest.method)
        assertEquals("/ccapi/ver110/shooting/liveview", startRequest.path)
        val startBody = bodyOf(startRequest)
        assertEquals("medium", startBody.getString("liveviewsize"))
        assertEquals("keep", startBody.getString("cameradisplay"))

        val frame = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        server.enqueue(bytesResponse(frame))
        assertArrayEquals(frame, client.getLiveViewFrame())
        assertEquals("/ccapi/ver110/shooting/liveview/flip", server.takeRequest().path)

        server.enqueue(json("{}"))
        client.stopLiveView()
        val stopRequest = server.takeRequest()
        assertEquals("DELETE", stopRequest.method)
        assertEquals("/ccapi/ver110/shooting/liveview", stopRequest.path)

        // Stopping is best-effort and never throws when the camera rejects it.
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"message":"busy"}"""))
        client.stopLiveView()
    }

    @Test
    fun `answers a digest challenge and retries the request`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setHeader("WWW-Authenticate", """Digest realm="CameraControlApi", nonce="n1", qop="auth", algorithm=MD5""")
        )
        server.enqueue(json("""{"ver100":[{"path":"ccapi/ver100/contents","get":true}]}"""))

        val authClient = CcapiClient(server.url("/").toString(), username = "admin", password = "secret")
        try {
            assertEquals("ver100", authClient.discover())
        } finally {
            authClient.close()
        }

        val first = server.takeRequest()
        val second = server.takeRequest()
        assertNull(first.getHeader("Authorization"))
        val auth = second.getHeader("Authorization")
        assertNotNull(auth)
        assertTrue(auth!!.startsWith("Digest "))
        assertTrue(auth.contains("username=\"admin\""))
        assertTrue(auth.contains("realm=\"CameraControlApi\""))
        assertTrue(auth.contains("uri=\"/ccapi/ver100/topurlfordev\""))
        assertTrue(auth.contains("qop=auth"))

        val cnonce = Regex("cnonce=\"([0-9a-f]+)\"").find(auth)!!.groupValues[1]
        val nc = Regex("nc=([0-9a-f]+)").find(auth)!!.groupValues[1].toInt(16)
        val expected = DigestAuth.buildAuthorization(
            username = "admin",
            password = "secret",
            method = "GET",
            uri = "/ccapi/ver100/topurlfordev",
            challenge = DigestChallenge("CameraControlApi", "n1", "auth", null, "MD5"),
            nc = nc,
            cnonce = cnonce,
        )
        val expectedResponse = Regex("response=\"([0-9a-f]+)\"").find(expected)!!.groupValues[1]
        assertTrue(auth.contains("response=\"$expectedResponse\""))
    }

    @Test
    fun `falls back to the root ccapi endpoint when topurlfordev is missing`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(json("""{"ver100":[{"path":"ccapi/ver100/contents","get":true}]}"""))
        assertEquals("ver100", client.discover())
        assertEquals("/ccapi/ver100/topurlfordev", server.takeRequest().path)
        assertEquals("/ccapi/", server.takeRequest().path)
    }

    @Test
    fun `maps camera errors to typed exceptions with user friendly text`() = runBlocking {
        server.enqueue(json(DISCOVERY))
        client.discover()
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"message":"Device busy"}"""))
        try {
            client.getBattery()
            fail("expected CcapiException")
        } catch (e: CcapiException) {
            assertEquals(CcapiException.Kind.BUSY, e.kind)
            assertEquals(503, e.httpCode)
            assertTrue(e.message!!.contains("Device busy"))
            assertTrue(e.userMessage.contains("503"))
        }

        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"Forbidden"}"""))
        try {
            client.getBattery()
            fail("expected CcapiException")
        } catch (e: CcapiException) {
            assertEquals(CcapiException.Kind.FORBIDDEN, e.kind)
            assertTrue(e.userMessage.contains("403"))
        }

        server.enqueue(MockResponse().setResponseCode(200).setBody("not-json"))
        try {
            client.getBattery()
            fail("expected CcapiException")
        } catch (e: CcapiException) {
            assertEquals(CcapiException.Kind.PARSE, e.kind)
        }
    }

    companion object {
        private val DISCOVERY = """
            {
              "ver100": [
                {"path": "ccapi/ver100/deviceinformation", "get": true},
                {"path": "ccapi/ver100/contents", "get": true},
                {"path": "ccapi/ver100/devicestatus/battery", "get": true},
                {"path": "ccapi/ver100/shooting/control/shutterbutton", "post": true},
                {"path": "ccapi/ver100/shooting/liveview", "get": true, "post": true}
              ],
              "ver110": [
                {"path": "ccapi/ver110/contents", "get": true},
                {"path": "ccapi/ver110/devicestatus/storage", "get": true},
                {"path": "ccapi/ver110/shooting/liveview", "post": true, "delete": true},
                {"path": "ccapi/ver110/shooting/liveview/flip", "get": true}
              ],
              "ver120": [
                {"path": "ccapi/ver120/deviceinformation", "get": true}
              ]
            }
        """.trimIndent()
    }
}