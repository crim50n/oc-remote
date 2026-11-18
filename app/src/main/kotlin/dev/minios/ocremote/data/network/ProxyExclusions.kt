package dev.minios.ocremote.data.network

import java.util.Locale

/** Same default for the local runtime and the device-side provider proxy. */
internal const val DEFAULT_PROXY_EXCLUSIONS =
    "localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16"

/** Literal IP/CIDR matching only: never resolve a hostname to decide whether to bypass a proxy. */
internal class ProxyExclusions private constructor(
    val normalized: String,
    private val rules: List<Rule>,
) {
    fun matches(destination: String): Boolean {
        val host = destination.removeSurrounding("[", "]").lowercase(Locale.ROOT).removeSuffix(".")
        val address = numericAddress(host)
        return rules.any { it.matches(host, address) }
    }

    private sealed interface Rule {
        fun matches(host: String, address: ByteArray?): Boolean
        data object All : Rule {
            override fun matches(host: String, address: ByteArray?) = true
        }
        class Host(private val value: String, private val subdomains: Boolean) : Rule {
            override fun matches(host: String, address: ByteArray?) =
                host == value || subdomains && host.endsWith(".$value")
        }
        class Network(private val network: ByteArray, private val prefix: Int) : Rule {
            override fun matches(host: String, address: ByteArray?): Boolean {
                if (address == null || address.size != network.size) return false
                val full = prefix / 8
                if ((0 until full).any { address[it] != network[it] }) return false
                val bits = prefix % 8
                if (bits == 0) return true
                val mask = (0xff shl (8 - bits)) and 0xff
                return (address[full].toInt() and mask) == (network[full].toInt() and mask)
            }
        }
    }

    companion object {
        fun parse(value: String): ProxyExclusions {
            require(value.length <= 2048) { "Proxy exclusions too long" }
            val entries = value.split(',').map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty)
            require(entries.size <= 128) { "Too many proxy exclusions" }
            require(entries.all { entry -> entry.none { it.isISOControl() || it.isWhitespace() } }) {
                "Invalid proxy exclusion"
            }
            return ProxyExclusions(entries.distinct().joinToString(","), entries.distinct().map(::rule))
        }

        private fun rule(entry: String): Rule {
            if (entry == "*") return Rule.All
            if ('/' in entry) {
                val parts = entry.split('/')
                require(parts.size == 2 && parts[1].matches(Regex("[0-9]{1,3}"))) { "Invalid proxy network" }
                val ip = requireNotNull(numericAddress(parts[0])) { "Invalid proxy network" }
                val prefix = parts[1].toInt()
                require(prefix in 0..ip.size * 8) { "Invalid proxy network prefix" }
                return Rule.Network(ip, prefix)
            }
            numericAddress(entry)?.let { return Rule.Network(it, it.size * 8) }
            val host = entry.removePrefix("*.").removePrefix(".").removeSuffix(".")
            require(host.length in 1..253 && host.split('.').all {
                it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"))
            } && !host.all { it.isDigit() || it == '.' }) { "Invalid proxy host" }
            return Rule.Host(host, entry.startsWith('.') || entry.startsWith("*."))
        }

        fun isLoopback(destination: String): Boolean {
            val host = destination.removeSurrounding("[", "]").lowercase(Locale.ROOT).removeSuffix(".")
            if (host == "localhost") return true
            val address = numericAddress(host) ?: return false
            return address.size == 4 && address[0] == 127.toByte() ||
                address.size == 16 && address.take(15).all { it == 0.toByte() } && address[15] == 1.toByte()
        }

        /** Strict numeric parser, including compressed IPv6 and an IPv4 tail; no InetAddress/DNS. */
        private fun numericAddress(value: String): ByteArray? {
            val host = value.removeSurrounding("[", "]")
            fun ipv4(text: String): ByteArray? {
                val parts = text.split('.')
                if (parts.size != 4 || parts.any {
                    !it.matches(Regex("0|[1-9][0-9]{0,2}")) || (it.toIntOrNull() ?: 256) > 255
                }) return null
                return parts.map { it.toInt().toByte() }.toByteArray()
            }
            if (':' !in host) return if (host == value) ipv4(host) else null
            if (host.any { it !in "0123456789abcdefABCDEF:." }) return null
            val expanded = if ('.' in host) {
                val tail = ipv4(host.substringAfterLast(':')) ?: return null
                val high = ((tail[0].toInt() and 255) shl 8) or (tail[1].toInt() and 255)
                val low = ((tail[2].toInt() and 255) shl 8) or (tail[3].toInt() and 255)
                host.substringBeforeLast(':') + ":" + high.toString(16) + ":" + low.toString(16)
            } else host
            val compression = expanded.indexOf("::")
            if (compression != expanded.lastIndexOf("::")) return null
            fun words(text: String): List<String> = if (text.isEmpty()) emptyList() else text.split(':')
            val groups = if (compression < 0) expanded.split(':') else {
                val left = words(expanded.substring(0, compression))
                val right = words(expanded.substring(compression + 2))
                val missing = 8 - left.size - right.size
                if (missing < 1) return null
                left + List(missing) { "0" } + right
            }
            if (groups.size != 8 || groups.any { !it.matches(Regex("[a-fA-F0-9]{1,4}")) }) return null
            return ByteArray(16).also { bytes ->
                groups.forEachIndexed { index, group ->
                    val word = group.toInt(16)
                    bytes[index * 2] = (word ushr 8).toByte()
                    bytes[index * 2 + 1] = word.toByte()
                }
            }
        }
    }
}
