package com.vvtool.vitremote

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.random.Random

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    var port: Int
        get() = sp.getInt("port", 8080)
        set(v) = sp.edit().putInt("port", v).apply()

    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    var rootEnabled: Boolean
        get() = sp.getBoolean("root", false)
        set(v) = sp.edit().putBoolean("root", v).apply()

    val pin: String
        get() = sp.getString("pin", null) ?: newPin()

    fun newPin(): String {
        val p = Random.nextInt(100000, 1000000).toString()
        sp.edit().putString("pin", p).apply()
        return p
    }

    companion object {
        /**
         * Reachable LAN IPv4 addresses, best first. VPN/tunnel and mobile-data
         * interfaces are excluded so the address shown in the app is the one a
         * browser on the same Wi-Fi can actually open.
         */
        fun localIps(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .filterNot { ni ->
                    val n = ni.name.lowercase()
                    n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("rmnet") ||
                        n.startsWith("ccmni") || n.contains("vpn") || n.startsWith("ipsec")
                }
                .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { ni.name.lowercase() to it } }
                .filter { (_, a) -> !a.isLoopbackAddress && !a.isLinkLocalAddress }
                .sortedBy { (name, a) -> score(name, a) }
                .mapNotNull { it.second.hostAddress }
                .distinct()
        } catch (_: Exception) { emptyList() }

        private fun score(name: String, a: Inet4Address): Int {
            val b = a.address.map { it.toInt() and 0xFF }
            val lan = when {
                b[0] == 192 && b[1] == 168 -> 0
                b[0] == 10 -> 1
                b[0] == 172 && b[1] in 16..31 -> 2
                else -> 10 // public address: last resort
            }
            val iface = when {
                name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan") -> 0
                name.startsWith("eth") -> 1
                name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ncm") -> 2
                else -> 5
            }
            return lan * 10 + iface
        }
    }
}
