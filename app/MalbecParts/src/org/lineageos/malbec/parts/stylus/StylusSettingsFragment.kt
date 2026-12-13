/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.malbec.parts.stylus

import android.content.Intent
import android.os.Bundle
import android.os.SystemProperties
import android.provider.Settings
import android.text.format.DateUtils
import android.util.Log
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import org.lineageos.malbec.parts.Constants
import org.lineageos.malbec.parts.MalbecPartsService
import org.lineageos.malbec.parts.R
import org.lineageos.malbec.parts.display.PenModeController
import org.lineageos.malbec.parts.gesture.ActionPickerActivity
import org.lineageos.malbec.parts.gesture.GestureBinder

class StylusSettingsFragment : SettingsBasePreferenceFragment() {

    companion object {
        /**
         * `FooterPreference.ORDER_FOOTER`, which is package-private. Restated
         * rather than reached for, because the only thing that matters here is
         * that two footers in one group tie — the absolute value is not read
         * anywhere else.
         */
        private const val ORDER_FOOTER = Int.MAX_VALUE - 1

        private const val FOOTER_TOUCH_MODE = "touch_mode_footer"
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.stylus_settings, rootKey)

        // ⚠️ "Screen and touch" is the one category with TWO footers, and XML
        // declaration order does not decide which comes first.
        // FooterPreference's constructor calls init() -> setOrder(ORDER_FOOTER)
        // after super() has already parsed android:order (FooterPreference.java
        // :217-228), so every footer ties at Integer.MAX_VALUE - 1 and
        // Preference.compareTo falls through to comparing the two TITLES
        // case-insensitively. Pin the device-mode note above the refresh-rate
        // note here, so that editing the first word of either string cannot
        // silently reorder the page.
        findPreference<Preference>(FOOTER_TOUCH_MODE)?.order = ORDER_FOOTER - 1

        for ((prefKey, _) in Constants.ALL_TRIGGERS) {
            findPreference<Preference>(prefKey)?.setOnPreferenceClickListener { pref ->
                openActionPicker(prefKey, pref.title?.toString())
                true
            }
        }

        // Pen Pro 2 double-tap shares 0x0c0601 / F14 (PREF_PEN_TWO_CLICK) with Pen Plus.
        findPreference<Preference>(Constants.PREF_PEN_PRO2_DOUBLE_TAP)?.setOnPreferenceClickListener { pref ->
            openActionPicker(Constants.PREF_PEN_TWO_CLICK, pref.title?.toString())
            true
        }

        findPreference<ListPreference>(Constants.PREF_PEN_PRO2_SQUEEZE_FORCE)
            ?.setOnPreferenceChangeListener { _, newValue ->
                val force = (newValue as String).toIntOrNull()?.coerceIn(0, 5)
                    ?: return@setOnPreferenceChangeListener false
                runCatching {
                    Settings.Global.putInt(
                        requireContext().contentResolver,
                        Constants.SETTING_PEN_SQUEEZE_FORCE,
                        force,
                    )
                }.onFailure {
                    Log.e(Constants.TAG, "could not write ${Constants.SETTING_PEN_SQUEEZE_FORCE}", it)
                }.isSuccess
            }

