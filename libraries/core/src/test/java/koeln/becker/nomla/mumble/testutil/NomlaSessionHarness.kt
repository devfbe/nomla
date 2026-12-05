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

package koeln.becker.nomla.mumble.testutil

import android.app.Application
import android.os.Handler
import android.os.Looper
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import koeln.becker.nomla.mumble.NomlaSession
import koeln.becker.nomla.mumble.Session
import koeln.becker.nomla.mumble.audio.AudioHost
import koeln.becker.nomla.mumble.audio.AudioSettings
import koeln.becker.nomla.mumble.audio.PipelineSettings
import koeln.becker.nomla.mumble.audio.routing.CommunicationDevices
import koeln.becker.nomla.mumble.exception.NomlaException
import koeln.becker.nomla.mumble.model.Server
import koeln.becker.nomla.mumble.net.ConnectionParams
import koeln.becker.nomla.mumble.net.FakeTcpTransport
import koeln.becker.nomla.mumble.net.FakeTransports
import koeln.becker.nomla.mumble.net.NomlaConnection
import koeln.becker.nomla.mumble.net.NomlaTcpMessageType
import koeln.becker.nomla.mumble.net.ReconnectPolicy
import koeln.becker.nomla.mumble.protobuf.Mumble
import koeln.becker.nomla.mumble.session.ConnectionConfig
import koeln.becker.nomla.mumble.session.DisconnectReason
import koeln.becker.nomla.mumble.session.NomlaEvent
import koeln.becker.nomla.mumble.session.SessionConfig
import koeln.becker.nomla.mumble.session.SessionState
import org.junit.rules.ExternalResource
import java.util.concurrent.CopyOnWriteArrayList

private val TEST_SERVER = Server(-1, "test", "127.0.0.1", 64738, "me", "")

/**
 * Builds a [NomlaSession] whose collaborators are fakes and drives it through a real
 * [NomlaConnection] over [FakeTransports]; the session state machine is never faked. The network
 * and the wake lock are the platform's, as Robolectric shadows them.
 *
 * Under Robolectric the test thread is the main thread with a paused looper, while the protocol
 * context runs on the IO pool for real. Waits poll protocol-side state and drain the main looper
 * explicitly; polling main-thread state would deadlock.
 */
internal class NomlaSessionHarness(
    autoReconnect: Boolean = false,
    reconnectPolicy: ReconnectPolicy = ReconnectPolicy(
        baseDelayMillis = 10L,
        maxDelayMillis = 10L,
        maxAttempts = 3,
        maxJitterFraction = 0.0,
    ),
    server: Server? = TEST_SERVER,
    /** null leaves the session to wrap the platform AudioManager, which is its own corner. */
    val devices: FakeCommunicationDevices? = FakeCommunicationDevices(),
) {
    val app: Application = RuntimeEnvironment.getApplication()
    val transports = FakeTransports()
    val audioFactory = FakeAudioFactory()
    val mainLooper: ShadowLooper = shadowOf(Looper.getMainLooper())
    val warnings = CopyOnWriteArrayList<String?>()

    val session: NomlaSession = testSession(
        SessionConfig(ConnectionConfig(server = server, clientName = "harness"), autoReconnect = autoReconnect),
        devices,
        reconnectPolicy,
        connectionFactory = { params, listener ->
            NomlaConnection(params, listener, Handler(Looper.getMainLooper())::post, transports = transports)
        },
        audioFactory = audioFactory,
    )

    init {
        session.onEvents { event ->
            if (event is NomlaEvent.LogMessage && event.level == NomlaEvent.Level.WARNING) warnings += event.text
        }
        mainLooper.idle()
    }

    fun string(id: Int): String = app.getString(id)

    /** Drains the main looper until [condition] holds; the condition may read main-thread state. */
    fun drainUntil(description: String, condition: () -> Boolean) = awaitUntil(description = description) {
        mainLooper.idle()
        condition()
    }

    fun close() {
        session.close()
        mainLooper.idle()
        drainUntil("nothing of the connection left behind") {
            session.connection?.isTerminated != false
        }
    }

    /** Reconfigures the session the way the app does, before or during a connection. */
    fun configure(change: SessionConfig.() -> SessionConfig) {
        session.configure(session.config.change())
        mainLooper.idle()
    }

    fun configureAudio(change: AudioSettings.() -> AudioSettings) = configure { copy(audio = audio.change()) }

    fun configurePipeline(change: PipelineSettings.() -> PipelineSettings) =
        configureAudio { copy(pipeline = pipeline.change()) }

    /** Opens the socket of connection number [index] (0-based) and reports it established. */
    fun openSocket(index: Int): FakeTcpTransport {
        drainUntil("tcp transport $index") {
            transports.tcps.size > index && transports.tcps[index].isConnectCalled
        }
        val tcp = transports.tcps[index]
        tcp.simulateConnected()
        // Waits for the handshake sent from onConnectionEstablished, not just isConnected:
        // `connected` is set before that callback is posted to the main looper.
        drainUntil("connection $index established") {
            session.connection?.isConnected == true &&
                tcp.sent.contains(NomlaTcpMessageType.Authenticate)
        }
        return tcp
    }

    /**
     * Feeds the root channel, the session user and ServerSync, i.e. exactly what a server sends
     * before the session is usable, and drains the main looper until the session has started its
     * audio. Connected alone is not enough: the connection reports ServerSync before the model has
     * read it, so the route is engaged only once the model's snapshot reaches the main looper.
     */
    fun synchronize(tcp: FakeTcpTransport, session: Int = 1) {
        feedSync(tcp, session)
        drainUntil("server sync delivered and audio started") {
            this.session.state.value == SessionState.Connected && this.session.audioSession.router.isEngaged
        }
    }

    /**
     * Feeds the same three frames as [synchronize] but waits only for the *protocol* thread to
     * have parsed them, leaving `onConnectionSynchronized` queued on the main looper. That is the
     * window in which a disconnect can beat the callback.
     */
    fun synchronizeWithoutDraining(tcp: FakeTcpTransport, session: Int = 1) {
        feedSync(tcp, session)
        awaitUntil(description = "server sync parsed") {
            this.session.connection?.isSynchronized == true
        }
    }

    private fun feedSync(tcp: FakeTcpTransport, session: Int) {
        tcp.simulateMessage(
            NomlaTcpMessageType.ChannelState,
            Mumble.ChannelState.newBuilder().setChannelId(0).setName("Root").build().toByteArray(),
        )
        tcp.simulateMessage(
            NomlaTcpMessageType.UserState,
            Mumble.UserState.newBuilder().setSession(session).setName("me").setChannelId(0).build().toByteArray(),
        )
        tcp.simulateMessage(
            NomlaTcpMessageType.ServerSync,
            Mumble.ServerSync.newBuilder().setSession(session).setMaxBandwidth(72_000).build().toByteArray(),
        )
    }

    fun connectAndSynchronize(index: Int = 0): FakeTcpTransport {
        if (index == 0) session.connect()
        val tcp = openSocket(index)
        synchronize(tcp)
        return tcp
    }

    /**
     * Waits for the first pipeline to be built and returns its host. [synchronize] only waits for
     * the route: the controller builds the pipeline on its own thread, so right after a sync the
     * factory may not have been called yet.
     */
    fun awaitAudioHost(): AudioHost {
        drainUntil("the pipeline running") {
            audioFactory.created.isNotEmpty() && session.audioSession.controller.isRunning
        }
        return audioFactory.hosts.last()
    }

    /**
     * Fails connection [index] the way a dropped socket does, including the late close report, and
     * waits for that report to have moved the session on. The report is posted from the protocol
     * thread after the connection is already closed, and a retry that never synchronized is in
     * Reconnecting, not Connected, so only the state the report leads to shows it arrived.
     */
    fun failConnection(index: Int, error: NomlaException) {
        val connection = session.connection
        transports.tcps[index].simulateFailure(error)
        drainUntil("connection $index torn down") {
            connection?.isConnected != true
        }
        transports.tcps[index].simulateSocketClosed()
        drainUntil("disconnect report delivered") {
            val state = session.state.value
            state is SessionState.ConnectionLost || state is SessionState.Disconnected
        }
    }
}

