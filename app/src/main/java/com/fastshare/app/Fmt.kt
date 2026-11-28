package com.fastshare.app

import java.util.Locale

/** Small formatting helpers shared by the screens. Pure Kotlin. */
object Fmt {
    fun bytes(b: Long): String {
        if (b < 1024) return "$b B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = b.toDouble()
        var i = -1
        do {
            v /= 1024
            i++
        } while (v >= 1024 && i < units.lastIndex)
        return String.format(Locale.US, "%.1f %s", v, units[i])
    }

    fun speed(bps: Long): String = bytes(bps) + "/s"

    fun duration(secs: Long): String = when {
        secs < 60 -> "${secs}s"
        secs < 3600 -> String.format(Locale.US, "%d:%02d min", secs / 60, secs % 60)
        else -> String.format(Locale.US, "%d:%02d h", secs / 3600, (secs % 3600) / 60)
    }

    fun ago(then: Long, now: Long = System.currentTimeMillis()): String {
        val s = ((now - then) / 1000).coerceAtLeast(0)
        return when {
            s < 45 -> "just now"
            s < 3600 -> "${(s / 60).coerceAtLeast(1)} min ago"
            s < 86400 -> "${s / 3600} h ago"
            s < 86400 * 2 -> "yesterday"
            else -> "${s / 86400} days ago"
        }
    }

    enum class Kind { IMAGE, VIDEO, AUDIO, APP, DOC, ARCHIVE, OTHER }

    fun kind(name: String): Kind {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "svg", "raw", "dng" -> Kind.IMAGE
            "mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v", "ts" -> Kind.VIDEO
            "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus" -> Kind.AUDIO
            "apk", "apks", "xapk", "aab" -> Kind.APP
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "epub" -> Kind.DOC
            "zip", "rar", "7z", "tar", "gz" -> Kind.ARCHIVE
            else -> Kind.OTHER
        }
    }
}
