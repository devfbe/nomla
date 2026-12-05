/*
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

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import koeln.becker.nomla.mumble.model.Server
import koeln.becker.nomla.mumble.protobuf.MumbleUDP
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/**
 * The ping behind every server list row: it closes its UDP socket on every path and prefers a 1.5
 * server's extended reply, which carries the full version, over the legacy one.
 */
class ServerPingerTest {
    /**
     * A real socket, so close() has something to close, that records the call and the requests and
     * answers with [replies] in order, then times out. Null replies mean the send fails.
     */
    private class RecordingSocket(private val replies: List<ByteArray>?) : DatagramSocket() {
        @Volatile var closeCalls = 0
        val sent = mutableListOf<ByteArray>()
        private var next = 0

        override fun send(p: DatagramPacket) {
            if (replies == null) throw IOException("unreachable")
            sent += p.data.copyOfRange(p.offset, p.offset + p.length)
        }

        override fun receive(p: DatagramPacket) {
            val reply = replies!!.getOrNull(next++) ?: throw SocketTimeoutException("no more replies")
            System.arraycopy(reply, 0, p.data, p.offset, reply.size)
            p.length = reply.size
        }

        override fun close() {
            closeCalls++
            super.close()
        }
    }

    private fun pingerWith(socket: DatagramSocket) = ServerPinger { socket }

    private val server = Server(1, "s", "127.0.0.1", 64738, "me", "")

    private fun legacyReply(version: Int, users: Int = 3, ident: Long = server.id) =
        ByteBuffer.allocate(24).putInt(version).putLong(ident).putInt(users).putInt(50).putInt(72000).array()

    /** What murmur 1.5.939 sends: header byte 1 and a `MumbleUDP.Ping` with the extended fields. */
    private fun extendedReply(major: Long, minor: Long, patch: Long, users: Int = 3, timestamp: Long = server.id) =
        byteArrayOf(1) + MumbleUDP.Ping.newBuilder()
            .setTimestamp(timestamp)
            .setServerVersionV2((major shl 48) or (minor shl 32) or (patch shl 16))
            .setUserCount(users)
            .setMaxUserCount(50)
            .build().toByteArray()

    @Test
    fun aSuccessfulPingClosesItsSocket() = runTest {
        val socket = RecordingSocket(listOf(legacyReply(0x010400)))

        val response = pingerWith(socket).ping(server)

        assertThat(response.isDummy).isFalse()
        assertThat(socket.closeCalls).isEqualTo(1)
    }

    @Test
    fun aFailedPingClosesItsSocket() = runTest {
        val socket = RecordingSocket(null)

        val response = pingerWith(socket).ping(server)

        assertThat(response.isDummy).isTrue()
        assertThat(socket.closeCalls).isEqualTo(1)
    }

    @Test
    fun bothRequestsGoOutTheLegacyOneAndTheExtendedOne() = runTest {
        val socket = RecordingSocket(listOf(legacyReply(0x010400)))

        pingerWith(socket).ping(server)

        assertThat(socket.sent).hasSize(2)
        assertThat(socket.sent[0]).isEqualTo(ByteBuffer.allocate(12).putInt(0).putLong(server.id).array())
        assertThat(socket.sent[1][0]).isEqualTo(1.toByte())
        val request = MumbleUDP.Ping.parseFrom(socket.sent[1].copyOfRange(1, socket.sent[1].size))
        assertThat(request.requestExtendedInformation).isTrue()
        assertThat(request.timestamp).isEqualTo(server.id)
    }

    /** The reported bug: 1.5.939 showed as "1.5.-1" from the clamped legacy byte. */
    @Test
    fun theExtendedReplyOfAOneFiveServerGivesTheFullVersion() = runTest {
        val socket = RecordingSocket(listOf(legacyReply(0x0105FF), extendedReply(1, 5, 939, users = 8)))

        val response = pingerWith(socket).ping(server)

        assertThat(response.versionString).isEqualTo("1.5.939")
        assertThat(response.version).isEqualTo(0x0105FF)
        assertThat(response.currentUsers).isEqualTo(8)
        assertThat(response.maximumUsers).isEqualTo(50)
    }

    @Test
    fun anExtendedReplyThatComesFirstIsTakenAtOnce() = runTest {
        val socket = RecordingSocket(listOf(extendedReply(1, 6, 12)))

        assertThat(pingerWith(socket).ping(server).versionString).isEqualTo("1.6.12")
    }

    @Test
    fun anOlderServerIsAnsweredFromItsLegacyReply() = runTest {
        // An extended reply after it would be a bug in the test: an old server never sends one.
        val socket = RecordingSocket(listOf(legacyReply(0x0104C8), extendedReply(9, 9, 9)))

        val response = pingerWith(socket).ping(server)

        assertThat(response.versionString).isEqualTo("1.4.200")
        assertThat(response.currentUsers).isEqualTo(3)
    }

    @Test
    fun aOneFiveServerWithoutExtendedReplyShowsNoMadeUpPatch() = runTest {
        val socket = RecordingSocket(listOf(legacyReply(0x0105FF)))

        val response = pingerWith(socket).ping(server)

        assertThat(response.isDummy).isFalse()
        assertThat(response.versionString).isEqualTo("1.5")
    }

    @Test
    fun repliesToAnotherRequestAreIgnored() = runTest {
        val socket = RecordingSocket(listOf(extendedReply(1, 5, 1, timestamp = 99), legacyReply(0x010400, ident = 99)))

        assertThat(pingerWith(socket).ping(server).isDummy).isTrue()
    }

    /** A cancelled ping is not an unanswered one: it ends as cancelled and sends nothing. */
    @Test
    fun aCancelledPingStaysCancelled() = runTest {
        val socket = RecordingSocket(listOf(legacyReply(0x010400)))
        // No port: the SRV lookup's withContext is where a cancellation surfaces, before any lookup.
        val unresolved = Server(1, "s", "nomla.invalid", 0, "me", "")
        var outcome: Result<ServerInfoResponse>? = null

        launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().job.cancel()
            outcome = runCatching { pingerWith(socket).ping(unresolved) }
        }.join()

        assertThat(outcome!!.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(socket.closeCalls).isEqualTo(0)
    }
}
