package com.eoslink.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileFormatTest {

    @Test
    fun `classifies camera file types`() {
        assertEquals(MediaKind.PHOTO, FileFormat.mediaKindOf("IMG_0001.JPG"))
        assertEquals(MediaKind.PHOTO, FileFormat.mediaKindOf("IMG_0002.cr3"))
        assertEquals(MediaKind.PHOTO, FileFormat.mediaKindOf("IMG_0003.HEIF"))
        assertEquals(MediaKind.VIDEO, FileFormat.mediaKindOf("MVI_0004.MP4"))
        assertEquals(MediaKind.VIDEO, FileFormat.mediaKindOf("MVI_0005.MOV"))
        assertEquals(MediaKind.AUDIO, FileFormat.mediaKindOf("AUDIO.WAV"))
        assertEquals(MediaKind.OTHER, FileFormat.mediaKindOf("README.TXT"))
        assertEquals(MediaKind.OTHER, FileFormat.mediaKindOf("NO_EXTENSION"))
    }

    @Test
    fun `knows raw files and mime types`() {
        assertTrue(FileFormat.isRaw("IMG_0002.CR3"))
        assertFalse(FileFormat.isRaw("IMG_0001.JPG"))
        assertEquals("image/jpeg", FileFormat.mimeTypeOf("a.jpg"))
        assertEquals("video/quicktime", FileFormat.mimeTypeOf("a.MOV"))
        assertEquals("image/x-canon-cr3", FileFormat.mimeTypeOf("a.cr3"))
        assertEquals("application/octet-stream", FileFormat.mimeTypeOf("a.bin"))
    }

    @Test
    fun `formats byte sizes from KB up to GB`() {
        assertEquals("—", Format.bytesToText(0))
        assertEquals("512.0 KB", Format.bytesToText(512 * 1024))
        assertEquals("1.5 MB", Format.bytesToText(1536 * 1024))
        assertEquals("32.0 GB", Format.bytesToText(32L * 1024 * 1024 * 1024))
        assertEquals("50%  512.0 KB / 1.0 MB", Format.progressText(512 * 1024, 1024 * 1024))
        assertEquals("已下载 2.0 KB", Format.progressText(2048, -1))
    }

    @Test
    fun `maps battery level text`() {
        assertEquals("满电", BatteryInfo("", "", "full", "").levelText)
        assertEquals("电量低", BatteryInfo("", "", "low", "").levelText)
        assertEquals("未知", BatteryInfo("", "", "", "").levelText)
    }
}