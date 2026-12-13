// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.regex.Pattern

/** Local on-demand parser of named crash_report lines from ikernel.log. */
object AppCrashes {
    const val LIMIT = 256 * 1024
    const val GROUPS = 12

    data class Entry(
        val extension: Boolean,
        val process: String,
        val signal: String,
        var count: Int = 0
    )

    private const val WORD = "(?:0|0x[0-9a-f]{1,16})"
    private const val UUID = "[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    private const val BUNDLE = "[^/\\p{Cntrl}]{1,128}"
    private val CRASH = Pattern.compile(
        "ikernel: guest (fault|breakpoint \\(brk\\)|illegal instruction) \\(" +
            "(?:/Applications|/System/Applications|/(?:private/)?var/containers/Bundle/Application/$UUID)" +
            "/($BUNDLE)\\.app/(?:PlugIns/($BUNDLE)\\.appex/)?" +
            "([A-Za-z][A-Za-z0-9_ -]{0,63}) pid [1-9][0-9]{0,9}\\): signal (4|5|7|8|11)" +
            " code -?[0-9]{1,10} pc $WORD lr $WORD sp $WORD fault $WORD"
    )
    private val IDENTIFIER = Pattern.compile("0[xX]|[0-9]{7}|[0-9a-fA-F]{12}")

    private fun signal(reason: String, number: String): String? {
        if (reason == "breakpoint (brk)") return if (number == "5") "SIGTRAP" else null
        if (reason == "illegal instruction") return if (number == "4") "SIGILL" else null
        return when (number) {
            "7" -> "SIGBUS"
            "8" -> "SIGFPE"
            "11" -> "SIGSEGV"
            else -> null
        }
    }

    private fun count(line: String, groups: LinkedHashMap<String, Entry>) {
        val m = CRASH.matcher(line)
        if (!m.matches()) return
        val extension = m.group(3) != null
        val name = m.group(4) ?: return
        val expectedBundle = m.group(if (extension) 3 else 2)
        if (name != expectedBundle || name.endsWith(" ") || IDENTIFIER.matcher(name).find()) return
        val sig = signal(m.group(1) ?: return, m.group(5) ?: return) ?: return
        val key = (if (extension) "e" else "a") + name + "/" + sig
        val e = groups.getOrPut(key) { Entry(extension, name, sig) }
        e.count++
    }

    @Throws(IOException::class)
    fun read(log: File): List<Entry> {
        if (Files.notExists(log.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        if (!Files.isRegularFile(log.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException()
        val tail: ByteArray
        Files.newByteChannel(log.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
            val size = ch.size()
            val length = minOf(size, LIMIT.toLong()).toInt()
            val from = size - length
            tail = ByteArray(length + 1)
            if (from == 0L) tail[0] = '\n'.code.toByte()
            ch.position(maxOf(0L, from - 1))
            val bytes = ByteBuffer.wrap(tail)
            if (from == 0L) bytes.position(1)
            while (bytes.hasRemaining()) if (ch.read(bytes) <= 0) throw IOException()
        }

        val groups = LinkedHashMap<String, Entry>(16, 0.75f, true)
        var start = -1
        for (i in tail.indices) {
            if (tail[i] != '\n'.code.toByte()) continue
            if (start >= 0 && i > start && i - start <= 1400 && tail[start] == 'i'.code.toByte()) {
                count(String(tail, start, i - start, StandardCharsets.UTF_8), groups)
            }
            start = i + 1
        }
        val recent = groups.values.toMutableList().apply { reverse() }
        return recent.subList(0, minOf(GROUPS, recent.size))
    }
}
