package sh.brf.filex

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import androidx.annotation.RequiresApi
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import sh.brf.filex.transfer.BackgroundNotifier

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
    private const val HELD = "held"
    private const val LOOKUP_SECONDS = 10L

    fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Whether Android keeps the app from [server] now. Looks its name up: never on the main thread. */
    fun blocked(context: Context, server: String): Boolean {
        if (Build.VERSION.SDK_INT < 37 || allowed(context)) return false
        val host = runCatching { URI(server).host }.getOrNull()?.trim('[', ']')?.trimEnd('.') ?: return false
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network)
        val link = manager.getLinkProperties(network)
        val addresses = lookUp(host)
        // A .local name is found on the local network itself, which already takes the permission.
        if (addresses.isEmpty()) return host.endsWith(".local", ignoreCase = true)
        return addresses.any { staysLocal(it, capabilities, link) }
    }

    /** For work in the background: [blocked], and then the person is told, once until it is allowed again. */
    fun stops(context: Context, server: String): Boolean {
        if (!blocked(context, server)) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        synchronized(this) {
            if (prefs.getBoolean(HELD, false)) return true
            prefs.edit().putBoolean(HELD, true).commit()
        }
        BackgroundNotifier(context).also { it.channels() }.outcome(
            TAG, context.getString(R.string.local_network_title), context.getString(R.string.local_network_text),
            R.string.local_network_title, needsPerson = true,
        )
        return true
    }

    /** True once after the permission came back to work that [stops] had stopped. */
    fun regained(context: Context): Boolean {
        if (!allowed(context)) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        synchronized(this) {
            if (!prefs.getBoolean(HELD, false)) return false
            prefs.edit().remove(HELD).commit()
        }
        BackgroundNotifier(context).outcomeGone(TAG)
        return true
    }

    private fun lookUp(host: String): List<InetAddress> {
        val task = FutureTask { InetAddress.getAllByName(host).toList() }
        Thread(task, "filex-lookup").apply { isDaemon = true }.start()
        return runCatching { task.get(LOOKUP_SECONDS, TimeUnit.SECONDS) }.getOrDefault(emptyList())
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
