package eu.wohlben.qits.landing.tunnel

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address

/** Calls [onBack] when the phone gets a network, or the one it has begins to reach the internet. */
fun whenNetworkIsBack(context: Context, log: (String) -> Unit, onBack: () -> Unit) {
    val callback = object : ConnectivityManager.NetworkCallback() {
        private var reaches = false

        override fun onAvailable(network: Network) {
            reaches = false
            onBack()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val now = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (now && !reaches) onBack()
            reaches = now
        }
    }
    try {
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback)
    } catch (e: RuntimeException) {
        // Only a help: without it the next look comes by itself.
        log("tunnel: the phone's networks cannot be watched (${e.javaClass.simpleName})")
    }
}

/** The phone's own IPv4 addresses in the Wi-Fi it uses now, as `192.168.1.23/24`; none on a mobile network. */
fun wifiNetworks(context: Context): List<String> = try {
    val networks = context.getSystemService(ConnectivityManager::class.java)
    val active = networks.activeNetwork
    val wifi = networks.getNetworkCapabilities(active)?.let {
        it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    } == true
    if (!wifi) emptyList() else networks.getLinkProperties(active)?.linkAddresses.orEmpty()
        .filter { it.address is Inet4Address }.map { "${it.address.hostAddress}/${it.prefixLength}" }
} catch (e: RuntimeException) {
    emptyList()
}
