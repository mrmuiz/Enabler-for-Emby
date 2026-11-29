package com.discover.embypatcher

import org.json.JSONArray
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.zip.Inflater

/** One commit of the Emby.Releases android/ folder: what the changelog is made of. */
data class Commit(val sha: String, val date: String, val message: String)

/** Version read from an APK's AndroidManifest.xml. */
data class ApkVersion(val name: String?, val code: Long?)

/** Random access to a file that is too big to download just to read its version (an HTTP range reader in the app). */
interface RangeSource {
    val length: Long
    fun read(offset: Long, count: Int): ByteArray
}

/** Pure JVM logic (no Android dependencies), so it can be unit tested outside the app. */
object UpdateInfo {

    /** Commits from the GitHub commits API, newest first. The message is cut at the first line. */
    fun parseCommits(json: String): List<Commit> {
        val arr = JSONArray(json)
        val out = ArrayList<Commit>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val commit = o.optJSONObject("commit") ?: continue
            val date = commit.optJSONObject("committer")?.optString("date").orEmpty()
                .ifEmpty { commit.optJSONObject("author")?.optString("date").orEmpty() }
            out.add(Commit(o.optString("sha"), date, commit.optString("message").lineSequence().firstOrNull().orEmpty().trim()))
        }
        return out
    }

    /**
     * The changelog: commits newer than the installed build (by commit date, ISO-8601 UTC so plain
     * string comparison works). Without a known installed date the newest [max] commits are shown.
     */
    fun changelog(commits: List<Commit>, installedDate: String?, max: Int = 10): List<Commit> {
        val newer = if (installedDate.isNullOrEmpty()) commits else commits.filter { it.date > installedDate }
        return newer.take(max)
    }

    /** "2026-11-24T21:10:23Z" -> "2026-11-24 21:10" (UTC); anything else is returned unchanged. */
    fun shortDate(iso: String): String =
        if (iso.length >= 16 && iso[10] == 'T') iso.substring(0, 10) + " " + iso.substring(11, 16) else iso

    /**
     * Version of the APK behind [src], read without downloading it: the zip end record and central directory
     * come from the end of the file, then only the compressed AndroidManifest.xml (a few KB). Null when anything
     * about that is unexpected; the caller then falls back to the commit date.
     */
    fun readApkVersion(src: RangeSource): ApkVersion? = try {
        val tailSize = minOf(src.length, 65557L).toInt()
        val tail = src.read(src.length - tailSize, tailSize)
        var p = tailSize - 22
        while (p >= 0 && !(tail[p] == 0x50.toByte() && tail[p + 1] == 0x4b.toByte() && tail[p + 2] == 5.toByte() && tail[p + 3] == 6.toByte())) p--
        if (p < 0) null else {
            val e = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
            val count = e.getShort(p + 10).toInt() and 0xFFFF
            val cdSize = e.getInt(p + 12)
            val cdOff = e.getInt(p + 16).toLong() and 0xFFFFFFFFL
            if (cdSize <= 0 || cdOff + cdSize > src.length) null else {
                val cd = src.read(cdOff, cdSize)
                val b = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
                var o = 0
                var result: ApkVersion? = null
                for (i in 0 until count) {
                    val method = b.getShort(o + 10).toInt() and 0xFFFF
                    val csize = b.getInt(o + 20).toLong() and 0xFFFFFFFFL
                    val nl = b.getShort(o + 28).toInt() and 0xFFFF
                    val el = b.getShort(o + 30).toInt() and 0xFFFF
                    val cl = b.getShort(o + 32).toInt() and 0xFFFF
                    val off = b.getInt(o + 42).toLong() and 0xFFFFFFFFL
                    if (String(cd, o + 46, nl, Charsets.UTF_8) == "AndroidManifest.xml") {
                        val lfh = ByteBuffer.wrap(src.read(off, 30)).order(ByteOrder.LITTLE_ENDIAN)
                        val dataStart = off + 30 + (lfh.getShort(26).toInt() and 0xFFFF) + (lfh.getShort(28).toInt() and 0xFFFF)
                        val raw = src.read(dataStart, csize.toInt())
                        val xml = if (method == 0) raw else inflate(raw)
                        result = parseManifestVersion(xml)
                        break
                    }
                    o += 46 + nl + el + cl
                }
                result
            }
        }
    } catch (_: Exception) { null }

    private fun inflate(data: ByteArray): ByteArray {
        val inf = Inflater(true)
        try {
            inf.setInput(data)
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally { inf.end() }
    }

    /** Reads versionName / versionCode from the <manifest> element of a compiled (binary) AndroidManifest.xml. */
    fun parseManifestVersion(xml: ByteArray): ApkVersion? {
        val b = ByteBuffer.wrap(xml).order(ByteOrder.LITTLE_ENDIAN)
        if (xml.size < 8 || (b.getShort(0).toInt() and 0xFFFF) != 0x0003) return null
        var strings: List<String> = emptyList()
        var pos = (b.getShort(2).toInt() and 0xFFFF)
        while (pos + 8 <= xml.size) {
            val type = b.getShort(pos).toInt() and 0xFFFF
            val headerSize = b.getShort(pos + 2).toInt() and 0xFFFF
            val size = b.getInt(pos + 4)
            if (size <= 0) return null
            when (type) {
                0x0001 -> strings = readStringPool(b, pos)
                0x0102 -> {
                    val nameIdx = b.getInt(pos + 20)
                    if (strings.getOrNull(nameIdx) == "manifest") {
                        val attrStart = pos + 16 + (b.getShort(pos + 24).toInt() and 0xFFFF)
                        val attrSize = b.getShort(pos + 26).toInt() and 0xFFFF
                        val attrCount = b.getShort(pos + 28).toInt() and 0xFFFF
                        var name: String? = null
                        var code: Long? = null
                        for (i in 0 until attrCount) {
                            val a = attrStart + i * attrSize
                            val attrName = strings.getOrNull(b.getInt(a + 4))
                            val raw = b.getInt(a + 8)
                            val dataType = b.get(a + 15).toInt() and 0xFF
                            val data = b.getInt(a + 16)
                            when (attrName) {
                                "versionName" -> name = if (raw >= 0) strings.getOrNull(raw) else if (dataType == 0x03) strings.getOrNull(data) else null
                                "versionCode" -> code = data.toLong() and 0xFFFFFFFFL
                            }
                        }
                        return ApkVersion(name, code)
                    }
                }
            }
            if (headerSize <= 0) return null
            pos += size
        }
        return null
    }

    private fun readStringPool(b: ByteBuffer, pos: Int): List<String> {
        val count = b.getInt(pos + 8)
        val utf8 = (b.getInt(pos + 16) and 0x100) != 0
        val stringsStart = pos + b.getInt(pos + 20)
        val out = ArrayList<String>(count)
        for (i in 0 until count) {
            var p = stringsStart + b.getInt(pos + 28 + i * 4)
            if (utf8) {
                // Two lengths: characters, then bytes; each 1 byte, or 2 when the high bit of the first is set.
                p += if (b.get(p).toInt() and 0x80 != 0) 2 else 1
                val first = b.get(p).toInt() and 0xFF
                val lenBytes = if (first and 0x80 != 0) ((first and 0x7F) shl 8) or (b.get(p + 1).toInt() and 0xFF) else first
                p += if (first and 0x80 != 0) 2 else 1
                out.add(String(b.array(), p, lenBytes, Charsets.UTF_8))
            } else {
                var n = b.getShort(p).toInt() and 0xFFFF; p += 2
                if (n and 0x8000 != 0) { n = ((n and 0x7FFF) shl 16) or (b.getShort(p).toInt() and 0xFFFF); p += 2 }
                out.add(String(b.array(), p, n * 2, Charsets.UTF_16LE))
            }
        }
        return out
    }

    /** Milliseconds from [now] until the next [hour]:[minute] on the clock (always in the future, so up to 24 hours). */
    fun delayUntilNext(hour: Int, minute: Int, now: Calendar): Long {
        val next = now.clone() as Calendar
        next.set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
        next.set(Calendar.MINUTE, minute.coerceIn(0, 59))
        next.set(Calendar.SECOND, 0)
        next.set(Calendar.MILLISECOND, 0)
        if (!next.after(now)) next.add(Calendar.DAY_OF_YEAR, 1)
        return next.timeInMillis - now.timeInMillis
    }
}
