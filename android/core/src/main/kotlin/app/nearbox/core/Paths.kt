package app.nearbox.core

/** Safe names (protocol section 6) and no-overwrite naming (section 7). */
object SafePaths {
    private val RESERVED = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).map { "COM$it" } + (1..9).map { "LPT$it" }

    private fun utf8Len(s: String) = s.toByteArray(Charsets.UTF_8).size

    private fun fixComponent(c: String): String {
        val sb = StringBuilder()
        for (ch in c) {
            sb.append(if (ch.code < 0x20 || ch.code == 0x7f || "<>:\"|?*".indexOf(ch) >= 0) '_' else ch)
        }
        var s = sb.toString().trimEnd('.', ' ')
        if (s.isEmpty()) s = "_"
        val base = s.substringBefore('.').map { if (it in 'a'..'z') it - 32 else it }.joinToString("")
        if (base in RESERVED) s = "_$s"
        if (utf8Len(s) > 255) {
            val d = s.lastIndexOf('.')
            val ext = if (d > 0 && utf8Len(s.substring(d)) <= 32) s.substring(d) else ""
            var stem = s.substring(0, s.length - ext.length)
            while (utf8Len(stem + ext) > 255) {
                // drop one code point (keep surrogate pairs together)
                val cut = if (stem.length >= 2 && Character.isLowSurrogate(stem.last())) 2 else 1
                stem = stem.substring(0, stem.length - cut)
            }
            s = stem + ext
        }
        return s
    }

    /** The safe relative path, or null if the path must be rejected. */
    fun sanitize(path: String): String? {
        if (path.isEmpty() || utf8Len(path) > 4096) return null
        val p = path.replace('\\', '/')
        if (p.startsWith("/") || (p.length >= 2 && p[0].isAsciiLetter() && p[1] == ':')) return null
        val parts = ArrayList<String>()
        for (comp in p.split('/')) {
            when (comp) {
                "", "." -> continue
                ".." -> return null
                else -> parts.add(comp)
            }
        }
        if (parts.isEmpty() || parts.size > 64) return null
        return parts.joinToString("/") { fixComponent(it) }
    }

    private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'

    /** `photo.jpg` -> `photo (1).jpg` ... until [exists] says false. */
    fun uniqueName(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val d = name.lastIndexOf('.')
        val (stem, ext) = if (d > 0) name.substring(0, d) to name.substring(d) else name to ""
        var n = 1
        while (true) {
            val cand = "$stem ($n)$ext"
            if (!exists(cand)) return cand
            n++
        }
    }
}
