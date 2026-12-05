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
import koeln.becker.nomla.mumble.protobuf.MumbleUDP
import java.nio.ByteBuffer

/* The ping reply: version, the request's identifier, users, maximum users, bandwidth; the app reads three. */
private const val VERSION_OFFSET = 0
private const val CURRENT_USERS_OFFSET = 12
private const val MAXIMUM_USERS_OFFSET = 16

/** The legacy version is `major.minor.patch`, an unsigned byte each, in the low three bytes. */
private const val MAJOR_SHIFT = 16
private const val MINOR_SHIFT = 8
private const val BYTE_MASK = 0xFF

/**
 * A 1.5 server cannot fit its patch number into the legacy byte and sends 255 instead (1.5.939
 * answers 1.5.255), so 255 means "unknown" and is left out of the version string.
 */
private const val LEGACY_PATCH_CLAMPED = 0xFF

/** The version v2 is `major.minor.patch`, sixteen bits each, above sixteen reserved bits. */
private const val V2_MAJOR_SHIFT = 48
private const val V2_MINOR_SHIFT = 32
private const val V2_PATCH_SHIFT = 16
private const val V2_PART_MASK = 0xFFFFL

/**
 * A server's answer to a UDP ping. A [isDummy] response, the one without a [server], stands for a
 * ping that got no answer.
 *
 * [version] is in the legacy `0xMMmmpp` format whatever the reply's format, so versions compare as
 * numbers; [versionString] is the exact version when the server sent one.
 */
class ServerInfoResponse private constructor(
    val server: Server?,
    val version: Int,
    val versionString: String,
    val currentUsers: Int,
    val maximumUsers: Int,
    val latency: Int,
) {
    val isDummy: Boolean get() = server == null

    /** Parses the 24-byte legacy ping reply [response] from [server]. */
    constructor(server: Server, response: ByteArray, latency: Int) : this(
        server = server,
        version = ByteBuffer.wrap(response).getInt(VERSION_OFFSET),
        versionString = legacyVersionString(ByteBuffer.wrap(response).getInt(VERSION_OFFSET)),
        currentUsers = ByteBuffer.wrap(response).getInt(CURRENT_USERS_OFFSET),
        maximumUsers = ByteBuffer.wrap(response).getInt(MAXIMUM_USERS_OFFSET),
        latency = latency,
    )

    /** Takes the extended information of a 1.5 server's protobuf ping reply [reply] from [server]. */
    constructor(server: Server, reply: MumbleUDP.Ping, latency: Int) : this(
        server = server,
        version = legacyVersionOf(reply.serverVersionV2),
        versionString = v2VersionString(reply.serverVersionV2),
        currentUsers = reply.userCount,
        maximumUsers = reply.maxUserCount,
        latency = latency,
    )

    constructor() : this(null, 0, "", 0, 0, 0)
}

private fun legacyVersionString(version: Int): String {
    val major = (version shr MAJOR_SHIFT) and BYTE_MASK
    val minor = (version shr MINOR_SHIFT) and BYTE_MASK
    val patch = version and BYTE_MASK
    return if (patch == LEGACY_PATCH_CLAMPED) "$major.$minor" else "$major.$minor.$patch"
}

private fun v2Part(version: Long, shift: Int): Int = ((version shr shift) and V2_PART_MASK).toInt()

private fun v2VersionString(version: Long): String =
    "${v2Part(version, V2_MAJOR_SHIFT)}.${v2Part(version, V2_MINOR_SHIFT)}.${v2Part(version, V2_PATCH_SHIFT)}"

/** The legacy encoding of a version v2, each part capped at a byte as a 1.5 server caps it. */
private fun legacyVersionOf(version: Long): Int {
    fun part(shift: Int) = minOf(v2Part(version, shift), BYTE_MASK)
    return (part(V2_MAJOR_SHIFT) shl MAJOR_SHIFT) or (part(V2_MINOR_SHIFT) shl MINOR_SHIFT) or part(V2_PATCH_SHIFT)
}
