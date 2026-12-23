package sh.brf.filex.push

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** What the server pushes: `{"v":1,"id":7,"title":...,"body":...,"tag":...,"renotify":...}`, in the person's language. */
data class PushedNews(val id: Long, val title: String, val body: String, val tag: String, val again: Boolean) {
    companion object {
        /** Null for anything that is not one of the server's (nothing is shown then). */
        fun parse(content: ByteArray): PushedNews? = runCatching {
            val json = Json.parseToJsonElement(content.toString(Charsets.UTF_8)) as JsonObject
            fun text(name: String) = (json[name] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
            val title = text("title")
            val body = text("body")
            if (title.isEmpty() && body.isEmpty()) return null
            PushedNews(
                id = (json["id"] as? JsonPrimitive)?.longOrNull ?: 0L,
                title = title,
                body = body,
                tag = text("tag"),
                again = (json["renotify"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        }.getOrNull()
    }
}
