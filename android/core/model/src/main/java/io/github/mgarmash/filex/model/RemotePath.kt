// Ported from BRF-Tech/filex v0.62.1 backend/internal/cliclient/path.go (MIT)
package io.github.mgarmash.filex.model

/** `storage://rel`, where [rel] has no leading/trailing `/` and never a `..` segment. */
data class RemotePath(val storage: String, val rel: String) {
    init {
        require(storage.isNotEmpty()) { "storage must not be empty" }
        require(!rel.startsWith("/") && !rel.endsWith("/")) { "rel must not start or end with '/'" }
        require(rel.split('/').none { it == ".." }) { "parent traversal is not allowed" }
    }

    val isRoot: Boolean
        get() = rel.isEmpty()

    /** Last path segment, or an empty string at the storage root. */
    val name: String
        get() = if (rel.isEmpty()) "" else rel.substringAfterLast('/')

    /** Parent directory; the storage root stays the root. */
    fun parent(): RemotePath {
        if (rel.isEmpty()) return this
        val parentRel = rel.substringBeforeLast('/', "")
        return RemotePath(storage, parentRel)
    }

    /** Appends one segment using Go `path.Join` semantics. */
    fun child(name: String): RemotePath {
        val joined = clean(if (rel.isEmpty()) name else "$rel/$name").trim('/')
        return RemotePath(storage, if (joined == ".") "" else joined)
    }

    override fun toString(): String = if (rel.isEmpty()) "$storage://" else "$storage://$rel"

    companion object {
        /** Parses `storage://relative/path`; throws [IllegalArgumentException] when invalid. */
        fun parse(raw: String): RemotePath {
            val index = raw.indexOf("://")
            require(index > 0) { "bad remote path \"$raw\": want storage://path" }
            val storage = raw.substring(0, index)
            var rel = raw.substring(index + 3).trim('/')
            require(rel.split('/').none { it == ".." }) {
                "bad remote path \"$raw\": parent traversal not allowed"
            }
            if (rel.isNotEmpty()) {
                rel = clean(rel).trim('/')
                if (rel == ".") rel = ""
            }
            return RemotePath(storage, rel)
        }

        /** Lexical cleanup with the same result as Go `path.Clean`. */
        private fun clean(path: String): String {
            if (path.isEmpty()) return "."
            val absolute = path.startsWith('/')
            val segments = mutableListOf<String>()
            for (segment in path.split('/')) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> {
                        if (segments.isNotEmpty() && segments.last() != "..") {
                            segments.removeAt(segments.lastIndex)
                        } else if (!absolute) {
                            segments.add(segment)
                        }
                    }
                    else -> segments.add(segment)
                }
            }
            val joined = segments.joinToString("/")
            return when {
                absolute && joined.isEmpty() -> "/"
                absolute -> "/$joined"
                joined.isEmpty() -> "."
                else -> joined
            }
        }
    }
}
