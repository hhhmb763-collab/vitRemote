package com.vvtool.vitremote

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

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

    /** Strong PIN (16 chars) for public/tunnel access; off = 6-digit PIN for LAN. */
    var strongPin: Boolean
        get() = sp.getBoolean("strong_pin", false)
        set(v) = sp.edit().putBoolean("strong_pin", v).apply()

    /** Wake the screen when a web client connects (default on). */
    var wakeOnConnect: Boolean
        get() = sp.getBoolean("wake_on_connect", true)
        set(v) = sp.edit().putBoolean("wake_on_connect", v).apply()

    /** Keep the screen on while a client is connected (uses more battery). */
    var keepScreenOn: Boolean
        get() = sp.getBoolean("keep_screen_on", false)
        set(v) = sp.edit().putBoolean("keep_screen_on", v).apply()

    /** Disconnect a client after this many minutes without control commands; 0 = never. */
    var idleMin: Int
        get() = sp.getInt("idle_min", 0)
        set(v) = sp.edit().putInt("idle_min", v.coerceIn(0, 10080)).apply()

    /** Turn the web server off this many minutes after it starts; 0 = never. */
    var autoOffMin: Int
        get() = sp.getInt("auto_off_min", 0)
        set(v) = sp.edit().putInt("auto_off_min", v.coerceIn(0, 10080)).apply()

    /** Check GitHub Releases for a newer version automatically (default on). */
    var autoUpdate: Boolean
        get() = sp.getBoolean("auto_update", true)
        set(v) = sp.edit().putBoolean("auto_update", v).apply()

    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0L)
        set(v) = sp.edit().putLong("last_update_check", v).apply()

    /** Latest version seen by the updater, so the web page can hint after a restart. */
    var lastKnownLatest: String
        get() = sp.getString("last_known_latest", "") ?: ""
        set(v) = sp.edit().putString("last_known_latest", v).apply()

    /** The PIN currently in effect, in the mode selected by [strongPin]. */
    val pin: String
        get() = if (strongPin) strongPinValue else simplePinValue

    /** Both stored PINs (for log redaction); switching modes keeps both. */
    val allPins: List<String>
        get() = listOf(simplePinValue, strongPinValue)

    private val simplePinValue: String
        get() = sp.getString("pin", null) ?: generateSimplePin().also {
            sp.edit().putString("pin", it).apply()
        }

    private val strongPinValue: String
        get() = sp.getString("pin_strong", null) ?: generateStrongPin().also {
            sp.edit().putString("pin_strong", it).apply()
        }

    /** Regenerate the PIN of the current mode; the other mode's PIN is kept. */
    fun newPin(): String {
        return if (strongPin) {
            generateStrongPin().also { sp.edit().putString("pin_strong", it).apply() }
        } else {
            generateSimplePin().also { sp.edit().putString("pin", it).apply() }
        }
    }

    /** PIN as shown in the app: strong PIN grouped XXXX-XXXX-XXXX-XXXX. */
    val displayPin: String
        get() = if (strongPin) pin.chunked(4).joinToString("-") else pin

    companion object {
        private val secureRandom = SecureRandom()

        // No 0/O/1/l/I: nothing that is easy to misread when copying by eye.
        private const val STRONG_ALPHABET =
            "23456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

        private fun generateSimplePin(): String =
            (100000 + secureRandom.nextInt(900000)).toString()

        private fun generateStrongPin(): String =
            buildString(16) { repeat(16) { append(STRONG_ALPHABET[secureRandom.nextInt(STRONG_ALPHABET.length)]) } }

        /**
         * Canonical form for comparison: hyphens/spaces are ignored and letters
         * are case-insensitive, so a grouped PIN can be typed or pasted as shown.
         */
        fun normalizePin(s: String): String =
            s.filter { it != '-' && !it.isWhitespace() }.uppercase()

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
