package sh.brf.filex.transfer

/** The name a file gets in a server folder that may already have one like it. */
object Names {
    sealed interface Choice {
        /** Free: upload under it. */
        data class Use(val name: String) : Choice

        /** The same bytes are there under this name already: nothing to send. */
        data class There(val name: String) : Choice
    }

    /**
     * [wanted], or `name (1).ext`, `name (2).ext`, ... Never over a file that
     * is there. A file of the same size is the same one only when the server
     * knows its SHA-256 and it is ours ([sha256], computed only then). An older
     * server does not say one: with [trustSize] (the backup, whose folder holds
     * this phone's own photos) the same name and size are then enough, so a
     * reinstalled app does not send the whole camera roll a second time.
     */
    fun choose(wanted: String, size: Long, entries: Map<String, Existing>, trustSize: Boolean = false, sha256: () -> String): Choice {
        val taken = entries.entries.associate { it.key.lowercase() to it.value }
        var ours: String? = null
        for (n in 0..MAX) {
            val name = numbered(wanted, n)
            val there = taken[name.lowercase()] ?: return Choice.Use(name)
            if (there.dir || there.size != size) continue
            if (there.sha256 == null) {
                if (trustSize) return Choice.There(name)
            } else {
                val mine = ours ?: sha256().also { ours = it }
                if (there.sha256.equals(mine, ignoreCase = true)) return Choice.There(name)
            }
        }
        return Choice.Use(numbered(wanted, (System.currentTimeMillis() / 1000).toInt()))
    }

    fun numbered(name: String, n: Int): String {
        if (n == 0) return name
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
    }

    /** One path segment with no control characters; never empty. */
    fun clean(raw: String?, fallback: String): String {
        val leaf = raw.orEmpty().replace('\\', '/').substringAfterLast('/').filterNot { it.isISOControl() }.trim()
        return if (leaf.isEmpty() || leaf == "." || leaf == "..") fallback else leaf
    }

    private const val MAX = 200
}
