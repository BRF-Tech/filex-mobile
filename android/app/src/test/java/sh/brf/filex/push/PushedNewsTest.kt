package sh.brf.filex.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PushedNewsTest {
    private fun parse(text: String) = PushedNews.parse(text.toByteArray(Charsets.UTF_8))

    @Test
    fun theServersMessageIsRead() {
        assertEquals(
            PushedNews(12, "Ada dosya paylaştı", "Bütçe.xlsx", "share-1", again = true),
            parse("""{"v":1,"id":12,"title":"Ada dosya paylaştı","body":"Bütçe.xlsx","tag":"share-1","renotify":true}"""),
        )
        // A summary has no id of its own.
        assertEquals(PushedNews(0, "3 yeni bildirim", "", "", again = false), parse("""{"v":1,"title":"3 yeni bildirim"}"""))
    }

    @Test
    fun anythingElseShowsNothing() {
        for (text in listOf("", "hello", "[]", "{}", """{"title":"","body":" "}""")) assertNull(text, parse(text))
    }
}
