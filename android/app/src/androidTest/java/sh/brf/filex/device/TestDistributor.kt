package sh.brf.filex.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * A stand-in UnifiedPush distributor in the tests' own APK (as ntfy or Sunup
 * is on a phone): a registration is answered with an address that carries its
 * token, so PushTest can play the push server and send to it.
 */
class TestDistributor : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra("token") ?: return
        val app = intent.getStringExtra("application") ?: APP
        when (intent.action) {
            "org.unifiedpush.android.distributor.REGISTER" ->
                context.sendBroadcast(
                    Intent("org.unifiedpush.android.connector.NEW_ENDPOINT").setPackage(app)
                        .putExtra("token", token)
                        .putExtra("endpoint", ENDPOINT + token),
                )
            "org.unifiedpush.android.distributor.UNREGISTER" ->
                context.sendBroadcast(Intent("org.unifiedpush.android.connector.UNREGISTERED").setPackage(app).putExtra("token", token))
        }
    }

    companion object {
        const val APP = "sh.brf.filex"
        const val ENDPOINT = "https://push.example.org/up/"
    }
}
