package com.homecam.core.signaling

/** An address somebody typed. [port] is zero when they gave none. */
data class HostPort(val host: String, val port: Int) {

    override fun toString(): String = when {
        port == 0 -> host
        else -> "${forUri(host)}:$port"
    }

    companion object {
        /** Takes `host`, `host:port`, a bare IPv6 address, and `[IPv6]:port`. */
        fun parse(entered: String): HostPort {
            val text = entered.trim()
            val bracketed = BRACKETED.matchEntire(text)
            if (bracketed != null) return HostPort(bracketed.groupValues[1], portOf(bracketed.groupValues[2]))
            if (text.count { it == ':' } != 1) return HostPort(text, 0)
            return HostPort(text.substringBefore(':').trim(), portOf(text.substringAfter(':')))
        }

        /** A URI needs the brackets that tell an IPv6 address from its port. */
        fun forUri(host: String): String = if (':' in host) "[$host]" else host

        private fun portOf(text: String): Int = text.trim().toIntOrNull()?.takeIf { it in 1..65_535 } ?: 0

        private val BRACKETED = Regex("""\[(.+)](?::(\d+))?""")
    }
}
