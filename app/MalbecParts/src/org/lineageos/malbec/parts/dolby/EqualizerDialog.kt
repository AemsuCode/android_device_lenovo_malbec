/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.malbec.parts.dolby

import android.app.Dialog
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import java.util.Locale
import kotlin.math.roundToInt
import org.lineageos.malbec.parts.R

class EqualizerDialog : DialogFragment() {
    private lateinit var gains: IntArray

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val profile = requireArguments().getInt("profile")
        gains = requireNotNull((savedInstanceState ?: requireArguments()).getIntArray("gains")).copyOf()
        val bands = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPaddingRelative(padding, padding / 2, padding, 0)
        }
        val labels = ArrayList<TextView>(DolbyEffect.frequencies.size)
        val sliders = DolbyEffect.frequencies.mapIndexed { i, hz ->
            val label = TextView(context).apply {
                text = formatBandGain(hz, gains[i])
            }
            labels.add(label)
            bands.addView(label)
            val frequency = getString(R.string.dolby_frequency, hz)
            SeekBar(context).apply {
                id = View.generateViewId()
                label.labelFor = id
                min = MIN_STEP
                max = MAX_STEP
                contentDescription = frequency
                // Set initial position before attaching the listener so gains outside ±12 dB
                // or off the 0.5 dB step grid are preserved unless the user adjusts this band.
                progress = (gains[i] / STEP_Q4.toFloat()).roundToInt().coerceIn(MIN_STEP, MAX_STEP)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        gains[i] = value * STEP_Q4
                        label.text = formatBandGain(hz, gains[i])
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) {}
                    override fun onStopTrackingTouch(bar: SeekBar) {}
                })
                bands.addView(
                    this,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (48 * resources.displayMetrics.density).toInt(),
                    ),
                )
            }
        }
        return AlertDialog.Builder(context)
            .setTitle(R.string.dolby_eq)
            .setView(ScrollView(context).apply { addView(bands) })
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.dolby_eq_flat, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                parentFragmentManager.setFragmentResult("eq", Bundle().apply {
                    putInt("profile", profile)
                    putIntArray("gains", gains)
                })
            }
            .create().apply {
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        gains.fill(0)
                        sliders.forEachIndexed { i, slider ->
                            slider.progress = 0
                            labels[i].text = formatBandGain(DolbyEffect.frequencies[i], 0)
                        }
                    }
                }
            }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putIntArray("gains", gains)
    }

    private fun formatBandGain(hz: Int, gainQ4: Int): String {
        val db = gainQ4 / DolbyEffect.GAIN_UNITS_PER_DB.toDouble()
        val formatted = if (gainQ4 == 0) {
            String.format(Locale.getDefault(), "%.1f", 0.0)
        } else {
            String.format(Locale.getDefault(), "%+.1f", db)
        }
        return getString(R.string.dolby_band_gain, hz, formatted)
    }

    companion object {
        // Expose -12.0..+12.0 dB in 0.5 dB steps (8 Q4 units per step).
        private const val STEP_Q4 = DolbyEffect.GAIN_UNITS_PER_DB / 2
        private const val MIN_STEP = -24
        private const val MAX_STEP = 24

        internal fun create(state: DolbyState) = EqualizerDialog().apply {
            arguments = Bundle().apply {
                putInt("profile", state.profile)
                putIntArray("gains", state.gains.toIntArray())
            }
        }
    }
}
