package com.homecam.core.diagnostics

import com.homecam.core.health.TailnetAddress

/**
 * Where a peer address sits, for a diagnostics line: on the tailnet, on an RFC 1918 network,
 * or other, which includes an address that does not parse. The address itself is never
 * written to the log.
 *
 * An IPv4 peer accepted on a dual-stack socket is reported as an IPv4-mapped IPv6 address.
 * That form is unwrapped, or a tailnet viewer would be logged as other. It is parsed here
 * because `InetAddress.getByName` looks up whatever is not a literal.
 */
enum class PeerPath(val wire: String) {
    LAN("lan"),
    TAILNET("tailnet"),
    OTHER("other");

    companion object {
        private const val MAPPED = "::ffff:"

        fun classify(address: String?): PeerPath {
            val bytes = parse(address) ?: return OTHER
            return when {
                TailnetAddress.isTailnet(bytes) -> TAILNET
                bytes.size == 4 && isPrivate(bytes[0].toInt() and 0xff, bytes[1].toInt() and 0xff) -> LAN
                else -> OTHER
            }
        }

        private fun isPrivate(first: Int, second: Int): Boolean =
            first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168)

        /** Four bytes for IPv4, mapped or plain, and sixteen for any other IPv6 address. */
        private fun parse(raw: String?): ByteArray? {
            val host = raw.orEmpty().trim().lowercase().removePrefix("[").substringBefore(']').substringBefore('%')
            if (!host.contains(':')) return dottedV4(host)
            if (host.contains('.')) return host.takeIf { it.startsWith(MAPPED) }?.let { dottedV4(it.removePrefix(MAPPED)) }
            val groups = expandV6(host) ?: return null
            val bytes = ByteArray(16) { i -> (groups[i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }
            val mapped = groups.take(5).all { it == 0 } && groups[5] == 0xffff
            return if (mapped) bytes.copyOfRange(12, 16) else bytes
        }

        private fun dottedV4(host: String): ByteArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val octets = ByteArray(4)
            for (i in 0..3) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
                val n = part.toInt()
                if (n !in 0..255) return null
                octets[i] = n.toByte()
            }
            return octets
        }

        private fun expandV6(host: String): IntArray? {
            if (host.isEmpty() || host.contains(":::")) return null
            val pieces = host.split("::")
            if (pieces.size > 2) return null
            val head = v6Groups(pieces[0]) ?: return null
            if (pieces.size == 1) return if (head.size == 8) head.toIntArray() else null
            val tail = v6Groups(pieces[1]) ?: return null
            val fill = 8 - head.size - tail.size
            if (fill < 1) return null
            return (head + List(fill) { 0 } + tail).toIntArray()
        }

        private fun v6Groups(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val groups = part.split(':')
            if (groups.any { it.isEmpty() || it.length > 4 }) return null
            return groups.map { group ->
                if (group.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
                group.toInt(16)
            }
        }
    }
}
