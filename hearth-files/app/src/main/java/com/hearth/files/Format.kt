package com.hearth.files

import java.text.DateFormat
import java.util.Date
import java.util.Locale

enum class Kind(val label: String, val icon: Int) {
    VIDEO("Videos", R.drawable.ic_video), IMAGE("Photos", R.drawable.ic_image),
    AUDIO("Music", R.drawable.ic_music), DOC("Documents", R.drawable.ic_doc),
    APK("App installers", R.drawable.ic_apk), ZIP("Zip files", R.drawable.ic_zip), OTHER("Other", R.drawable.ic_file);

    companion object {
        private val map = HashMap<String, Kind>().apply {
            "mp4 mkv avi mov webm m4v ts m2ts mts 3gp mpg mpeg flv wmv ogv vob".split(" ").forEach { put(it, VIDEO) }
            "jpg jpeg png gif webp bmp heic heif avif".split(" ").forEach { put(it, IMAGE) }
            "mp3 m4a aac flac wav ogg opus oga amr mid mka wma ac3 aiff".split(" ").forEach { put(it, AUDIO) }
            ("pdf txt md log csv json xml html htm ini conf cfg nfo srt vtt ass ssa sub m3u m3u8 yml yaml " +
                "doc docx xls xlsx ppt pptx odt ods odp rtf epub").split(" ").forEach { put(it, DOC) }
            put("apk", APK)
            "zip jar cbz".split(" ").forEach { put(it, ZIP) }
        }
        private val text = "txt md log csv json xml html htm ini conf cfg nfo srt vtt ass ssa sub m3u m3u8 yml yaml".split(" ").toSet()
        fun ext(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        fun of(name: String) = map[ext(name)] ?: OTHER
        fun isText(name: String) = ext(name) in text
    }
}

object Format {
    fun size(b: Long): String {
        if (b < 1024) return "$b B"
        var v = b / 1024.0; var i = 0
        while (v >= 1024 && i < 3) { v /= 1024; i++ }
        return String.format(Locale.US, if (v >= 100) "%.0f %s" else "%.1f %s", v, arrayOf("KB", "MB", "GB", "TB")[i])
    }
    fun date(t: Long): String = if (t <= 0) "" else DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(t))
    fun count(n: Int, one: String) = if (n == 1) "1 $one" else "$n ${one}s"
}

/** Sorts "Episode 2" before "Episode 10". */
object Natural : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            if (a[i] in '0'..'9' && b[j] in '0'..'9') {
                var x = i; while (x < a.length && a[x] in '0'..'9') x++
                var y = j; while (y < b.length && b[y] in '0'..'9') y++
                val m = a.substring(i, x).trimStart('0'); val n = b.substring(j, y).trimStart('0')
                if (m.length != n.length) return m.length - n.length
                m.compareTo(n).let { if (it != 0) return it }
                i = x; j = y
            } else {
                val c = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        val rest = (a.length - i) - (b.length - j)
        return if (rest != 0) rest else a.compareTo(b)
    }
}

enum class Sort(val label: String) { NAME("Name"), NEWEST("Newest first"), LARGEST("Largest first"), TYPE("Type");
    fun <T : Node> apply(l: List<T>): List<T> {
        val byName = Comparator<Node> { x, y -> Natural.compare(x.name, y.name) }
        val c: Comparator<Node> = when (this) {
            NAME -> byName
            NEWEST -> compareByDescending<Node> { it.modified }.then(byName)
            LARGEST -> compareByDescending<Node> { it.size }.then(byName)
            TYPE -> compareBy<Node> { Kind.ext(it.name) }.then(byName)
        }
        return l.sortedWith(compareByDescending<Node> { it.isDir }.then(c))
    }
}
