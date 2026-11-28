package com.fastshare.app

import java.io.File

/** One finished transfer (or a text message) shown in the Activity tab. */
data class HistoryItem(
    val time: Long,
    val name: String,
    val size: Long,
    val incoming: Boolean,
    val uri: String,      // where the saved file can be opened (empty if unknown)
    val text: String = "" // non-empty for text messages
) {
    val isText: Boolean get() = text.isNotEmpty()
}

/** Tiny tab-separated file store (newest first, capped). Pure Kotlin so it can be tested on a JVM. */
class HistoryStore(private val file: File, private val max: Int = 200) {
    private val items = ArrayList<HistoryItem>()

    init {
        load()
    }

    fun all(): List<HistoryItem> = items.toList()

    @Synchronized
    fun add(item: HistoryItem) {
        items.add(0, item)
        while (items.size > max) items.removeAt(items.lastIndex)
        save()
    }

    @Synchronized
    fun remove(item: HistoryItem) {
        if (items.remove(item)) save()
    }

    @Synchronized
    fun clear() {
        items.clear()
        save()
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "")

    private fun unesc(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun load() {
        items.clear()
        try {
            if (!file.exists()) return
            file.forEachLine { line ->
                val p = line.split("\t")
                if (p.size >= 6) {
                    val t = p[0].toLongOrNull() ?: return@forEachLine
                    items.add(
                        HistoryItem(t, unesc(p[1]), p[2].toLongOrNull() ?: 0, p[3] == "1", unesc(p[4]), unesc(p[5]))
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun save() {
        try {
            val tmp = File(file.path + ".tmp")
            tmp.bufferedWriter().use { w ->
                for (i in items) {
                    w.write("${i.time}\t${esc(i.name)}\t${i.size}\t${if (i.incoming) 1 else 0}\t${esc(i.uri)}\t${esc(i.text)}\n")
                }
            }
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (_: Exception) {
        }
    }
}
