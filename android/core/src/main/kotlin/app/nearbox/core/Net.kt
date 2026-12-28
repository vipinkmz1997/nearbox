package app.nearbox.core

import java.net.Inet6Address
import java.net.InetAddress

/** Who may talk to Nearbox at all. */
object Net {
    /**
     * True for addresses on a local network: private IPv4 (10/8, 172.16/12, 192.168/16), link-local,
     * loopback, IPv6 unique-local, or any address inside one of this device's own networks (some
     * networks use other ranges). Anything else, such as a stranger reaching a phone on mobile data
     * or a public IPv6 address, is refused before a word is exchanged.
     */
    fun isLocal(a: InetAddress?): Boolean = a != null && (isPrivate(a) || onMyNetwork(a))

    private fun onMyNetwork(a: InetAddress): Boolean = runCatching {
        val target = a.address
        java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp }.any { ni ->
            ni.interfaceAddresses.any { ia ->
                val mine = ia.address?.address ?: return@any false
                val bits = ia.networkPrefixLength.toInt()
                mine.size == target.size && bits in 1..(mine.size * 8) && samePrefix(mine, target, bits)
            }
        }
    }.getOrDefault(false)

    private fun samePrefix(x: ByteArray, y: ByteArray, bits: Int): Boolean {
        for (i in 0 until bits / 8) if (x[i] != y[i]) return false
        val rest = bits % 8
        if (rest == 0) return true
        val mask = (0xff shl (8 - rest)) and 0xff
        return (x[bits / 8].toInt() and mask) == (y[bits / 8].toInt() and mask)
    }

    private fun isPrivate(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress) return true
        if (a is Inet6Address) {
            val b = a.address
            if ((b[0].toInt() and 0xfe) == 0xfc) return true // fc00::/7 unique local
            // IPv4-mapped (::ffff:a.b.c.d)
            if (b.take(10).all { it.toInt() == 0 } && (b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff) {
                return isLocal(InetAddress.getByAddress(b.copyOfRange(12, 16)))
            }
        }
        return false
    }
}
