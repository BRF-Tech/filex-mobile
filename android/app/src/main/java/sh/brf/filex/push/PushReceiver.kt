package sh.brf.filex.push

import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/** What the UnifiedPush distributor says to the app, by way of the connector library. */
class PushReceiver : PushService() {
    private val center get() = PushCenter.get(this)

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) = center.newEndpoint(endpoint, instance)

    override fun onMessage(message: PushMessage, instance: String) {
        // Not encrypted for this registration: not from the person's server.
        if (!message.decrypted) return
        PushedNews.parse(message.content)?.let { center.show(instance, it) }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) = center.lost(instance)

    override fun onUnregistered(instance: String) = center.lost(instance)
}
