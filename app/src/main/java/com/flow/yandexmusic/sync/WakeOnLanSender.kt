package com.flow.yandexmusic.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds and dispatches IEEE 802.3 Magic Packets (`6 x 0xFF` + `16 x MAC`) over UDP broadcast
 * to wake a sleeping Mac on the local LAN before establishing a FlowSync WebSocket connection.
 */
@Singleton
class WakeOnLanSender @Inject constructor() {

    suspend fun sendMagicPacketBurst(
        macAddress: String,
        repeatCount: Int = 3,
        intervalMs: Long = 300L,
        ports: List<Int> = listOf(DEFAULT_WOL_PORT, ALT_WOL_PORT)
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val packetBytes = buildMagicPacket(macAddress)
            val targets = resolveBroadcastAddresses()
            DatagramSocket().use { socket ->
                socket.broadcast = true
                repeat(repeatCount.coerceAtLeast(1)) { idx ->
                    for (address in targets) {
                        for (port in ports) {
                            runCatching {
                                val packet = DatagramPacket(packetBytes, packetBytes.size, address, port)
                                socket.send(packet)
                            }
                        }
                    }
                    if (idx < repeatCount - 1 && intervalMs > 0L) {
                        delay(intervalMs)
                    }
                }
            }
        }
    }

    private fun resolveBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifAddr in iface.interfaceAddresses) {
                    val broadcast = ifAddr.broadcast
                    if (broadcast is Inet4Address) {
                        result.add(broadcast)
                    }
                }
            }
        }
        runCatching {
            result.add(InetAddress.getByName(GLOBAL_BROADCAST_IP))
        }
        return result.toList()
    }

    companion object {
        const val DEFAULT_WOL_PORT = 9
        const val ALT_WOL_PORT = 7
        private const val GLOBAL_BROADCAST_IP = "255.255.255.255"
        private const val MAGIC_PACKET_BYTES = 102

        fun parseMacAddress(rawMac: String): ByteArray {
            val cleaned = rawMac.trim()
                .replace("-", "")
                .replace(":", "")
                .replace(".", "")
            require(cleaned.length == 12) { "Invalid MAC address length: '$rawMac'" }
            val bytes = ByteArray(6)
            for (i in 0 until 6) {
                val hexPair = cleaned.substring(i * 2, i * 2 + 2)
                val parsed = hexPair.toIntOrNull(16)
                    ?: throw IllegalArgumentException("Invalid MAC hex byte '$hexPair' in '$rawMac'")
                bytes[i] = parsed.toByte()
            }
            return bytes
        }

        fun buildMagicPacket(macAddress: String): ByteArray {
            val macBytes = parseMacAddress(macAddress)
            val packet = ByteArray(MAGIC_PACKET_BYTES)
            for (i in 0 until 6) {
                packet[i] = 0xFF.toByte()
            }
            for (rep in 0 until 16) {
                System.arraycopy(macBytes, 0, packet, 6 + rep * 6, 6)
            }
            return packet
        }
    }
}