/** Harnesses a test starts, closed after it. */
internal class Harnesses : ExternalResource() {
    private val started = mutableListOf<NomlaSessionHarness>()

    fun start(
        autoReconnect: Boolean = false,
        server: Server? = TEST_SERVER,
        devices: FakeCommunicationDevices? = FakeCommunicationDevices(),
    ): NomlaSessionHarness =
        NomlaSessionHarness(autoReconnect, server = server, devices = devices).also { started += it }

    /** Closes [harness] now instead of after the test. */
    fun close(harness: NomlaSessionHarness) {
        started -= harness
        harness.close()
    }

    override fun after() = started.forEach { it.close() }
}

/** Sessions a test builds with [testSession], closed after it. */
internal class Sessions : ExternalResource() {
    private val built = mutableListOf<NomlaSession>()

    fun start(config: SessionConfig = SessionConfig(), devices: CommunicationDevices? = FakeCommunicationDevices()) =
        testSession(config, devices).also { built += it }

    override fun after() = built.forEach { it.close() }
}

/** What a dropped socket reports. */
internal fun connectionError() = NomlaException("socket reset", NomlaException.NomlaDisconnectReason.CONNECTION_ERROR)

/** A session on Robolectric's platform with fakes where a test needs them. */
internal fun testSession(
    config: SessionConfig = SessionConfig(),
    devices: CommunicationDevices? = FakeCommunicationDevices(),
    reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    connectionFactory: ((ConnectionParams, NomlaConnection.Listener) -> NomlaConnection)? = null,
    audioFactory: FakeAudioFactory = FakeAudioFactory(),
): NomlaSession {
    val main = Handler(Looper.getMainLooper())
    val app = RuntimeEnvironment.getApplication()
    return if (connectionFactory == null) {
        NomlaSession(
            app, config, main,
            communicationDevices = devices, audioFactory = audioFactory, reconnectPolicy = reconnectPolicy,
        )
    } else {
        NomlaSession(
            app, config, main,
            communicationDevices = devices, connectionFactory = connectionFactory,
            audioFactory = audioFactory, reconnectPolicy = reconnectPolicy,
        )
    }
}

/** Why the session is not connected, in whichever state carries it. */
internal val Session.reason: DisconnectReason?
    get() = when (val state = state.value) {
        is SessionState.Disconnected -> state.reason
        is SessionState.ConnectionLost -> state.reason
        is SessionState.Reconnecting -> state.reason
        SessionState.Connecting, SessionState.Connected -> null
    }

internal val Session.isReconnecting: Boolean
    get() = state.value is SessionState.ConnectionLost || state.value is SessionState.Reconnecting

/** Stores the Bluetooth wish the way the app's preference does: as part of the audio settings. */
internal fun Session.setBluetoothAutomatic(on: Boolean) {
    configure(config.copy(audio = config.audio.copy(bluetoothAutomatic = on)))
}
