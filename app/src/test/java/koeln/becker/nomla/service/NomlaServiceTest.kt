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

package koeln.becker.nomla.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioDeviceInfo
import android.os.Bundle
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowPowerManager
import koeln.becker.nomla.mumble.Session
import koeln.becker.nomla.mumble.audio.TransmitMode
import koeln.becker.nomla.mumble.model.Message
import koeln.becker.nomla.mumble.model.UserState
import koeln.becker.nomla.mumble.model.Server
import koeln.becker.nomla.mumble.model.TalkState
import koeln.becker.nomla.mumble.session.DisconnectReason
import koeln.becker.nomla.mumble.session.NomlaEvent
import koeln.becker.nomla.mumble.session.SessionConfig
import koeln.becker.nomla.mumble.session.SessionState
import koeln.becker.nomla.mumble.testutil.idleMainLooper
import koeln.becker.nomla.R
import koeln.becker.nomla.Settings
import koeln.becker.nomla.app.NomlaApplication
import koeln.becker.nomla.service.ipc.TalkBroadcastReceiver
import koeln.becker.nomla.session.SessionManager
import koeln.becker.nomla.testing.createNomlaService
import koeln.becker.nomla.testing.installSession
import koeln.becker.nomla.testing.pressNotificationAction
import koeln.becker.nomla.testing.refuseForegroundStarts
import koeln.becker.nomla.testing.replaceParts
import koeln.becker.nomla.testing.serverState
import koeln.becker.nomla.testing.stubEvents
import koeln.becker.nomla.testing.stubModel
import koeln.becker.nomla.testing.stubTalkStates
import koeln.becker.nomla.testing.stubState
import koeln.becker.nomla.util.HtmlUtils
import java.security.cert.X509Certificate

/**
 * NomlaService as it follows the current session: its foreground notification, reconnect prompt,
 * chat notifications, text-to-speech, what it shows while synchronized and the notification
 * actions. The session is a mock whose state and events the test drives; the overlay, the hot
 * corner and text-to-speech are relaxed mocks, put in through the app's container parts.
 */
@RunWith(RobolectricTestRunner::class)
class NomlaServiceTest {
    private val app = ApplicationProvider.getApplicationContext<NomlaApplication>()
    private val created = mutableListOf<SessionConfig>()
    private lateinit var sessions: SessionManager
    private lateinit var controller: ServiceController<NomlaService>
    private lateinit var service: NomlaService
    private val overlay: NomlaOverlay = mockk(relaxed = true)
    private val hotCorner: NomlaHotCorner = mockk(relaxed = true)
    private val textToSpeech: TextToSpeech = mockk(relaxed = true)
    private val route = MutableStateFlow<Int?>(null)
    private val captureSilenced = MutableStateFlow(false)
    private val session: Session = mockk(relaxed = true) {
        every { audio.route } returns route
        every { audio.captureSilenced } returns captureSilenced
        every { audio.transmitMode } returns TransmitMode.VOICE_ACTIVITY
        every { targetServer } returns Server(1, "Home", "example.org", 64738, "me", null)
    }
    private val state = session.stubState(SessionState.Connecting)
    private val events: MutableSharedFlow<NomlaEvent> = session.stubEvents()
    private val model = session.stubModel(model(user(SELF)))
    private val talkStates = session.stubTalkStates()
    private var destroyed = false

    private fun preferences() = PreferenceManager.getDefaultSharedPreferences(app)

