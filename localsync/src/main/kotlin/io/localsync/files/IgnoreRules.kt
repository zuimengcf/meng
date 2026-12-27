package io.localsync.files

class IgnoreRules(lines: List<String>, private val metaDir: String = META_DIR) {
    private data class Rule(val regex: Regex, val negate: Boolean)

    private val rules: List<Rule> = lines.mapNotNull { raw ->
        var l = raw.trim()
        if (l.isEmpty() || l.startsWith("#")) return@mapNotNull null
        val neg = l.startsWith("!")
        if (neg) l = l.substring(1)
        val anchored = l.startsWith("/")
        l = l.trimStart('/').trimEnd('/')
        if (l.isEmpty()) return@mapNotNull null
        val body = glob(l)
        val prefix = if (anchored) "^" else "^(?:.*/)?"
        Rule(Regex("$prefix$body(?:/.*)?$"), neg)
    }

    fun isIgnored(path: String): Boolean {
        if (isBuiltin(path, metaDir)) return true
        var ignored = false
        for (r in rules) if (r.regex.matches(path)) ignored = !r.negate
        return ignored
    }

    companion object {
        const val FILE = ".localsyncignore"
        const val TMP_PREFIX = ".lstmp-"
        const val META_DIR = ".localsync"

        val EMPTY = IgnoreRules(emptyList())

        fun isBuiltin(path: String, metaDir: String = META_DIR): Boolean {
            val name = path.substringAfterLast('/')
            return name.startsWith(TMP_PREFIX) || path == metaDir || path.startsWith("$metaDir/")
        }

        /** Built-in ignore rules for a single metadata directory name. */
        fun isBuiltinMeta(name: String, metaDir: String): Boolean = name == metaDir

        private fun glob(p: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < p.length) {
                val c = p[i]
                when {
                    c == '*' && i + 1 < p.length && p[i + 1] == '*' -> {
                        if (i + 2 < p.length && p[i + 2] == '/') { sb.append("(?:.*/)?"); i += 3; continue }
                        sb.append(".*"); i += 2; continue
                    }
                    c == '*' -> sb.append("[^/]*")
                    c == '?' -> sb.append("[^/]")
                    else -> sb.append(Regex.escape(c.toString()))
                }
                i++
            }
            return sb.toString()
        }
    }
}
