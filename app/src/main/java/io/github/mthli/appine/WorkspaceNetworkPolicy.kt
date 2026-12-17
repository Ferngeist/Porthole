package io.github.mthli.appine

import java.net.InetAddress

/**
 * What the host will open for a workspace: the switch must be on and the address globally
 * routable. Mirrors the runtime's own range check (`is_global` in the fork's kernel), which also
 * runs in the worker; this copy runs in Porthole's process, which the worker cannot influence.
 */
internal object WorkspaceNetworkPolicy {
    // Linux errno and socket type numbers, which the kernel in the worker also uses.
    const val EACCES = 13
    const val EINVAL = 22
    const val ENETUNREACH = 101
    const val SOCK_STREAM = 1
    const val SOCK_DGRAM = 2
    private const val MAX_PORT = 65_535
    private const val V4_SIZE = 4
    private const val V6_SIZE = 16
    private const val EMBEDDED_V4 = 12
    private const val SIX_TO_FOUR_V4 = 2

    private class Cidr(
        text: String,
    ) {
        private val prefix = InetAddress.getByName(text.substringBefore('/')).address
        private val bits = text.substringAfter('/').toInt()

        fun contains(address: ByteArray): Boolean {
            if (address.size != prefix.size) return false
            val whole = bits / Byte.SIZE_BITS
            val rest = bits % Byte.SIZE_BITS
            val partial =
                rest == 0 || (address[whole].toInt() xor prefix[whole].toInt()) shr (Byte.SIZE_BITS - rest) == 0
            return partial && (0 until whole).all { address[it] == prefix[it] }
        }
    }

    private val localV4 =
        listOf(
            "0.0.0.0/8",
            "10.0.0.0/8",
            "100.64.0.0/10",
            "127.0.0.0/8",
            "169.254.0.0/16",
            "172.16.0.0/12",
            "192.0.0.0/24",
            "192.0.2.0/24",
            "192.168.0.0/16",
            "198.18.0.0/15",
            "198.51.100.0/24",
            "203.0.113.0/24",
            "224.0.0.0/3",
        ).map(::Cidr)
    private val mapped = Cidr("::ffff:0:0/96")
    private val nat64 = Cidr("64:ff9b::/96")
    private val sixToFour = Cidr("2002::/16")
    private val globalV6 = Cidr("2000::/3")
    private val localV6 = listOf("2001::/23", "2001:db8::/32", "3fff::/20").map(::Cidr)

    /** 0 when the host may dial, else the errno to answer with. */
    fun refusal(
        enabled: Boolean,
        type: Int,
        address: ByteArray,
        port: Int,
    ): Int =
        when {
            !enabled -> EACCES
            type != SOCK_STREAM && type != SOCK_DGRAM -> EINVAL
            port !in 1..MAX_PORT || address.size != V4_SIZE && address.size != V6_SIZE -> EINVAL
            !isGlobal(address) -> ENETUNREACH
            else -> 0
        }

    /** A globally routable unicast address; IPv6 forms that carry an IPv4 address follow that address. */
    fun isGlobal(address: ByteArray): Boolean =
        when {
            address.size == V4_SIZE -> localV4.none { it.contains(address) }
            address.size != V6_SIZE -> false
            mapped.contains(address) || nat64.contains(address) ->
                isGlobal(address.copyOfRange(EMBEDDED_V4, V6_SIZE))
            sixToFour.contains(address) ->
                isGlobal(address.copyOfRange(SIX_TO_FOUR_V4, SIX_TO_FOUR_V4 + V4_SIZE))
            else -> globalV6.contains(address) && localV6.none { it.contains(address) }
        }
}
