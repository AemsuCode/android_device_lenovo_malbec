/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.malbec.parts.dolby

import android.app.Dialog
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.lineageos.malbec.parts.R

class DolbyActivity : CollapsingToolbarBaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(com.android.settingslib.collapsingtoolbar.R.id.content_frame, DolbyFragment())
                .commit()
        }
    }
}

internal data class DolbyUiState(
    val state: DolbyState? = null,
    val loading: Boolean = true,
)

class DolbyViewModel : ViewModel() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutex = Mutex()
    private var pending = 0

    private val _uiState = MutableStateFlow(DolbyUiState())
    internal val uiState: StateFlow<DolbyUiState> = _uiState
    internal val errors = Channel<Unit>(Channel.BUFFERED)

    // Never persist a second copy in SharedPreferences. Serialize every DMS
    // transaction across configuration changes and re-read the whole profile
    // after each change, including failures and endpoint-specific defaults.
    internal fun refresh() = submit(null)

    internal fun mutate(change: suspend DolbyEffect.() -> Unit) = submit(change)

    private fun submit(change: (suspend DolbyEffect.() -> Unit)?) {
        pending++
        _uiState.value = _uiState.value.copy(loading = true)
        scope.launch {
            var failed = false
            val state = try {
                mutex.withLock {
                    withContext(Dispatchers.IO) {
                        try {
                            DolbyEffect().use { effect ->
                                if (change != null) {
                                    try {
                                        effect.change()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: RuntimeException) {
                                        Log.w(TAG, "Dolby setting rejected", e)
                                        failed = true
                                    }
                                }
                                effect.state()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: RuntimeException) {
                            Log.w(TAG, "Cannot read Dolby settings", e)
                            null
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                pending--
            }
            _uiState.value = DolbyUiState(state = state, loading = pending > 0)
            if (failed) errors.trySend(Unit)
        }
    }

    override fun onCleared() {
        scope.cancel()
        errors.close()
    }

    companion object {
        private const val TAG = "MalbecDolby"
    }
}

class ResetProfileDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val profile = args.getInt("profile")
        val name = requireNotNull(args.getString("name"))
        return AlertDialog.Builder(requireContext())
            .setTitle(R.string.dolby_reset)
            .setMessage(getString(R.string.dolby_reset_confirm, name))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.dolby_reset) { _, _ ->
                parentFragmentManager.setFragmentResult("reset", Bundle().apply {
                    putInt("profile", profile)
                })
            }
            .create()
    }

    companion object {
        internal fun create(profile: Int, name: CharSequence) = ResetProfileDialog().apply {
            arguments = Bundle().apply {
                putInt("profile", profile)
                putString("name", name.toString())
            }
        }
    }
}

class DolbyFragment : SettingsBasePreferenceFragment() {
    private lateinit var viewModel: DolbyViewModel
    private lateinit var master: SwitchPreferenceCompat
    private lateinit var profiles: ListPreference
    private lateinit var options: PreferenceCategory
    private lateinit var intelligentEq: ListPreference
    private lateinit var graphicEq: Preference
    private lateinit var headphone: SwitchPreferenceCompat
    private lateinit var speaker: SwitchPreferenceCompat
    private lateinit var bass: SwitchPreferenceCompat
    private lateinit var leveler: SwitchPreferenceCompat
    private lateinit var dialogue: SeekBarPreference
    private lateinit var retry: Preference
    private var current: DolbyState? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        viewModel = ViewModelProvider(this)[DolbyViewModel::class.java]
        val context = preferenceManager.context
        preferenceScreen = preferenceManager.createPreferenceScreen(context)

        fun <T : Preference> T.add(
            key: String,
            title: Int = 0,
            group: PreferenceGroup = options,
        ): T {
            this.key = key
            if (title != 0) setTitle(title)
            isPersistent = false
            group.addPreference(this)
            return this
        }

        fun ListPreference.choices(array: Int) {
            entries = resources.getTextArray(array)
            entryValues = Array(entries.size) { it.toString() }
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
        }

