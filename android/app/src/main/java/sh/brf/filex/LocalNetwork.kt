package sh.brf.filex

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import sh.brf.filex.transfer.BackgroundNotifier

/** The server is on the local network, and Android keeps the app from it. */
class LocalNetworkException : IOException("the local network is not allowed")

/**
 * Android 17's local network permission, for a server at home or in the
 * office. Without it Android drops the app's connections to such an address
 * and they end as a timeout, the WebView's too (scripts/local-network-test.mjs
 * measures it). Before Android 17 there is nothing to ask and [blocked] is
 * always false; so it is for a server on the internet, or behind a VPN.
 *
 * The page asks, with its reason first (src/local-network.ts). Work in the
 * background cannot ask: it stops without trying ([stops]), says so once, and
 * goes on when the permission is there again ([regained]).
 */
object LocalNetwork {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    /** Why a folder's sync or a backup stopped, as the page reads it. */
    const val REASON = "local-network"
    private const val TAG = "local-network"
    private const val PREFS = "filex.local-network"
    /** The accounts whose work waits for the permission. */
    private const val HELD = "accounts"
    private const val LOOKUP_SECONDS = 10L

    fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /**
     * Whether Android keeps the app from [server] now. Looks its name up, for
     * at most [seconds]: never on the main thread.
     */
    @JvmOverloads
    fun blocked(context: Context, server: String, seconds: Long = LOOKUP_SECONDS): Boolean {
        if (Build.VERSION.SDK_INT < 37 || allowed(context)) return false
        val host = runCatching { URI(server).host }.getOrNull()?.trim('[', ']')?.trimEnd('.') ?: return false
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork
        // The phone's own hotspot is no active network, and the server can still be on it.
        if (network == null && !hasLocalInterface()) return false
        val capabilities = network?.let(manager::getNetworkCapabilities)
        val link = network?.let(manager::getLinkProperties)
        val addresses = lookUp(host, seconds)
        // A .local name is found on the local network itself, which already takes the permission.
        if (addresses.isEmpty()) return host.endsWith(".local", ignoreCase = true)
        return addresses.any { staysLocal(it, capabilities, link) }
    }

    private fun hasLocalInterface(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .any { it.isUp && !it.isLoopback && it.inetAddresses.asSequence().any { address -> address.isSiteLocalAddress } }
    }.getOrDefault(false)

    /**
     * For work of [account] in the background: [blocked], and then the person
     * is told, once until it is allowed again. An account whose server is
     * reached another way meanwhile waits no longer.
     */
    fun stops(context: Context, account: String, server: String): Boolean {
        if (!blocked(context, server)) {
            // Allowed again is [regained]'s to find: it starts all that waits, not this account alone.
            if (!allowed(context)) forget(context, account)
            return false
        }
        val before = change(context) { it + account }
        if (before.isNotEmpty()) return true
        BackgroundNotifier(context).also { it.channels() }.outcome(
            TAG, Words.text(context, R.string.local_network_title), Words.text(context, R.string.local_network_text),
            R.string.local_network_title, needsPerson = true,
        )
        return true
    }

    /** True once after the permission came back to work that [stops] had stopped. */
    fun regained(context: Context): Boolean {
        if (!allowed(context)) return false
        if (change(context) { emptySet() }.isEmpty()) return false
        BackgroundNotifier(context).outcomeGone(TAG)
        return true
    }

    /** Nothing of [account] waits any more, or it left the phone: with the last one the notification goes. */
    fun forget(context: Context, account: String) {
        val before = change(context) { it - account }
        if (before == setOf(account)) BackgroundNotifier(context).outcomeGone(TAG)
    }

    /** The accounts that wait, changed; returns them as they were. */
    @Synchronized
    private fun change(context: Context, to: (Set<String>) -> Set<String>): Set<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val before = prefs.getStringSet(HELD, null).orEmpty().toSet()
        val after = to(before)
        if (after != before) prefs.edit().putStringSet(HELD, after).commit()
        return before
    }

    private fun lookUp(host: String, seconds: Long): List<InetAddress> {
        val task = FutureTask { InetAddress.getAllByName(host).toList() }
        Thread(task, "filex-lookup").apply { isDaemon = true }.start()
        return runCatching { task.get(seconds, TimeUnit.SECONDS) }.getOrDefault(emptyList())
    }

    /**
     * Whether Android guards the way to [address]. A VPN's is free. Mobile
     * data is not, for a private address (measured on Android 17), but the
     * addresses its own link names are the operator's, not a neighbour's.
     */
    @RequiresApi(37)
    private fun staysLocal(address: InetAddress, capabilities: NetworkCapabilities?, link: LinkProperties?): Boolean {
        val routes = link?.routes.orEmpty().filter { it.matches(address) }
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            val route = routes.maxByOrNull { it.destination.prefixLength }
            // An address the VPN leaves alone goes out on the network under it.
            return (route == null || route.type != RouteInfo.RTN_UNICAST) && isPrivate(address)
        }
        if (isPrivate(address)) return true
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) return false
        // An address without a router in between is a neighbour, also when it is a public one (IPv6).
        return !address.isLoopbackAddress && routes.any { !it.hasGateway() && !it.isDefaultRoute }
    }

    /** The ranges that lead to a local network: private, link-local, carrier-grade NAT, unique local. This phone itself is none. */
    fun isPrivate(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isAnyLocalAddress) return false
        if (address.isSiteLocalAddress || address.isLinkLocalAddress) return true
        val bytes = address.address.map { it.toInt() and 0xFF }
        return if (bytes.size == 4) bytes[0] == 100 && bytes[1] in 64..127 else bytes[0] and 0xFE == 0xFC
    }
}
