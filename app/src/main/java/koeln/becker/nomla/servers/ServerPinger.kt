/*
 * Copyright (C) 2014 Andrew Comminos
 * Copyright (C) 2026 The Nomla Authors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package koeln.becker.nomla.servers

import koeln.becker.nomla.mumble.model.Server
import koeln.becker.nomla.mumble.net.ServerResolver
import koeln.becker.nomla.mumble.protobuf.MumbleUDP
import koeln.becker.nomla.mumble.util.NANOS_PER_MILLI
import koeln.becker.nomla.mumble.util.NomlaLog
import com.google.protobuf.InvalidProtocolBufferException
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

private const val TAG = "ServerPinger"
private const val REQUEST_SIZE = 12
private const val REPLY_SIZE = 24
private const val IDENT_OFFSET = 4
private const val TIMEOUT_MS = 1000

/** How long a 1.5 server's extended reply may trail its legacy one before the legacy one is used. */
private const val EXTENDED_GRACE_MS = 300
private const val RECEIVE_BUFFER_BYTES = 1024

/** The protobuf header byte of a ping (mumble `UDPMessageType::Ping`). */
private const val PROTOBUF_PING_HEADER: Byte = 1

/** 1.5.0 in the legacy version format: from here on a server also answers the extended ping. */
private const val FIRST_EXTENDED_VERSION = 0x010500

/**
 * Pings Mumble servers over UDP. [ping] blocks for up to a second, so call it off the main thread.
 *
 * Two requests go out at once: the legacy ping every server answers, and the protobuf ping with
 * `request_extended_information`, which only a 1.5 server answers. The legacy reply cannot carry a
 * 1.5 server's patch number (it says 1.5.255 for 1.5.939), the extended one can, so it wins when it
 * comes. Older servers drop the protobuf request as a voice packet from an unknown peer.
 */
class ServerPinger(
    private val resolver: ServerResolver = ServerResolver(),
    private val createSocket: () -> DatagramSocket = { DatagramSocket() },
) {

    /**
     * Returns [server]'s ping reply, or a dummy response when there is none. A cancellation is not
     * caught: the caller is gone, so neither the ping nor a dummy reply may go on.
     */
    suspend fun ping(server: Server): ServerInfoResponse = try {
        val endpoint = resolver.resolve(server)
        val address = InetAddress.getByName(endpoint.host)
        val legacyRequest = ByteBuffer.allocate(REQUEST_SIZE).putInt(0).putLong(server.id).array()
        val extendedRequest = byteArrayOf(PROTOBUF_PING_HEADER) + MumbleUDP.Ping.newBuilder()
            .setTimestamp(server.id)
            .setRequestExtendedInformation(true)
            .build()
            .toByteArray()
        createSocket().use { socket ->
            socket.receiveBufferSize = RECEIVE_BUFFER_BYTES
            val startTime = System.nanoTime()
            socket.send(DatagramPacket(legacyRequest, legacyRequest.size, address, endpoint.port))
            socket.send(DatagramPacket(extendedRequest, extendedRequest.size, address, endpoint.port))
            receiveReply(socket, server, startTime).also {
                NomlaLog.d(TAG, "Server version: ${it.versionString} Users: ${it.currentUsers}/${it.maximumUsers}")
            }
        }
    } catch (_: IOException) {
        // Unknown host, no socket, unreachable, or no reply within the timeout (SocketTimeoutException).
        ServerInfoResponse()
    } catch (_: IllegalArgumentException) {
        // A stored port outside 0..65535, rejected by DatagramPacket.
        ServerInfoResponse()
    } catch (_: SecurityException) {
        // The platform denied the lookup or the socket.
        ServerInfoResponse()
    }

    /**
     * Reads replies until the extended one, a legacy one from a server older than 1.5, or the
     * deadline. The latency is that of the first reply, whichever kind it is. Throws
     * [SocketTimeoutException] when nothing usable came at all.
     */
    private fun receiveReply(socket: DatagramSocket, server: Server, startTime: Long): ServerInfoResponse {
        var deadlineMs = TIMEOUT_MS.toLong()
        var latencyMs: Int? = null
        var legacy: ServerInfoResponse? = null
        var extended: ServerInfoResponse? = null
        val buffer = ByteArray(RECEIVE_BUFFER_BYTES)
        while (extended == null && (legacy == null || legacy.version >= FIRST_EXTENDED_VERSION)) {
            val packet = receiveBefore(socket, buffer, startTime, deadlineMs) ?: break
            val nowMs = elapsedMs(startTime)
            val firstReplyMs = latencyMs ?: nowMs
            val ping = parseExtended(packet, server)
            val reply = if (ping == null) parseLegacy(packet, server, firstReplyMs) else null
            if (ping != null) {
                extended = ServerInfoResponse(server, ping, firstReplyMs)
            } else if (reply != null) {
                if (legacy == null) deadlineMs = minOf(deadlineMs, nowMs.toLong() + EXTENDED_GRACE_MS)
                legacy = reply
                latencyMs = firstReplyMs
            }
        }
        return extended ?: legacy ?: throw SocketTimeoutException("no ping reply")
    }

    private fun elapsedMs(startTime: Long): Int = ((System.nanoTime() - startTime) / NANOS_PER_MILLI).toInt()

    /** The next datagram into [buffer] before [deadlineMs] after [startTime], or null once it has passed. */
    private fun receiveBefore(
        socket: DatagramSocket,
        buffer: ByteArray,
        startTime: Long,
        deadlineMs: Long,
    ): DatagramPacket? {
        val remainingMs = deadlineMs - elapsedMs(startTime)
        if (remainingMs <= 0) return null
        socket.soTimeout = remainingMs.toInt()
        val packet = DatagramPacket(buffer, buffer.size)
        return try {
            socket.receive(packet)
            packet
        } catch (_: SocketTimeoutException) {
            null
        }
    }

    /** A protobuf ping reply to this request with the server's version, or null for anything else. */
    private fun parseExtended(packet: DatagramPacket, server: Server): MumbleUDP.Ping? {
        if (packet.length < 2 || packet.data[packet.offset] != PROTOBUF_PING_HEADER) return null
        val ping = try {
            MumbleUDP.Ping.parseFrom(packet.data.copyOfRange(packet.offset + 1, packet.offset + packet.length))
        } catch (_: InvalidProtocolBufferException) {
            null
        }
        return ping?.takeIf { it.timestamp == server.id && it.serverVersionV2 != 0L }
    }

    /** A legacy ping reply to this request, or null for anything else. */
    private fun parseLegacy(packet: DatagramPacket, server: Server, latencyMs: Int): ServerInfoResponse? =
        packet.takeIf { it.length >= REPLY_SIZE }
            ?.let { it.data.copyOfRange(it.offset, it.offset + REPLY_SIZE) }
            ?.takeIf { ByteBuffer.wrap(it).getLong(IDENT_OFFSET) == server.id }
            ?.let { ServerInfoResponse(server, it, latencyMs) }
}
