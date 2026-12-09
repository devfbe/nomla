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
package koeln.becker.nomla.audio

import android.content.Context
import android.content.res.Resources
import android.media.AudioManager
import koeln.becker.nomla.mumble.Session
import koeln.becker.nomla.mumble.audio.routing.AudioDeviceCategory
import koeln.becker.nomla.mumble.audio.routing.CommunicationDevice
import koeln.becker.nomla.mumble.audio.routing.PreferredAudioDevice
import koeln.becker.nomla.mumble.audio.routing.listCommunicationDevices
import koeln.becker.nomla.R
import koeln.becker.nomla.Settings

/**
 * One entry of the audio device chooser; a null [id] is "Automatic". A Bluetooth headset has two
 * entries: with its own microphone, and with the phone's ([phoneMicrophone]), where it only plays.
 */
data class AudioDeviceChoice(
    val id: Int?,
    val label: String,
    val selected: Boolean,
    val phoneMicrophone: Boolean = false,
)

/**
 * The audio device chooser and the echo switch. [session] is the session while connected, else
 * null; without one a choice is only saved. Which microphone goes with a Bluetooth headset is the
 * global [Settings.isBluetoothMediaPlayback], which a choice of a headset writes.
 */
class AudioDeviceControls(
    private val context: Context,
    private val settings: Settings,
    private val session: () -> Session?,
) {
    /**
     * "Automatic", then the session's devices, or without a session the ones the platform offers for
     * calls; a Bluetooth headset twice, with its own microphone, then with the phone's. The saved
     * device is selected while voice goes to it (or, without a session, while it is there), a
     * headset in the entry of the microphone setting, otherwise "Automatic". Read anew on every
     * call, so a headset switched on shows up.
     */
    fun choices(): List<AudioDeviceChoice> {
        val session = session()
        val devices = devices(session)
        val active = session?.audio?.activeDevice
        val saved = settings.preferredAudioDevice
        val phoneMicrophone = settings.isBluetoothMediaPlayback
        val selected = devices.firstOrNull { saved?.matches(it) == true && (session == null || it.id == active?.id) }
        val resources = context.resources
        val automatic = if (selected == null && active != null) {
            resources.getString(R.string.audio_device_automatic_current, label(resources, active, phoneMicrophone))
        } else {
            resources.getString(R.string.audio_device_automatic)
        }
        return listOf(AudioDeviceChoice(null, automatic, selected == null)) + devices.flatMap { device ->
            val isSelected = device.id == selected?.id
            if (isBluetooth(device)) {
                listOf(false, true).map { phone ->
                    val label = label(resources, device, phone)
                    AudioDeviceChoice(device.id, label, isSelected && phone == phoneMicrophone, phone)
                }
            } else {
                listOf(AudioDeviceChoice(device.id, AudioDeviceLabels.label(resources, device), isSelected))
            }
        }
    }

    /** [device]'s name, for a headset with the microphone that [phoneMicrophone] picks. */
    private fun label(resources: Resources, device: CommunicationDevice, phoneMicrophone: Boolean): String {
        val name = AudioDeviceLabels.label(resources, device)
        if (!isBluetooth(device)) return name
        val format = if (phoneMicrophone) {
            R.string.audio_device_bluetooth_phone_mic
        } else {
            R.string.audio_device_bluetooth_headset_mic
        }
        return resources.getString(format, name)
    }

    /** The session's devices, or without one what the platform offers, read without routing. */
    private fun devices(session: Session?): List<CommunicationDevice> =
        session?.audio?.devices ?: listCommunicationDevices(context.getSystemService(AudioManager::class.java))

    /**
     * Saves [choice]'s device, or "Automatic" for a null id; with a session it also takes effect now.
     * Saved first, so the session already routes by the new preference when the explicit choice
     * arrives; for a Bluetooth headset the microphone setting goes first of all, so the session
     * routes it as media or as a call from the start. Without a session nothing is routed: that
     * would put the phone in call mode and duck other apps.
     */
    fun choose(choice: AudioDeviceChoice) {
        val session = session()
        val id = choice.id
        if (id == null) {
            settings.preferredAudioDevice = null
            session?.audio?.selectAutomaticDevice()
        } else {
            // Gone since the choices were read: nothing to save.
            val device = devices(session).firstOrNull { it.id == id } ?: return
            if (isBluetooth(device)) settings.isBluetoothMediaPlayback = choice.phoneMicrophone
            settings.preferredAudioDevice = PreferredAudioDevice.of(device)
            session?.audio?.selectDevice(device.id)
        }
    }

    /**
     * The kind of device the echo switch is for: the active one's with a session (null while the
     * session has none), else the saved device's, else the speaker's, as the microphone test plays.
     * Null too for a headset with the phone's microphone: it plays as media, where no canceller runs.
     */
    val echoCategory: AudioDeviceCategory?
        get() {
            val session = session()
            val category = if (session != null) {
                session.audio.activeDevice?.let { AudioDeviceCategory.of(it.type) } ?: return null
            } else {
                settings.preferredAudioDevice?.let { AudioDeviceCategory.of(it.type) } ?: AudioDeviceCategory.SPEAKER
            }
            return category.takeUnless { it == AudioDeviceCategory.BLUETOOTH && settings.isBluetoothMediaPlayback }
        }

    /** What runs, or will run, on a device of [echoCategory]. */
    val isEchoCancellationEnabled: Boolean
        get() = session()?.audio?.isEchoCancellationEnabled
            ?: echoCategory?.let(settings::isEchoCancellationEnabled) ?: false

    /** Remembers the choice for [echoCategory]'s kind; a session applies it live and on every routing. */
    fun setEchoCancellationEnabled(enabled: Boolean) {
        val category = echoCategory ?: return
        settings.setEchoCancellationOverride(category, enabled)
    }
}

private fun isBluetooth(device: CommunicationDevice) =
    AudioDeviceCategory.of(device.type) == AudioDeviceCategory.BLUETOOTH
