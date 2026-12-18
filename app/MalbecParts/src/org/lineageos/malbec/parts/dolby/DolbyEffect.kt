/*
 * SPDX-FileCopyrightText: 2023-24 Paranoid Android
 * SPDX-License-Identifier: Apache-2.0
 *
 * Parameter protocol adapted from co.aospa.dolby.DolbyAudioEffect.
 */

package org.lineageos.malbec.parts.dolby

import android.media.audiofx.AudioEffect
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.delay

internal data class DolbyState(
    val enabled: Boolean,
    val profile: Int,
    val headphone: Boolean,
    val speaker: Boolean,
    val leveler: Boolean,
    val intelligentEq: Int,
    val dialogue: Int,
    val bass: Boolean,
    val gains: List<Int>,
)

/**
 * The vendor audio policy attaches DAP to each music session. Session zero is
 * only a control handle. Calling AudioEffect.setEnabled here would add a second
 * processor to the output mix. Dolby Media Service persists its own settings.
 */
internal class DolbyEffect : AutoCloseable {
    private val effect = AudioEffect(AudioEffect.EFFECT_TYPE_NULL, DAP, 100, 0)

    override fun close() = effect.release()

    fun state(): DolbyState {
        // Without the tuning database the HAL reports success and returns zeros.
        check(File("/vendor/etc/dolby/dax-default.xml").isFile)
        val profile = read(VALUES + PROFILE).single()
        check(profile >= 0)
        fun parameter(id: Int) = get(profile, id).single()
        return DolbyState(
            enabled = read(VALUES).single() == 1,
            profile = profile,
            headphone = parameter(HEADPHONE) == 1,
            speaker = parameter(SPEAKER) == 1,
            leveler = parameter(LEVELER) == 1,
            intelligentEq = parameter(IEQ),
            dialogue = if (parameter(DIALOGUE) == 1) parameter(AMOUNT) else 0,
            bass = parameter(BASS) == 1,
            gains = get(profile, GAINS, frequencies.size),
        )
    }

    suspend fun enable(on: Boolean) {
        val value = if (on) 1 else 0
        write(0, 1, value)
        awaitUpdate { read(VALUES).single() == value }
    }

    suspend fun select(profile: Int) {
        require(profile in 0..3)
        write(PROFILE, 1, profile)
        awaitUpdate { read(VALUES + PROFILE).single() == profile }
    }

    suspend fun reset(profile: Int) {
        require(profile in 0..3)
        write(RESET, 1, profile)
        // The modified query takes just the profile ID in the first argument
        // byte (bits 16..23). DMS owns the defaults for each output device.
        awaitUpdate { read(VALUES + PROFILE_MODIFIED + (profile shl 16)).single() == 0 }
    }

    suspend fun setDialogue(profile: Int, amount: Int) {
        require(amount in 0..12)
        if (amount > 0) set(profile, AMOUNT, amount)
        set(profile, DIALOGUE, if (amount > 0) 1 else 0)
    }

    suspend fun set(profile: Int, id: Int, vararg values: Int) {
        require(profile in 0..3)
        require(values.size == if (id == GAINS) frequencies.size else 1)
        if (id == GAINS) require(values.all { it in MIN_GAIN..MAX_GAIN })
        write(SET_PARAMETER, values.size + 1, profile, id, *values)
        awaitUpdate { get(profile, id, values.size) == values.toList() }
    }

    // DMS queues changes. Reading immediately can still return the old profile.
    // Poll without sending the command a second time.
    private suspend inline fun awaitUpdate(applied: () -> Boolean) {
        repeat(10) {
            if (applied()) return
            delay(20)
        }
        check(applied()) { "Dolby service did not confirm the update" }
    }

    private fun get(profile: Int, id: Int, count: Int = 1) =
        read(SET_PARAMETER + VALUES + (id shl 16) + (profile shl 8), count)

    private fun read(key: Int, count: Int = 1): List<Int> {
        val buffer = ByteBuffer.allocate((count + 2) * Int.SIZE_BYTES).order(ByteOrder.nativeOrder())
        check(effect.getParameter(key, buffer.array()) >= count * Int.SIZE_BYTES)
        return List(count) { buffer.int }
    }

    private fun write(vararg words: Int) {
        check(effect.hasControl())
        val buffer = ByteBuffer.allocate(words.size * Int.SIZE_BYTES).order(ByteOrder.nativeOrder())
        buffer.asIntBuffer().put(words)
        check(effect.setParameter(VALUES, buffer.array()) == AudioEffect.SUCCESS)
    }

    companion object {
        private val DAP = UUID.fromString("9d4921da-8225-4f29-aefa-39537a04bcaa")
        private const val VALUES = 5
        private const val PROFILE = 0x0a000000
        private const val PROFILE_MODIFIED = 0x0b000000
        private const val RESET = 0x0c000000
        private const val SET_PARAMETER = 0x01000000

        const val HEADPHONE = 101
        const val SPEAKER = 102
        const val LEVELER = 103
        const val IEQ = 104
        private const val DIALOGUE = 105
        private const val AMOUNT = 108
        const val GAINS = 110
        const val BASS = 111

        // Graphic EQ gains are Q4 fixed-point dB (16 units = 1 dB), clamped to ±36 dB by DMS.
        const val GAIN_UNITS_PER_DB = 16
        const val MIN_GAIN = -576
        const val MAX_GAIN = 576

        // Lenovo's 20 graphic EQ bands, in the order stored in dax-default.xml.
        val frequencies = listOf(
            47, 141, 234, 328, 469, 656, 844, 1031, 1313, 1688,
            2250, 3000, 3750, 4688, 5813, 7125, 9000, 11250, 13875, 19688,
        )
    }
}