    private val notificationManager: NotificationManager
        get() = app.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        replaceParts { parts ->
            parts.copy(
                newSession = { _, config ->
                    created += config
                    mockk<Session>(relaxed = true).also { it.stubEvents(); it.stubState(SessionState.Connecting) }
                },
                newOverlay = { _, _ -> overlay },
                newHotCorner = { _, _, _ -> hotCorner },
                newTextToSpeech = { _, _ -> textToSpeech },
            )
        }
        sessions = SessionManager.get(app)
        installSession(session)
        controller = createNomlaService()
        service = controller.get()
        idleMainLooper()
    }

    @After
    fun tearDown() {
        if (!destroyed) controller.destroy()
    }

    private fun user(session: Int, muted: Boolean = false, deafened: Boolean = false) =
        UserState(session, "user$session", LOBBY, isSelfMuted = muted, isSelfDeafened = deafened)

    /** The server with [self] as our own user, or none, in the lobby. */
    private fun model(self: UserState?) = serverState(self = self?.session) {
        channel(0, "Root")
        channel(LOBBY, "Lobby")
        self?.let(::user)
    }

    private fun self(user: UserState?) {
        model.value = model(user)
        idleMainLooper()
    }

    private fun move(next: SessionState) {
        state.value = next
        idleMainLooper()
    }

    private fun emit(event: NomlaEvent) {
        events.tryEmit(event)
        idleMainLooper()
    }

    private fun foregroundText(): String? =
        shadowOf(service).lastForegroundNotification?.extras?.getString(Notification.EXTRA_TEXT)

    private fun postedText(id: Int): String? =
        shadowOf(notificationManager).getNotification(id)?.extras?.getString(Notification.EXTRA_TEXT)

    private fun postedActions(): List<String> =
        shadowOf(notificationManager).getNotification(FOREGROUND_ID)?.actions.orEmpty().map { it.title.toString() }

    private fun postedTitle(): String? = shadowOf(notificationManager).getNotification(FOREGROUND_ID)
        ?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    /** Delivers the app's request the way the platform would. */
    private fun toggleOverlay() {
        NomlaService.toggleOverlay(app)
        service.onStartCommand(shadowOf(app).nextStartedService, 0, 1)
        idleMainLooper()
    }

    private fun reconnectPrompt(): Notification? = shadowOf(notificationManager).getNotification(RECONNECT_ID)

    /** A press of the notification button for [action], as NotificationActionReceiver gets it. */
    private fun press(action: String) = pressNotificationAction(NotificationActionReceiver.pendingIntent(app, action))

    private fun talkReceivers() = shadowOf(app).registeredReceivers.filter {
        it.intentFilter.hasAction(TalkBroadcastReceiver.BROADCAST_TALK)
    }

    private fun textMessage(body: String, actor: String? = "alice") =
        Message(1, actor, emptyList(), emptyList(), emptyList(), body, receivedTime = 0L)

    private val lost = DisconnectReason.Network("socket reset", null)

    // The foreground notification

    @Test
    fun connectingEntersTheForegroundWithTheConnectingTextAndNoActions() {
        assertThat(shadowOf(service).isForegroundStopped).isFalse()
        assertThat(foregroundText()).isEqualTo(app.getString(R.string.nomlaConnecting))
        assertThat(postedActions()).isEmpty()
    }

    @Test
    fun withTorTheConnectingTextSaysSo() {
        preferences().edit().putBoolean(Settings.USE_TOR.key, true).commit()

        move(SessionState.Disconnected())
        installSession(mockk<Session>(relaxed = true).also { it.stubState(SessionState.Connecting) })
        idleMainLooper()

        assertThat(foregroundText()).isEqualTo(app.getString(R.string.nomlaConnecting) + " (Tor)")
    }

    @Test
    fun connectedShowsTheServerOurChannelAndTheActions() {
        move(SessionState.Connected)

        assertThat(postedTitle()).isEqualTo("Home")
        assertThat(postedText(FOREGROUND_ID)).isEqualTo("Lobby")
        assertThat(postedActions()).containsExactly(
            app.getString(R.string.mute), app.getString(R.string.deafen), app.getString(R.string.disconnect),
        ).inOrder()
    }

    @Test
    fun theServerIsTheTitleWhileConnectingToo() {
        assertThat(postedTitle()).isEqualTo("Home")
    }

    @Test
    fun movingToAnotherChannelIsShown() {
        move(SessionState.Connected)

        model.value = serverState(self = SELF) {
            channel(0, "Root")
            channel(LOBBY, "Lobby")
            channel(LOBBY + 1, "Games")
            user(UserState(SELF, "user$SELF", LOBBY + 1))
        }
        idleMainLooper()

        assertThat(postedText(FOREGROUND_ID)).isEqualTo("Games")
    }

    @Test
    fun theDisconnectActionEndsTheSession() {
        move(SessionState.Connected)

        pressNotificationAction(
            shadowOf(notificationManager).getNotification(FOREGROUND_ID)!!.actions
                .single { it.title.toString() == app.getString(R.string.disconnect) }.actionIntent,
        )

        verify { session.disconnect() }
    }

    /** A lost connection shows only "Cancel reconnect": there is no session to mute. */
    @Test
    fun aLostConnectionOffersOnlyToCancelTheReconnect() {
        move(SessionState.Connected)
        move(SessionState.ConnectionLost(2_000, 1, lost))
        assertThat(postedActions()).containsExactly(app.getString(R.string.cancel_reconnect))
        assertThat(postedText(FOREGROUND_ID)).isEqualTo(app.getString(R.string.connection_lost_reconnecting))

        move(SessionState.Reconnecting(lost))
        assertThat(postedActions()).containsExactly(app.getString(R.string.cancel_reconnect))

        move(SessionState.Connected)
        assertThat(postedActions()).doesNotContain(app.getString(R.string.cancel_reconnect))
    }

    /** A reconnect restarting the foreground from the background is refused, so a loss keeps it. */
    @Test
    fun aLossAndTheRetryStayInTheForegroundWithoutStartingItAgain() {
        move(SessionState.Connected)
        service.refuseForegroundStarts()

        move(SessionState.ConnectionLost(2_000, 1, lost))
        move(SessionState.Reconnecting(lost))
        move(SessionState.Connected)

        assertThat(shadowOf(service).isForegroundStopped).isFalse()
        assertThat(sessions.chat.messages.value.map { it.body })
            .doesNotContain(app.getString(R.string.foreground_start_failed))
    }

    @Test
    fun theCancelActionGivesUpTheReconnect() {
        move(SessionState.ConnectionLost(2_000, 1, lost))

        pressNotificationAction(
            shadowOf(notificationManager).getNotification(FOREGROUND_ID)!!.actions
                .single { it.title.toString() == app.getString(R.string.cancel_reconnect) }.actionIntent,
        )

        verify { session.cancelReconnect() }
        assertThat(sessions.errorShown.value).isTrue()
    }

    @Test
    fun theEndOfTheSessionLeavesTheForegroundAndStopsTheService() {
        move(SessionState.Connected)

        move(SessionState.Disconnected())

        assertThat(shadowOf(service).isForegroundStopped).isTrue()
        assertThat(shadowOf(service).isStoppedBySelf).isTrue()
    }

    /** A connect that replaces the session keeps the service; only an idle one stops. */
    @Test
    fun aSessionReplacedOnTheSameTurnKeepsTheService() {
        move(SessionState.Connected)

        sessions.connect(SessionConfig())
        idleMainLooper()

        assertThat(shadowOf(service).isStoppedBySelf).isFalse()
        assertThat(foregroundText()).isEqualTo(app.getString(R.string.nomlaConnecting))
    }

    /** The replaced session's end is not this service's to render. */
    @Test
    fun aReplacedSessionIsNotRenderedAnyMore() {
        sessions.connect(SessionConfig())
        idleMainLooper()

        move(SessionState.Disconnected(lost))

        assertThat(reconnectPrompt()).isNull()
        assertThat(shadowOf(service).isForegroundStopped).isFalse()
    }

    /** The next session starts with the screen off, where the platform refuses the foreground. */
    private fun connectWithTheScreenOff() {
        move(SessionState.Disconnected())
        service.refuseForegroundStarts()
        installSession(mockk<Session>(relaxed = true).also { it.stubState(SessionState.Connecting) })
        idleMainLooper()
    }

    @Test
    fun aRefusedForegroundStartBecomesAWarningAndAPromptInsteadOfACrash() {
        connectWithTheScreenOff()

        assertThat(sessions.chat.messages.value.map { it.body })
            .containsExactly(app.getString(R.string.foreground_start_failed))
        assertThat(reconnectPrompt()!!.extras.getString(Notification.EXTRA_TEXT))
            .isEqualTo(app.getString(R.string.foreground_start_failed))
    }

    @Test
    fun aRefusalIsNotShownAsAPromptWhileTheAppIsVisible() {
        sessions.setAppVisible(true)

        connectWithTheScreenOff()

        assertThat(reconnectPrompt()).isNull()
        assertThat(sessions.chat.messages.value.map { it.body })
            .containsExactly(app.getString(R.string.foreground_start_failed))
    }

    @Test
    fun aRefusalPromptReplacesAnOlderPrompt() {
        move(SessionState.Disconnected(lost))
        service.refuseForegroundStarts()

        move(SessionState.Connecting)
        move(SessionState.Connected)

        assertThat(reconnectPrompt()!!.extras.getString(Notification.EXTRA_TEXT))
            .isEqualTo(app.getString(R.string.foreground_start_failed))
    }

    // Our own state

    @Test
    fun ourOwnMuteAndDeafenStateIsStoredAndShown() {
        move(SessionState.Connected)

        self(user(SELF, muted = true, deafened = false))
        assertThat(postedText(FOREGROUND_ID)).isEqualTo("Lobby · " + app.getString(R.string.self_status_muted))
        assertThat(Settings.getInstance(app).isMuted).isTrue()
        assertThat(Settings.getInstance(app).isDeafened).isFalse()

        self(user(SELF, muted = true, deafened = true))
        assertThat(postedText(FOREGROUND_ID))
            .isEqualTo("Lobby · " + app.getString(R.string.self_status_muted_deafened))
        assertThat(Settings.getInstance(app).isDeafened).isTrue()

        self(user(SELF))
        assertThat(postedText(FOREGROUND_ID)).isEqualTo("Lobby")
        assertThat(Settings.getInstance(app).isMuted).isFalse()
    }

    @Test
    fun theActionsOfferToUndoOurOwnMuteAndDeafness() {
        move(SessionState.Connected)

        self(user(SELF, muted = true, deafened = true))
        assertThat(postedActions()).containsAtLeast(app.getString(R.string.unmute), app.getString(R.string.undeafen))

        self(user(SELF))
        assertThat(postedActions()).containsAtLeast(app.getString(R.string.mute), app.getString(R.string.deafen))
    }

    @Test
    fun aSessionSynchronizedMutedOffersToUnmute() {
        self(user(SELF, muted = true, deafened = true))

        move(SessionState.Connected)

        assertThat(postedActions()).containsAtLeast(app.getString(R.string.unmute), app.getString(R.string.undeafen))
    }

    /** What the server says at synchronization is not a change: the stored state is restored instead. */
    @Test
    fun theStateFoundAtSynchronizationIsNotStored() {
        Settings.getInstance(app).setMutedAndDeafened(true, false)

        move(SessionState.Connected)

        assertThat(Settings.getInstance(app).isMuted).isTrue()
        verify { session.actions.setSelfMuteDeafState(true, false) }
    }

    @Test
    fun deafenedWithoutMuteReadsAsDeafened() {
        move(SessionState.Connected)

        self(user(SELF, muted = false, deafened = true))

        assertThat(postedText(FOREGROUND_ID)).isEqualTo("Lobby · " + app.getString(R.string.self_status_deafened))
    }

    @Test
    fun somebodyElsesStateChangesNothing() {
        move(SessionState.Connected)

        val me = user(SELF)
        val other = user(SELF + 1, muted = true, deafened = true)
        model.value = serverState(self = SELF) {
            channel(0, "Root")
            channel(LOBBY, "Lobby")
            user(me)
            user(other)
        }
        idleMainLooper()

        assertThat(postedText(FOREGROUND_ID)).isEqualTo("Lobby")
        assertThat(Settings.getInstance(app).isMuted).isFalse()
    }

    @Test
    fun aModelWithoutOurUserChangesNothing() {
        self(null)
        move(SessionState.Connected)

        self(null)

        assertThat(postedText(FOREGROUND_ID)).isEqualTo(app.getString(R.string.connected))
        assertThat(Settings.getInstance(app).isMuted).isFalse()
    }

    @Test
    fun ourOwnStateOutsideTheForegroundDoesNotEnterIt() {
        move(SessionState.Disconnected())

        self(user(SELF, muted = true))
        emit(NomlaEvent.PermissionDenied(NomlaEvent.DenyType.OTHER, "no"))

        assertThat(shadowOf(notificationManager).getNotification(FOREGROUND_ID)).isNull()
    }

    @Test
    fun aPermissionDenialRepostsTheNotification() {
        val before = shadowOf(notificationManager).getNotification(FOREGROUND_ID)

        emit(NomlaEvent.PermissionDenied(NomlaEvent.DenyType.OTHER, "no"))

        assertThat(shadowOf(notificationManager).getNotification(FOREGROUND_ID)).isNotSameInstanceAs(before)
    }

    @Test
    fun aPermissionDenialRepostsNothingWhileTheAppIsVisible() {
        val before = shadowOf(notificationManager).getNotification(FOREGROUND_ID)
        sessions.setAppVisible(true)

        emit(NomlaEvent.PermissionDenied(NomlaEvent.DenyType.OTHER, "no"))

        assertThat(shadowOf(notificationManager).getNotification(FOREGROUND_ID)).isSameInstanceAs(before)
    }

    // The reconnect prompt

    @Test
    fun anEndWithAReasonShowsTheReconnectPrompt() {
        move(SessionState.Disconnected(lost))

        assertThat(shadowOf(service).isForegroundStopped).isTrue()
        val prompt = reconnectPrompt()!!
        assertThat(prompt.extras.getString(Notification.EXTRA_TEXT)).isEqualTo("socket reset")
        assertThat(prompt.actions.single().title.toString()).isEqualTo(app.getString(R.string.reconnect))
    }

    /** The prompt goes when the service does, so the service stays until the prompt is gone. */
    @Test
    fun theServiceStaysWhileThePromptIsUpAndStopsOnceItIsDismissed() {
        move(SessionState.Disconnected(lost))
        assertThat(shadowOf(service).isStoppedBySelf).isFalse()

        pressNotificationAction(reconnectPrompt()!!.deleteIntent)

        assertThat(sessions.errorShown.value).isTrue()
        assertThat(shadowOf(service).isStoppedBySelf).isTrue()
    }

    @Test
    fun thePromptsReconnectConnectsANewSessionWithTheLastConfiguration() {
        val config = SessionConfig()
        every { session.config } returns config
        move(SessionState.Disconnected(lost))

        pressNotificationAction(reconnectPrompt()!!.actions.single().actionIntent)

        assertThat(created.single()).isSameInstanceAs(config)
    }

    @Test
    fun anEndWithAReasonShowsNoPromptWhileTheAppIsVisible() {
        sessions.setAppVisible(true)

        move(SessionState.Disconnected(lost))

        assertThat(reconnectPrompt()).isNull()
    }

    @Test
    fun aCleanEndShowsNoPrompt() {
        move(SessionState.Disconnected())

        assertThat(shadowOf(service).isForegroundStopped).isTrue()
        assertThat(reconnectPrompt()).isNull()
    }

    /** The certificate dialog is the app's to show; a prompt to reconnect would just fail again. */
    @Test
    fun aCertificateProblemShowsNoPrompt() {
        move(SessionState.Disconnected(DisconnectReason.TlsUntrusted(listOf(mockk<X509Certificate>()))))

        assertThat(reconnectPrompt()).isNull()
    }

    /** The user asked for it, so there is nothing to report. */
    @Test
    fun cancellingTheReconnectEndsWithoutAPrompt() {
        move(SessionState.ConnectionLost(2_000, 1, lost))
        every { session.cancelReconnect() } answers { state.value = SessionState.Disconnected(lost) }

        sessions.cancelReconnect()
        idleMainLooper()

        assertThat(reconnectPrompt()).isNull()
        assertThat(shadowOf(service).isForegroundStopped).isTrue()
    }

    @Test
    fun acknowledgingTheErrorHidesThePrompt() {
        move(SessionState.Disconnected(lost))

        sessions.markErrorShown()
        idleMainLooper()

        assertThat(reconnectPrompt()).isNull()
    }

    @Test
    fun aNewSessionHidesThePromptLeftFromTheLastOne() {
        move(SessionState.Disconnected(lost))
        assertThat(reconnectPrompt()).isNotNull()

        sessions.connect(SessionConfig())
        idleMainLooper()

        assertThat(reconnectPrompt()).isNull()
    }

    @Test
    fun withTorTheConnectedTextAndThePromptSaySo() {
        preferences().edit().putBoolean(Settings.USE_TOR.key, true).commit()

        move(SessionState.Connected)
        assertThat(postedText(FOREGROUND_ID)).isEqualTo("Lobby (Tor)")

        move(SessionState.Disconnected(lost))
        assertThat(reconnectPrompt()!!.extras.getString(Notification.EXTRA_TEXT)).isEqualTo("socket reset (Tor)")
    }

    @Test
    fun aNewPromptReplacesTheOldOne() {
        move(SessionState.Disconnected(lost))
        move(SessionState.Disconnected(DisconnectReason.Network("again", null)))

        assertThat(reconnectPrompt()!!.extras.getString(Notification.EXTRA_TEXT)).isEqualTo("again")
    }

    @Test
    fun dismissingTheChatNotificationLeavesThePromptAlone() {
        move(SessionState.Disconnected(lost))

        sessions.setAppVisible(true)
        idleMainLooper()

        assertThat(reconnectPrompt()).isNotNull()
    }

    // Chat notifications and text-to-speech

    /** The messages of the one posted chat notification. */
    private fun postedMessages(): List<NotificationCompat.MessagingStyle.Message> {
        val posted = shadowOf(notificationManager).getNotification(MESSAGE_ID)!!
        return NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted)!!.messages
    }

    private fun replyIntent(text: String): Intent {
        val intent = Intent(app, NomlaService::class.java).setAction(NomlaMessageNotification.ACTION_REPLY)
        val input = RemoteInput.Builder("reply").build()
        RemoteInput.addResultsToIntent(arrayOf(input), intent, Bundle().apply { putCharSequence("reply", text) })
        return intent
    }

    @Test
    fun aMessageFromTheServerIsNotifiedAsFromTheServer() {
        preferences().edit().putBoolean(Settings.CHAT_NOTIFY.key, true).commit()

        emit(NomlaEvent.TextMessage(textMessage("motd", actor = null)))

        val message = postedMessages().single()
        assertThat(message.person?.name.toString()).isEqualTo(app.getString(R.string.server))
        assertThat(message.text.toString()).isEqualTo("motd")
    }

    @Test
    fun anInlineReplyGoesToOurChannelAndJoinsTheNotification() {
        move(SessionState.Connected)
        preferences().edit().putBoolean(Settings.CHAT_NOTIFY.key, true).commit()
        emit(NomlaEvent.TextMessage(textMessage("coming?", actor = null)))

        service.onStartCommand(replyIntent(" on my way "), 0, 1)

        verify { session.actions.sendChannelTextMessage(LOBBY, HtmlUtils.markupOutgoingMessage("on my way"), false) }
        assertThat(postedMessages().last().text.toString()).isEqualTo("on my way")
    }

    @Test
    fun anInlineReplyWithoutAConnectedSessionSendsNothingAndRemovesTheNotification() {
        preferences().edit().putBoolean(Settings.CHAT_NOTIFY.key, true).commit()
        emit(NomlaEvent.TextMessage(textMessage("coming?")))

        service.onStartCommand(replyIntent("hello"), 0, 1)

        verify(exactly = 0) { session.actions.sendChannelTextMessage(any(), any(), any()) }
        assertThat(shadowOf(notificationManager).getNotification(MESSAGE_ID)).isNull()
    }

    @Test
    fun aReceivedMessageIsNotifiedOnlyWhenChatNotificationsAreOn() {
        preferences().edit().putBoolean(Settings.CHAT_NOTIFY.key, false).commit()
        emit(NomlaEvent.TextMessage(textMessage("ping")))
        assertThat(shadowOf(notificationManager).getNotification(MESSAGE_ID)).isNull()

        preferences().edit().putBoolean(Settings.CHAT_NOTIFY.key, true).commit()
        emit(NomlaEvent.TextMessage(textMessage("ping")))
        assertThat(shadowOf(notificationManager).getNotification(MESSAGE_ID)).isNotNull()
    }

    @Test
    fun aNotifiedMessageShowsItsTextWithoutMarkup() {
        preferences().edit().putBoolean(Settings.CHAT_NOTIFY.key, true).commit()

        emit(NomlaEvent.TextMessage(textMessage("<b>hi</b> <a href=\"https://x.example\">there</a>")))

        val message = postedMessages().single()
        assertThat(message.text.toString()).isEqualTo("hi there")
        assertThat(message.person?.name.toString()).isEqualTo("alice")
    }

    /** The app shows the chat itself, so its notification goes when a screen of the app shows. */
    @Test
    fun theAppBecomingVisibleDismissesTheChatNotification() {
        preferences().edit().putBoolean(Settings.CHAT_NOTIFY.key, true).commit()
        emit(NomlaEvent.TextMessage(textMessage("ping")))

        sessions.setAppVisible(true)
        idleMainLooper()

        assertThat(shadowOf(notificationManager).getNotification(MESSAGE_ID)).isNull()
    }

    @Test
    fun theEndOfTheSessionDismissesTheChatNotification() {
        preferences().edit().putBoolean(Settings.CHAT_NOTIFY.key, true).commit()
        emit(NomlaEvent.TextMessage(textMessage("ping")))

        move(SessionState.Disconnected())

        assertThat(shadowOf(notificationManager).getNotification(MESSAGE_ID)).isNull()
    }

    private fun installTts(): TextToSpeech {
        preferences().edit().putBoolean(Settings.USE_TTS.key, true).commit()
        return textToSpeech
    }

    private fun spoken(tts: TextToSpeech): List<String> {
        val texts = mutableListOf<CharSequence>()
        verify(atLeast = 0) { tts.speak(capture(texts), any(), any(), any()) }
        return texts.map { it.toString() }
    }

    @Test
    fun aReceivedMessageIsSpokenWithItsSenderWhenTextToSpeechIsOn() {
        val tts = installTts()

        emit(NomlaEvent.TextMessage(textMessage("<b>hi</b> there")))

        verify(exactly = 1) {
            val expected = app.getString(R.string.notification_message, "alice", "hi there")
            tts.speak(expected, TextToSpeech.QUEUE_ADD, null, null)
        }
    }

    @Test
    fun nothingIsSpokenWhenTextToSpeechIsOff() {
        val tts = installTts()
        preferences().edit().putBoolean(Settings.USE_TTS.key, false).commit()

        emit(NomlaEvent.TextMessage(textMessage("hi")))

        assertThat(spoken(tts)).isEmpty()
    }

    @Test
    fun nothingIsSpokenWhileDeafened() {
        self(user(SELF, muted = true, deafened = true))
        val tts = installTts()

        emit(NomlaEvent.TextMessage(textMessage("hi")))

        assertThat(spoken(tts)).isEmpty()
    }

    @Test
    fun aMessageLongerThanTheThresholdIsNotSpoken() {
        val tts = installTts()
        val prefix = app.getString(R.string.notification_message, "alice", "")
        val atThreshold = "x".repeat(NomlaService.TTS_THRESHOLD - prefix.length)

        emit(NomlaEvent.TextMessage(textMessage(atThreshold)))
        emit(NomlaEvent.TextMessage(textMessage(atThreshold + "y")))

        assertThat(spoken(tts)).containsExactly(prefix + atThreshold)
    }

    @Test
    fun shortMessagesSpeakOnlyTheHostOfABareLink() {
        val tts = installTts()
        preferences().edit().putBoolean(Settings.SHORT_TTS_MESSAGES.key, true).commit()

        emit(
            NomlaEvent.TextMessage(
                textMessage(
                    """see <a href="https://example.org/a/b">https://example.org/a/b</a> and """ +
                        """<a href="https://other.org/x">named</a>""",
                ),
            ),
        )

        val link = app.getString(R.string.chat_message_tts_short_link, "example.org")
        assertThat(spoken(tts)).containsExactly(
            app.getString(R.string.notification_message, "alice", "see $link and named"),
        )
    }

    @Test
    fun withoutShortMessagesTheLinkIsSpokenInFull() {
        val tts = installTts()

        emit(NomlaEvent.TextMessage(textMessage("see <a href=\"https://example.org/a\">https://example.org/a</a>")))

        assertThat(spoken(tts)).containsExactly(
            app.getString(R.string.notification_message, "alice", "see https://example.org/a"),
        )
    }

    @Test
    fun turningTextToSpeechOffShutsItDownAndOnCreatesIt() {
        val tts = installTts()

        preferences().edit().putBoolean(Settings.USE_TTS.key, false).commit()
        verify(exactly = 1) { tts.shutdown() }
        assertThat(service.tts).isNull()

        preferences().edit().putBoolean(Settings.USE_TTS.key, true).commit()
        assertThat(service.tts).isNotNull()
    }

    /** Read when the service starts; nothing else would until the setting changes. */
    @Test
    fun textToSpeechOnAtStartIsCreatedAtStart() {
        preferences().edit().putBoolean(Settings.USE_TTS.key, true).commit()

        val fresh = createNomlaService()

        assertThat(fresh.get().tts).isNotNull()
        fresh.destroy()
    }

    // Synchronization and its end

    @Test
    fun synchronizingRestoresTheStoredMuteAndDeafenState() {
        preferences().edit().putBoolean(Settings.MUTED.key, true).putBoolean(Settings.DEAFENED.key, true).commit()

        move(SessionState.Connected)

        verify(exactly = 1) { session.actions.setSelfMuteDeafState(true, true) }
    }

    @Test
    fun synchronizingRestoresADeafenStoredWithoutMute() {
        preferences().edit().putBoolean(Settings.DEAFENED.key, true).commit()

        move(SessionState.Connected)

        verify(exactly = 1) { session.actions.setSelfMuteDeafState(false, true) }
    }

    @Test
    fun synchronizingSendsNoStateWhenNeitherIsStored() {
        move(SessionState.Connected)

        verify(exactly = 0) { session.actions.setSelfMuteDeafState(any(), any()) }
    }

    /** A reconnect synchronizes again, and the stored state is restored again. */
    @Test
    fun everySynchronizationRestoresTheStoredState() {
        preferences().edit().putBoolean(Settings.MUTED.key, true).commit()

        move(SessionState.Connected)
        move(SessionState.ConnectionLost(1L, 1, lost))
        move(SessionState.Reconnecting(lost))
        move(SessionState.Connected)

        verify(exactly = 2) { session.actions.setSelfMuteDeafState(true, false) }
    }

    /** Other apps (automation, headset helpers) send the talk broadcast: exported on purpose. */
    @Test
    fun synchronizingStartsListeningForExportedTalkBroadcasts() {
        move(SessionState.Connected)

        val receiver = talkReceivers().single()
        assertThat(receiver.flags and android.content.Context.RECEIVER_EXPORTED).isNotEqualTo(0)
    }

    @Test
    fun synchronizingLeavesTheHotCornerAloneWhenNotAskedFor() {
        move(SessionState.Connected)

        verify(exactly = 0) { hotCorner.isShown = true }
        assertThat(service.proximityLock).isNull()
    }

    @Test
    fun synchronizingShowsTheHotCornerWhenAskedFor() {
        preferences().edit().putString(Settings.HOT_CORNER.key, Settings.ARRAY_HOT_CORNER_TOP_LEFT).commit()
        verify(exactly = 0) { hotCorner.isShown = true }

        move(SessionState.Connected)

        verify(exactly = 1) { hotCorner.isShown = true }
    }

    @Test
    fun aLostConnectionTearsDownWhatTheSessionShowed() {
        move(SessionState.Connected)
        route.value = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE

        move(SessionState.ConnectionLost(1L, 1, lost))

        assertThat(talkReceivers()).isEmpty()
        verify { overlay.hide() }
        verify { hotCorner.isShown = false }
        assertThat(service.proximityLock).isNull()
    }

    // The audio route

    private fun proximityLockHeld(): Boolean {
        val lock = service.proximityLock
        return lock != null && lock.isHeld && shadowOf(lock).tag == "Nomla:Proximity" &&
            ShadowPowerManager.getLatestWakeLock() === lock
    }

    @Test
    fun theEarpieceTurnsTheProximitySensorOnAndAnythingElseOff() {
        route.value = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        idleMainLooper()
        assertThat(proximityLockHeld()).isTrue()

        route.value = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        idleMainLooper()
        assertThat(proximityLockHeld()).isFalse()
    }

    @Test
    fun aRepeatedEarpieceReportKeepsOneLockAndLeaksNone() {
        service.applyAudioRoute(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        val first = service.proximityLock!!

        service.applyAudioRoute(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        service.applyAudioRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

        assertThat(first.isHeld).isFalse()
        assertThat(proximityLockHeld()).isFalse()
    }

    // The notification actions (through NotificationActionReceiver) and the talk keys

    @Test
    fun muteToggleFlipsMuteAndDropsDeafenWhenUnmuting() {
        self(user(SELF, muted = true, deafened = true))
        move(SessionState.Connected)

        press(NotificationActionReceiver.ACTION_MUTE)

        verify { session.actions.setSelfMuteDeafState(false, false) }
    }

    @Test
    fun muteToggleKeepsDeafenWhenMuting() {
        self(user(SELF, muted = false, deafened = true))
        move(SessionState.Connected)

        press(NotificationActionReceiver.ACTION_MUTE)

        verify { session.actions.setSelfMuteDeafState(true, true) }
    }

    @Test
    fun deafenToggleSetsBothFromTheDeafenState() {
        move(SessionState.Connected)
        press(NotificationActionReceiver.ACTION_DEAFEN)
        self(user(SELF, muted = true, deafened = true))
        press(NotificationActionReceiver.ACTION_DEAFEN)

        verify { session.actions.setSelfMuteDeafState(true, true) }
        verify { session.actions.setSelfMuteDeafState(false, false) }
    }

    /** A stale notification button outside a synchronized session does nothing, and throws nothing. */
    @Test
    fun theTogglesDoNothingWithoutASynchronizedSessionOrOurUser() {
        press(NotificationActionReceiver.ACTION_MUTE)
        press(NotificationActionReceiver.ACTION_DEAFEN)
        move(SessionState.Connected)
        self(null)
        press(NotificationActionReceiver.ACTION_MUTE)
        press(NotificationActionReceiver.ACTION_DEAFEN)

        verify(exactly = 0) { session.actions.setSelfMuteDeafState(any(), any()) }
    }

    @Test
    fun theHotCornerDrivesTheTalkKeys() {
        move(SessionState.Connected)
        preferences().edit()
            .putString(Settings.INPUT_METHOD.key, TransmitMode.PUSH_TO_TALK.preferenceValue)
            .putBoolean(Settings.PTT_TOGGLE.key, false)
            .commit()

        service.hotCornerListener.onHotCornerDown()
        verify { session.audio.setTalking(true) }
        service.hotCornerListener.onHotCornerUp()
        verify { session.audio.setTalking(false) }
    }

    @Test
    fun theOverlayToggleShowsAHiddenOverlayWhenAllowed() {
        move(SessionState.Connected)
        every { overlay.isShown } returns false
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)

        toggleOverlay()

        verify(exactly = 1) { overlay.show() }
    }

    @Test
    fun theOverlayToggleShowsNothingWithoutThePermission() {
        move(SessionState.Connected)
        every { overlay.isShown } returns false
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)

        toggleOverlay()

        verify(exactly = 0) { overlay.show() }
    }

    @Test
    fun theOverlayToggleHidesAShownOverlay() {
        every { overlay.isShown } returns true

        toggleOverlay()

        verify(exactly = 1) { overlay.hide() }
        verify(exactly = 0) { overlay.show() }
    }

    @Test
    fun switchingToPushToTalkShowsTheOverlayButton() {
        preferences().edit().putString(Settings.INPUT_METHOD.key, TransmitMode.PUSH_TO_TALK.preferenceValue).commit()
        preferences().edit().putString(Settings.INPUT_METHOD.key, TransmitMode.VOICE_ACTIVITY.preferenceValue).commit()

        verify(exactly = 1) { overlay.setPushToTalkShown(true) }
        verify(exactly = 1) { overlay.setPushToTalkShown(false) }
    }

    @Test
    fun theHotCornerPreferenceMovesItAndShowsItOnlyWhileConnected() {
        preferences().edit().putString(Settings.HOT_CORNER.key, Settings.ARRAY_HOT_CORNER_TOP_LEFT).commit()
        verify { hotCorner.gravity = Settings.getInstance(app).hotCornerGravity }
        verify(exactly = 1) { hotCorner.isShown = false }

        state.value = SessionState.Connected
        service.onPreferenceChanged(Settings.HOT_CORNER.key)
        verify(exactly = 2) { hotCorner.isShown = true }

        preferences().edit().putString(Settings.HOT_CORNER.key, Settings.ARRAY_HOT_CORNER_NONE).commit()
        verify(exactly = 2) { hotCorner.isShown = false }
    }

    // The talk click

    private var clicks = 0

    /** All five clauses true; each test below turns exactly one of them false. */
    private fun clickReady() {
        replaceParts { it.copy(keyClick = { clicks++ }) }
        every { session.audio.transmitMode } returns TransmitMode.PUSH_TO_TALK
        preferences().edit().putBoolean(Settings.PTT_SOUND.key, true).commit()
        move(SessionState.Connected)
    }

    private fun talk(session: Int = SELF, state: TalkState = TalkState.TALKING) {
        talkStates.value = mapOf(session to state)
        idleMainLooper()
    }

    @Test
    fun startingToTalkInPushToTalkClicks() {
        clickReady()
        talk()
        talkStates.value = emptyMap()
        idleMainLooper()
        talk()
        assertThat(clicks).isEqualTo(2)
    }

    @Test
    fun noClickWithoutASynchronizedSession() {
        clickReady()
        state.value = SessionState.Reconnecting(lost)
        talk()
        assertThat(clicks).isEqualTo(0)
    }

    @Test
    fun noClickForSomebodyElse() {
        clickReady()
        talk(session = SELF + 1)
        assertThat(clicks).isEqualTo(0)
    }

    @Test
    fun noClickOutsidePushToTalk() {
        clickReady()
        every { session.audio.transmitMode } returns TransmitMode.VOICE_ACTIVITY
        talk()
        assertThat(clicks).isEqualTo(0)
    }

    @Test
    fun noClickWhenTheTalkStateIsNotTalking() {
        clickReady()
        talk(state = TalkState.WHISPERING)
        assertThat(clicks).isEqualTo(0)
    }

    @Test
    fun noClickWhenTheSoundIsOff() {
        clickReady()
        preferences().edit().putBoolean(Settings.PTT_SOUND.key, false).commit()
        talk()
        assertThat(clicks).isEqualTo(0)
    }

    @Test
    fun noClickBeforeOurSessionIsKnown() {
        self(null)
        clickReady()
        talk()
        assertThat(clicks).isEqualTo(0)
    }

    // The media session and the end of the service

    @Test
    fun aSynchronizedSessionHoldsAMediaSessionUntilTheServiceIsDestroyed() {
        val mediaSession = service.mediaSession!!
        assertThat(mediaSession.isActive).isFalse()

        move(SessionState.Connected)
        assertThat(mediaSession.isActive).isTrue()

        controller.destroy()
        destroyed = true
        idleMainLooper()
        assertThat(mediaSession.isActive).isFalse()

        // Really detached, not merely inactive: a later synchronization must not revive it.
        move(SessionState.ConnectionLost(1L, 1, lost))
        move(SessionState.Connected)
        assertThat(mediaSession.isActive).isFalse()
    }

    /** Without the service the microphone is dead in the background, so the session goes with it. */
    @Test
    fun destroyingTheServiceDuringASessionDisconnectsIt() {
        move(SessionState.Connected)

        controller.destroy()
        destroyed = true

        verify { session.disconnect() }
    }

    @Test
    fun destroyingTheServiceLetsGoOfEverything() {
        val tts = installTts()
        preferences().edit().putBoolean(Settings.CHAT_NOTIFY.key, true).commit()
        move(SessionState.Connected)
        route.value = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        move(SessionState.Disconnected(lost))
        emit(NomlaEvent.TextMessage(textMessage("ping")))
        assertThat(shadowOf(notificationManager).allNotifications).hasSize(2)

        controller.destroy()
        destroyed = true
        idleMainLooper()

        verify { tts.shutdown() }
        assertThat(talkReceivers()).isEmpty()
        assertThat(shadowOf(service).isForegroundStopped).isTrue()
        assertThat(shadowOf(notificationManager).allNotifications).isEmpty()
        assertThat(service.proximityLock).isNull()
        // Nothing follows the session or the preferences any more.
        emit(NomlaEvent.TextMessage(textMessage("after")))
        assertThat(shadowOf(notificationManager).allNotifications).isEmpty()
        preferences().edit().putString(Settings.INPUT_METHOD.key, TransmitMode.PUSH_TO_TALK.preferenceValue).commit()
        verify(exactly = 0) { overlay.setPushToTalkShown(any()) }
    }

    private companion object {
        const val SELF = 7
        const val LOBBY = 4
        const val FOREGROUND_ID = 1
        const val MESSAGE_ID = 2
        const val RECONNECT_ID = 3
    }
}
