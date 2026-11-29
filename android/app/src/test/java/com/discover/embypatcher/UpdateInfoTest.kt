package com.discover.embypatcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class UpdateInfoTest {

    /** Smallest valid binary AndroidManifest.xml: <manifest versionCode=.. versionName=..>. */
    private fun manifest(code: Int, name: String): ByteArray {
        val strings = listOf("versionCode", "versionName", "manifest", name)
        val pool = ByteArrayOutputStream()
        val offsets = ArrayList<Int>()
        for (s in strings) {
            offsets.add(pool.size())
            pool.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(s.length.toShort()).array())
            pool.write(s.toByteArray(Charsets.UTF_16LE))
            pool.write(byteArrayOf(0, 0))
        }
        while (pool.size() % 4 != 0) pool.write(0)
        val poolSize = 28 + 4 * strings.size + pool.size()
        val el = 36 + 2 * 20
        val b = ByteBuffer.allocate(8 + poolSize + el).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(3).putShort(8).putInt(b.capacity())
        b.putShort(1).putShort(28).putInt(poolSize).putInt(strings.size).putInt(0).putInt(0).putInt(28 + 4 * strings.size).putInt(0)
        offsets.forEach { b.putInt(it) }
        b.put(pool.toByteArray())
        b.putShort(0x102).putShort(16).putInt(el).putInt(1).putInt(-1)
        b.putInt(-1).putInt(2).putShort(0x14).putShort(0x14).putShort(2).putShort(0).putShort(0).putShort(0)
        // versionCode: integer
        b.putInt(-1).putInt(0).putInt(-1).putShort(8).put(0).put(0x10).putInt(code)
        // versionName: string
        b.putInt(-1).putInt(1).putInt(3).putShort(8).put(0).put(0x03).putInt(3)
        return b.array()
    }

    private fun apk(manifest: ByteArray, deflate: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("classes.dex").apply { method = ZipEntry.DEFLATED }); z.write(ByteArray(5000) { it.toByte() }); z.closeEntry()
            val e = ZipEntry("AndroidManifest.xml")
            if (deflate) e.method = ZipEntry.DEFLATED
            else { e.method = ZipEntry.STORED; e.size = manifest.size.toLong(); e.compressedSize = e.size; e.crc = java.util.zip.CRC32().also { it.update(manifest) }.value }
            z.putNextEntry(e); z.write(manifest); z.closeEntry()
            z.putNextEntry(ZipEntry("res/other.bin")); z.write(ByteArray(300)); z.closeEntry()
        }
        return out.toByteArray()
    }

    private fun source(data: ByteArray) = object : RangeSource {
        override val length = data.size.toLong()
        override fun read(offset: Long, count: Int) = data.copyOfRange(offset.toInt(), offset.toInt() + count)
    }

    @Test fun manifestVersion() {
        assertEquals(ApkVersion("4.9.1.85", 123456), UpdateInfo.parseManifestVersion(manifest(123456, "4.9.1.85")))
    }

    @Test fun versionFromDeflatedAndStoredApk() {
        for (deflate in listOf(true, false))
            assertEquals(ApkVersion("1.2.3", 7), UpdateInfo.readApkVersion(source(apk(manifest(7, "1.2.3"), deflate))))
    }

    @Test fun unreadableApkGivesNull() {
        assertNull(UpdateInfo.readApkVersion(source(ByteArray(100))))
        assertNull(UpdateInfo.parseManifestVersion(byteArrayOf(1, 2, 3)))
    }

    private val json = """[
        {"sha":"b2","commit":{"committer":{"date":"2026-11-24T21:10:23Z"},"message":"update android\n\nlong body"}},
        {"sha":"a1","commit":{"committer":{"date":"2026-11-20T23:16:12Z"},"message":"older"}}]"""

    @Test fun parsesCommitsWithFirstLineOnly() {
        val c = UpdateInfo.parseCommits(json)
        assertEquals(listOf(Commit("b2", "2026-11-24T21:10:23Z", "update android"), Commit("a1", "2026-11-20T23:16:12Z", "older")), c)
    }

    @Test fun changelogOnlyShowsCommitsNewerThanInstalled() {
        val c = UpdateInfo.parseCommits(json)
        assertEquals(listOf("b2"), UpdateInfo.changelog(c, "2026-11-20T23:16:12Z").map { it.sha })
        assertEquals(listOf("b2", "a1"), UpdateInfo.changelog(c, null).map { it.sha })
        assertEquals(1, UpdateInfo.changelog(c, null, max = 1).size)
    }

    @Test fun shortDate() {
        assertEquals("2026-11-24 21:10", UpdateInfo.shortDate("2026-11-24T21:10:23Z"))
    }

    @Test fun nextRunIsTodayOrTomorrow() {
        fun cal(h: Int, m: Int) = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 29, h, m, 0); set(Calendar.MILLISECOND, 0) }
        assertEquals(60 * 60_000L, UpdateInfo.delayUntilNext(4, 0, cal(3, 0)))
        assertEquals(23 * 60 * 60_000L, UpdateInfo.delayUntilNext(3, 0, cal(4, 0)))
        assertEquals(24 * 60 * 60_000L, UpdateInfo.delayUntilNext(3, 0, cal(3, 0)))
    }
}