        fun toggle(key: String, title: Int, id: Int) =
            SwitchPreferenceCompat(context).add(key, title).apply {
                onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, value ->
                    val profile = current?.profile ?: return@OnPreferenceChangeListener false
                    viewModel.mutate { set(profile, id, if (value == true) 1 else 0) }
                    false
                }
            }

        retry = Preference(context).add("dolby_retry", R.string.dolby_error, preferenceScreen)
        retry.isVisible = false
        retry.setOnPreferenceClickListener { viewModel.refresh(); true }
        master = SwitchPreferenceCompat(context).add("dolby_on", R.string.dolby_enable, preferenceScreen)
        master.setOnPreferenceChangeListener { _, value ->
            viewModel.mutate { enable(value == true) }
            false
        }
        profiles = ListPreference(context).add("dolby_profile", R.string.dolby_profile, preferenceScreen)
        profiles.choices(R.array.dolby_profiles)
        profiles.setOnPreferenceChangeListener { _, value ->
            viewModel.mutate { select(value.toString().toInt()) }
            false
        }
        options = PreferenceCategory(context).add("dolby_options", group = preferenceScreen)
        options.isVisible = false
        intelligentEq = ListPreference(context).add("dolby_ieq", R.string.dolby_ieq)
        intelligentEq.choices(R.array.dolby_ieq_presets)
        intelligentEq.setOnPreferenceChangeListener { _, value ->
            val profile = current?.profile ?: return@setOnPreferenceChangeListener false
            viewModel.mutate { set(profile, DolbyEffect.IEQ, value.toString().toInt()) }
            false
        }
        graphicEq = Preference(context).add("dolby_geq", R.string.dolby_eq)
        graphicEq.setOnPreferenceClickListener {
            val state = current ?: return@setOnPreferenceClickListener false
            if (childFragmentManager.findFragmentByTag(TAG_EQ) == null) {
                EqualizerDialog.create(state).show(childFragmentManager, TAG_EQ)
            }
            true
        }
        childFragmentManager.setFragmentResultListener("eq", this) { _, result ->
            val profile = result.getInt("profile")
            val gains = requireNotNull(result.getIntArray("gains"))
            viewModel.mutate { set(profile, DolbyEffect.GAINS, *gains) }
        }
        speaker = toggle("dolby_speaker", R.string.dolby_speaker, DolbyEffect.SPEAKER)
        headphone = toggle("dolby_headphone", R.string.dolby_headphone, DolbyEffect.HEADPHONE)
        dialogue = SeekBarPreference(context).add("dolby_dialogue", R.string.dolby_dialogue)
        dialogue.max = 12
        dialogue.showSeekBarValue = true
        dialogue.setOnPreferenceChangeListener { _, value ->
            val profile = current?.profile ?: return@setOnPreferenceChangeListener false
            viewModel.mutate { setDialogue(profile, value as Int) }
            true
        }
        bass = toggle("dolby_bass", R.string.dolby_bass, DolbyEffect.BASS)
        leveler = toggle("dolby_leveler", R.string.dolby_leveler, DolbyEffect.LEVELER)
        leveler.setSummary(R.string.dolby_leveler_summary)
        Preference(context).add("dolby_reset", R.string.dolby_reset).setOnPreferenceClickListener {
            val profile = current?.profile ?: return@setOnPreferenceClickListener false
            if (profile !in profiles.entries.indices) return@setOnPreferenceClickListener false
            if (childFragmentManager.findFragmentByTag(TAG_RESET) == null) {
                ResetProfileDialog.create(profile, profiles.entries[profile])
                    .show(childFragmentManager, TAG_RESET)
            }
            true
        }
        childFragmentManager.setFragmentResultListener("reset", this) { _, result ->
            val profile = result.getInt("profile")
            viewModel.mutate { reset(profile) }
        }
        preferenceScreen.isEnabled = false
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.uiState.collect(::render)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            for (ignored in viewModel.errors) {
                Toast.makeText(requireContext(), R.string.dolby_write_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
    }

    private fun render(ui: DolbyUiState) {
        val state = ui.state
        current = state
        preferenceScreen.isEnabled = !ui.loading
        retry.isVisible = !ui.loading && state == null
        master.isVisible = state != null
        profiles.isVisible = state != null
        if (state == null) {
            options.isVisible = false
            return
        }
        val knownProfile = state.profile in profiles.entries.indices
        master.isChecked = state.enabled
        profiles.isEnabled = state.enabled
        profiles.value = if (knownProfile) state.profile.toString() else null
        options.isVisible = state.enabled && knownProfile
        if (!knownProfile) return
        options.title = getString(R.string.dolby_customise, profiles.entry)
        intelligentEq.value = state.intelligentEq.toString()
        graphicEq.setSummary(
            if (state.gains.all { it == 0 }) R.string.dolby_eq_flat else R.string.dolby_eq_custom
        )
        speaker.isChecked = state.speaker
        headphone.isChecked = state.headphone
        dialogue.value = state.dialogue
        bass.isChecked = state.bass
        leveler.isChecked = state.leveler
    }

    companion object {
        private const val TAG_EQ = "eq"
        private const val TAG_RESET = "reset"
    }
}