        findPreference<SwitchPreferenceCompat>(Constants.PREF_PEN_PRO2_HAPTICS_ENABLE)
            ?.setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as Boolean
                val cr = requireContext().contentResolver
                val saved = runCatching {
                    Settings.Global.putInt(
                        cr,
                        Constants.SETTING_PEN_HAPTICS_ENABLE,
                        if (enabled) 1 else 0,
                    )
                }.onFailure {
                    Log.e(Constants.TAG, "could not write ${Constants.SETTING_PEN_HAPTICS_ENABLE}", it)
                }.isSuccess
                if (!saved) {
                    return@setOnPreferenceChangeListener false
                }
                GestureBinder.setPenHapticsProp(enabled)
                updateHapticChildrenEnabled(enabled, currentBaseHapticStyle(cr))
                true
            }

        findPreference<ListPreference>(Constants.PREF_PEN_PRO2_HAPTIC_STYLE)
            ?.setOnPreferenceChangeListener { _, newValue ->
                val style = (newValue as String).toIntOrNull()
                    ?: return@setOnPreferenceChangeListener false
                if (style !in Constants.PEN_HAPTIC_BASE_STYLES) {
                    return@setOnPreferenceChangeListener false
                }
                val cr = requireContext().contentResolver
                val soundChecked = findPreference<SwitchPreferenceCompat>(
                    Constants.PREF_PEN_PRO2_HAPTIC_SOUND
                )?.isChecked ?: true
                val saved = runCatching {
                    // Materialise migrated quiet state before writing the base style so
                    // StylusWakeService preserves Writing sound OFF on legacy 37..41 values.
                    if (Settings.Global.getInt(cr, Constants.SETTING_PEN_HAPTIC_SOUND, -1) < 0 &&
                        !soundChecked
                    ) {
                        Settings.Global.putInt(cr, Constants.SETTING_PEN_HAPTIC_SOUND, 0)
                    }
                    Settings.Global.putInt(cr, Constants.SETTING_PEN_HAPTIC_STYLE, style)
                }.onFailure {
                    Log.e(Constants.TAG, "could not write ${Constants.SETTING_PEN_HAPTIC_STYLE}", it)
                }.isSuccess
                if (saved) {
                    if (style != 0) {
                        GestureBinder.setPenHapticsProp(true)
                    }
                    val hapticsEnabled = findPreference<SwitchPreferenceCompat>(
                        Constants.PREF_PEN_PRO2_HAPTICS_ENABLE
                    )?.isChecked ?: true
                    updateHapticChildrenEnabled(hapticsEnabled, style)
                }
                saved
            }

        findPreference<SwitchPreferenceCompat>(Constants.PREF_PEN_PRO2_HAPTIC_SOUND)
            ?.setOnPreferenceChangeListener { _, newValue ->
                val soundOn = newValue as Boolean
                runCatching {
                    Settings.Global.putInt(
                        requireContext().contentResolver,
                        Constants.SETTING_PEN_HAPTIC_SOUND,
                        if (soundOn) 1 else 0,
                    )
                }.onFailure {
                    Log.e(Constants.TAG, "could not write ${Constants.SETTING_PEN_HAPTIC_SOUND}", it)
                }.isSuccess
            }

        findPreference<ListPreference>(Constants.PREF_PEN_PRO2_HAPTIC_LEVEL)
            ?.setOnPreferenceChangeListener { _, newValue ->
                val level = (newValue as String).toIntOrNull()?.coerceIn(1, 5)
                    ?: return@setOnPreferenceChangeListener false
                runCatching {
                    Settings.Global.putInt(
                        requireContext().contentResolver,
                        Constants.SETTING_PEN_HAPTIC_LEVEL,
                        level,
                    )
                }.onFailure {
                    Log.e(Constants.TAG, "could not write ${Constants.SETTING_PEN_HAPTIC_LEVEL}", it)
                }.isSuccess
            }

        findPreference<ListPreference>(Constants.PREF_TOUCH_MODE)?.apply {
            value = PenModeController.currentMode(requireContext())
            setOnPreferenceChangeListener { _, newValue ->
                PenModeController.setMode(requireContext(), newValue as String)
                // The summary is "%s", so let the framework redraw it after the
                // value lands.
                true
            }
        }

        // ★ The only row on this page whose value androidx persists for us; see
        // the comment in res/xml/stylus_settings.xml. Returning true is what
        // stores it, and setRefreshRate applies the ARGUMENT rather than
        // re-reading the preference, because onPreferenceChange runs before the
        // write lands.
        findPreference<ListPreference>(Constants.PREF_REFRESH_RATE)?.apply {
            value = PenModeController.currentRefreshRate(requireContext()).toString()
            setOnPreferenceChangeListener { _, newValue ->
                (newValue as String).toFloatOrNull()?.let {
                    PenModeController.setRefreshRate(requireContext(), it)
                }
                true
            }
        }

        // ★ Double-tap to wake. The property is the source of truth and init is
        // what acts on it (rootdir/etc/init.malbec.rc writes /proc/gesture_mode on
        // this property's triggers), so there is nothing to push to the driver from
        // here and no service to wake.
        //
        // ⚠️ Absent means ON — the default is the unconditional write in the rc
        // file, so `get(..., "1")` here has to agree with it. Anything other than
        // the literal "0" is on, which matches the rc file's `=0` override being
        // the only negative case.
        findPreference<SwitchPreferenceCompat>(Constants.PREF_GESTURE_WAKE)?.apply {
            isChecked = SystemProperties.get(Constants.PROP_GESTURE_WAKE, "1") != "0"
            setOnPreferenceChangeListener { _, newValue ->
                // ⚠️ SystemProperties.set THROWS rather than returning a failure
                // (android_os_SystemProperties.cpp:183-198). This was the one
                // bare call site of the three; PenModeController.publish and
                // PanelDirectionController.sync both wrap it, for the same
                // reason. Unwrapped, a property_service refusal takes Settings
                // down from inside a preference listener.
                //
                // Returning the result rather than a bare `true` matters as well:
                // false leaves the switch where it was, so the control cannot
                // show "on" for a write that did not happen.
                runCatching {
                    SystemProperties.set(
                        Constants.PROP_GESTURE_WAKE, if (newValue as Boolean) "1" else "0"
                    )
                }.onFailure {
                    Log.e(Constants.TAG, "could not publish ${Constants.PROP_GESTURE_WAKE}", it)
                }.isSuccess
            }
        }

        findPreference<SwitchPreferenceCompat>(Constants.PREF_PEN_LOST_ALERT)
            ?.setOnPreferenceChangeListener { _, _ ->
                // The watcher reads the preference on each event, so nothing has
                // to be pushed. Just make sure the service is up.
                MalbecPartsService.sync(requireContext())
                true
            }
    }

    override fun onResume() {
        super.onResume()
        refreshSummaries()
    }

    private fun openActionPicker(prefKey: String, title: String?) {
        startActivity(
            Intent(requireContext(), ActionPickerActivity::class.java)
                .putExtra(ActionPickerActivity.EXTRA_PREF_KEY, prefKey)
                .putExtra(ActionPickerActivity.EXTRA_TITLE, title)
        )
    }

    /** VID/PID of the folio, matched the same way the pen is. */
    private fun isFolioAttached(): Boolean {
        val im = requireContext().getSystemService(android.hardware.input.InputManager::class.java)
            ?: return false
        return im.inputDeviceIds.any { id ->
            val d = im.getInputDevice(id) ?: return@any false
            d.vendorId == Constants.PEN_VENDOR_ID && d.productId == Constants.KEYBOARD_PRODUCT_ID
        }
    }

    private fun refreshSummaries() {
        val context = requireContext()

        for ((prefKey, _) in Constants.ALL_TRIGGERS) {
            val action = GestureBinder.actionFor(context, prefKey)
            findPreference<Preference>(prefKey)?.summary = getString(action.labelRes)
        }
        val doubleTapAction = GestureBinder.actionFor(context, Constants.PREF_PEN_TWO_CLICK)
        findPreference<Preference>(Constants.PREF_PEN_PRO2_DOUBLE_TAP)?.summary =
            getString(doubleTapAction.labelRes)

        // Same rule as the pen category above, for the same reason: "does this
        // tablet have a folio" rather than "is it docked right now". Undocking
        // the keyboard must not make the owner's key assignments disappear from
        // Settings while the bindings themselves stay alive in the framework's
        // input_gestures.xml. InputDevice answers the first question only while
        // docked, so the answer is remembered the first time.
        val prefs = GestureBinder.prefs(context)
        if (isFolioAttached() && !prefs.getBoolean(Constants.PREF_FOLIO_EVER_SEEN, false)) {
            prefs.edit().putBoolean(Constants.PREF_FOLIO_EVER_SEEN, true).apply()
        }
        findPreference<PreferenceCategory>(Constants.PREF_CAT_KEYBOARD_KEYS)?.isVisible =
            isFolioAttached() || prefs.getBoolean(Constants.PREF_FOLIO_EVER_SEEN, false)

        findPreference<ListPreference>(Constants.PREF_TOUCH_MODE)?.let {
            it.value = PenModeController.currentMode(context)
        }

        // Re-read rather than trust the stored value: the QS tile and the widget
        // cannot change this one, but enforceCeiling() can have snapped an
        // out-of-range leftover, and the row has to agree with the hardware.
        findPreference<ListPreference>(Constants.PREF_REFRESH_RATE)?.let {
            it.value = PenModeController.currentRefreshRate(context).toString()
        }

        // "Last seen" under the alert switch, the way stock's PrefLostAlert does
        // it. Absent rather than "never" when there is nothing to say.
        val lastSeen = GestureBinder.prefs(context).getLong(Constants.PREF_PEN_LAST_SEEN, 0L)
        findPreference<SwitchPreferenceCompat>(Constants.PREF_PEN_LOST_ALERT)?.summary =
            if (lastSeen > 0L) {
                getString(
                    R.string.pen_lost_alert_summary_last_seen,
                    DateUtils.getRelativeTimeSpanString(
                        lastSeen,
                        System.currentTimeMillis(),
                        DateUtils.MINUTE_IN_MILLIS,
                    ),
                )
            } else {
                getString(R.string.pen_lost_alert_summary)
            }

        // The button bindings only mean anything once a button-mapped pen exists.
        // Hiding the category rather than showing dead rows is the same thing
        // Settings does with its own stylus preferences, and keeps models
        // without BT side buttons (e.g. 17ef:622e Tab Pen Pro 2, which uses
        // the Pen gestures category below instead) from exposing non-functional
        // button rows.
        //
        // ⚠️ "Once a button-mapped pen exists", not "while Bluetooth is on".
        // StylusMetadataTagger.hasBondedButtonMappedPen returns false whenever the
        // adapter is off — it has to, because bondedDevices is unreadable then.
        // PREF_PEN_BUTTONS_EVER_SEEN remembers once a mapped pen connects so the
        // owner's button configuration stays visible across BT off/on toggles while
        // the bindings themselves live in per-user input_gestures.xml.
        updatePenCategoryVisibility(
            prefs,
            Constants.PREF_CAT_PEN_BUTTONS,
            Constants.PREF_PEN_BUTTONS_EVER_SEEN,
            StylusMetadataTagger.isButtonMappedPenConnected(context),
            StylusMetadataTagger.hasBondedButtonMappedPen(context),
        )
        val pro2Visible = updatePenCategoryVisibility(
            prefs,
            Constants.PREF_CAT_PEN_PRO2_GESTURES,
            Constants.PREF_PEN_PRO2_EVER_SEEN,
            StylusMetadataTagger.isPenPro2Connected(context),
            StylusMetadataTagger.hasBondedPenPro2(context),
        )

        val cr = context.contentResolver
        findPreference<ListPreference>(Constants.PREF_PEN_PRO2_SQUEEZE_FORCE)?.let {
            it.value = Settings.Global.getInt(cr, Constants.SETTING_PEN_SQUEEZE_FORCE, 0)
                .coerceIn(0, 5)
                .toString()
        }

        val hapticsEnabled = Settings.Global.getInt(cr, Constants.SETTING_PEN_HAPTICS_ENABLE, 1) != 0
        findPreference<SwitchPreferenceCompat>(Constants.PREF_PEN_PRO2_HAPTICS_ENABLE)?.isChecked =
            hapticsEnabled

        val rawStyle = Settings.Global.getInt(cr, Constants.SETTING_PEN_HAPTIC_STYLE, 0)
        val baseStyle = normalizeBaseHapticStyle(rawStyle)
        findPreference<ListPreference>(Constants.PREF_PEN_PRO2_HAPTIC_STYLE)?.let {
            it.value = baseStyle.toString()
        }

        val soundRaw = Settings.Global.getInt(cr, Constants.SETTING_PEN_HAPTIC_SOUND, -1)
        val soundOn = when {
            soundRaw >= 0 -> soundRaw != 0
            rawStyle in Constants.PEN_HAPTIC_QUIET_STYLES -> false
            else -> true
        }
        findPreference<SwitchPreferenceCompat>(Constants.PREF_PEN_PRO2_HAPTIC_SOUND)?.isChecked =
            soundOn

        findPreference<ListPreference>(Constants.PREF_PEN_PRO2_HAPTIC_LEVEL)?.let {
            it.value = Settings.Global.getInt(
                cr,
                Constants.SETTING_PEN_HAPTIC_LEVEL,
                Constants.DEFAULT_PEN_HAPTIC_LEVEL,
            ).coerceIn(1, Constants.DEFAULT_PEN_HAPTIC_LEVEL).toString()
        }

        updateHapticChildrenEnabled(hapticsEnabled, baseStyle)
        findPreference<PreferenceCategory>(Constants.PREF_CAT_PEN_PRO2_HAPTICS)?.isVisible =
            pro2Visible

        GestureBinder.publishPenPro2HapticsProp(context, pro2Visible)
    }

    private fun currentBaseHapticStyle(cr: android.content.ContentResolver): Int =
        normalizeBaseHapticStyle(Settings.Global.getInt(cr, Constants.SETTING_PEN_HAPTIC_STYLE, 0))

    private fun normalizeBaseHapticStyle(rawStyle: Int): Int = when (rawStyle) {
        in Constants.PEN_HAPTIC_BASE_STYLES -> rawStyle
        in Constants.PEN_HAPTIC_QUIET_STYLES -> rawStyle - Constants.PEN_HAPTIC_QUIET_OFFSET
        else -> 0
    }

    private fun updateHapticChildrenEnabled(hapticsEnabled: Boolean, baseStyle: Int) {
        findPreference<Preference>(Constants.PREF_PEN_PRO2_HAPTIC_STYLE)?.isEnabled = hapticsEnabled
        findPreference<Preference>(Constants.PREF_PEN_PRO2_HAPTIC_SOUND)?.isEnabled =
            hapticsEnabled && baseStyle != 0
        findPreference<Preference>(Constants.PREF_PEN_PRO2_HAPTIC_LEVEL)?.isEnabled = hapticsEnabled
    }

    private fun updatePenCategoryVisibility(
        prefs: android.content.SharedPreferences,
        categoryKey: String,
        everSeenKey: String,
        presentNow: Boolean,
        bondedNow: Boolean,
    ): Boolean {
        if ((presentNow || bondedNow) && !prefs.getBoolean(everSeenKey, false)) {
            prefs.edit().putBoolean(everSeenKey, true).apply()
            if (everSeenKey == Constants.PREF_PEN_PRO2_EVER_SEEN) {
                GestureBinder.publishPenPro2GestureMask(requireContext())
            }
        }
        val everSeen = prefs.getBoolean(everSeenKey, false)
        val visible = presentNow || bondedNow || everSeen
        findPreference<PreferenceCategory>(categoryKey)?.isVisible = visible
        return visible
    }
}
