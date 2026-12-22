package sh.brf.filex.transfer

import android.content.Context
import sh.brf.filex.sync.PrefsStore

/** What holds for every background transfer on this phone, of every account. */
object BackgroundOptions {
    private fun prefs(context: Context) = PrefsStore(context, "filex.background")

    /** Folder sync, uploads and the camera backup only on a network that is not metered. */
    fun wifiOnly(context: Context): Boolean = prefs(context).get("wifiOnly") == "1"

    fun setWifiOnly(context: Context, on: Boolean) = prefs(context).put(mapOf("wifiOnly" to if (on) "1" else null))
}
