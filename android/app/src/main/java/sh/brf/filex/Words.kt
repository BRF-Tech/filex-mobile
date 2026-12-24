package sh.brf.filex

import android.app.NotificationManager
import android.content.Context
import android.content.res.Configuration
import android.icu.text.PluralRules
import java.util.Locale
import org.json.JSONObject
import sh.brf.filex.push.PushCenter
import sh.brf.filex.sync.SyncNotifier
import sh.brf.filex.transfer.BackgroundNotifier

/**
 * The native side's own words (notifications, their channels, prompts), in
 * the language the app speaks (src/locale.ts). The page hands it over
 * ([speak]) and it is kept, so work in the background says the same with the
 * app closed.
 *
 * English and Turkish are in res/values; any other language comes from the
 * server's language pack, under the resource's own name after
 * "mobile.android.", with the names of its `<xliff:g id>` in braces. What a
 * pack lacks, leaves a name out of or says at far greater length is said in
 * English; the texts no pack may change never reach this side
 * (src/own-words.ts). Without a language the phone's counts, as
 * for any app; so it does for the few names Android itself reads from the
 * manifest (the share sheet's).
 */
object Words {
    private const val PREFS = "filex.language"

    @JvmStatic
    fun text(context: Context, id: Int): String = text(context, id, *emptyArray())

    /** [values]: what the text names, in the resource's order. */
    fun text(context: Context, id: Int, vararg values: Pair<String, Any>): String {
        val pack = pack(context)
        val own = pack.optString(context.resources.getResourceEntryName(id))
        if (own.isNotEmpty() && fits(own, english(context).getString(id), values.map { it.first })) return fill(own, values)
        val all = spoken(context)
        if (values.isEmpty()) return all.getString(id)
        val text = all.getString(id)
        return all.getString(id, *values.map { (_, value) -> if (value is String) apart(value, text) else value }.toTypedArray())
    }

    /** A text with a number, `{n}` in a pack; its language has the plural forms. */
    fun count(context: Context, id: Int, n: Int): String {
        val pack = pack(context)
        val name = context.resources.getResourceEntryName(id)
        val form = PluralRules.forLocale(Locale.forLanguageTag(code(context).ifEmpty { "en" })).select(n.toDouble())
        val english = english(context).resources.getQuantityString(id, 2)
        // "One file", "two files": such a form may say its number in words.
        val named = if (form in setOf("zero", "one", "two")) emptyList() else listOf("n")
        val own = pack.optString("${name}_$form").takeIf { it.isNotEmpty() && fits(it, english, named) }
            ?: pack.optString(name).takeIf { it.isNotEmpty() && fits(it, english, listOf("n")) }
        if (own != null) return fill(own, arrayOf("n" to n))
        return spoken(context).resources.getQuantityString(id, n, n)
    }

    /** From now on this language; "" is the phone's. The channels Android's settings list are named again. */
    @JvmStatic
    fun speak(context: Context, code: String, strings: JSONObject) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val texts = strings.toString()
        if (code == prefs.getString("code", "") && texts == prefs.getString("strings", "{}")) return
        prefs.edit().putString("code", code).putString("strings", texts).commit()
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(SyncNotifier.PROBLEMS) != null) SyncNotifier(context).channels()
        if (manager.getNotificationChannel(BackgroundNotifier.PROBLEMS) != null) BackgroundNotifier(context).channels()
        if (manager.getNotificationChannel(PushCenter.CHANNEL) != null) PushCenter.get(context).channel()
    }

    private fun code(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("code", "").orEmpty()

    private fun pack(context: Context): JSONObject =
        runCatching { JSONObject(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("strings", "{}").orEmpty()) }
            .getOrDefault(JSONObject())

    /** The app's own resources in the spoken language, whatever the phone's is. */
    private fun spoken(context: Context): Context {
        val code = code(context)
        if (code.isEmpty()) return context
        // Values without a folder of their own are English: a language that has none is asked for by that name.
        return said(context, if (code == "tr") "tr" else "en")
    }

    private fun english(context: Context): Context = said(context, "en")

    private fun said(context: Context, language: String): Context =
        context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) })

    /** Whether a pack's text may stand for this English one (src/pack-texts.ts has the page's rule). */
    internal fun fits(text: String, english: String, names: List<String>): Boolean =
        text.length <= english.length * 4 + 100 && names.all { "{$it}" in text }

    /** A name inside a text that reads the other way: kept in one piece, so neither turns the other. */
    internal fun apart(value: String, text: String): String =
        if (TURNS.containsMatchIn(value) || TURNS.containsMatchIn(text)) "\u2068${value.replace(STEERS, "")}\u2069" else value

    private val STEERS = Regex("[\u202A-\u202E\u2066-\u2069]")
    private val TURNS = Regex("[\u0590-\u08FF\u202A-\u202E\u2066-\u2069\uFB1D-\uFDFF\uFE70-\uFEFC]")

    internal fun fill(text: String, values: Array<out Pair<String, Any>>): String =
        values.fold(text) { said, (name, value) -> said.replace("{$name}", if (value is String) apart(value, text) else value.toString()) }
}
