package uk.jj.grab

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Whether the phone is currently on Wi-Fi (or a cable), for the Wi-Fi-only setting, and whether Grab's
 * traffic is going through a VPN, for explaining a video that YouTube refuses to play (see [Playback]).
 */
object Net {
    val wifi = MutableStateFlow(true)
    val vpn = MutableStateFlow(false)

    /** May downloads run right now under the Wi-Fi-only setting? */
    val downloadsAllowed: Boolean get() = !Prefs.wifiOnly.value || wifi.value

    /** The same, reported each time the answer changes, whether it was the connection or the setting that changed it. */
    val allowed: Flow<Boolean> = combine(wifi, Prefs.wifiOnly.flow) { w, only -> !only || w }.distinctUntilChanged()

    private fun isWifi(caps: NetworkCapabilities?): Boolean =
        caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))

    private fun isVpn(caps: NetworkCapabilities?): Boolean = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

    fun init(ctx: Context) {
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val first = cm.getNetworkCapabilities(cm.activeNetwork)
            wifi.value = isWifi(first)
            vpn.value = isVpn(first)
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    wifi.value = isWifi(caps)
                    vpn.value = isVpn(caps)
                }

                override fun onLost(network: Network) {
                    wifi.value = false
                    vpn.value = false
                }
            })
        } catch (e: Exception) {
            Log.w(App.TAG, "network watch failed: ${e.message}")
        }
    }
}
