package me.gm.cleaner.client.ui

import android.app.Dialog
import android.content.SharedPreferences
import android.os.Bundle
import android.widget.RadioGroup
import android.widget.Toast
import android.view.View
import com.google.android.material.radiobutton.MaterialRadioButton
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import me.gm.cleaner.R
import me.gm.cleaner.client.BehaviorSettings
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.core.config.ServicePreferences

private const val MODE_TAG = "external-recording-mode"
private const val APPS_TAG = "external-recording-apps"
private val choices = linkedMapOf(
    "balanced" to R.string.external_recording_balanced,
    "custom" to R.string.external_recording_custom,
    "full" to R.string.external_recording_full,
)

internal fun MoreOptionsFragment.bindExternalRecording(notify: Preference.OnPreferenceChangeListener) {
    val key = getString(R.string.record_external_app_specific_storage_key)
    val toggle = findPreference<SwitchPreferenceCompat>(key) ?: return
    val mode = requireNotNull(findPreference<Preference>("external_recording_mode"))
    val apps = requireNotNull(findPreference<Preference>("external_recording_apps"))
    fun ready(): Boolean {
        if (BehaviorSettings.ready.value) return true
        BehaviorSettings.retryLoad()
        Toast.makeText(requireContext(), R.string.behavior_not_ready, Toast.LENGTH_LONG).show()
        return false
    }
    fun choose(enable: Boolean) {
        ExternalRecordingDialog().apply {
            arguments = bundleOf("enable" to enable)
        }.show(childFragmentManager, MODE_TAG)
    }
    toggle.setOnPreferenceChangeListener { preference, value ->
        when {
            value != true -> notify.onPreferenceChange(preference, value)
            !ready() -> false
            BehaviorSettings.state.value.externalRecordingMode != null -> notify.onPreferenceChange(preference, value)
            else -> { choose(enable = true); false }
        }
    }
    mode.setOnPreferenceClickListener { if (ready()) choose(enable = false); true }
    apps.setOnPreferenceClickListener { if (ready()) chooseExternalApps(enable = false); true }
    var prompted = false
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val prefs = ServicePreferences.preferences
            // 首次启用在模式写入成功后异步提交，页面重建后也以已保存的开关为准。
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { source, changed ->
                if (changed == key) toggle.isChecked = source.getBoolean(key, false)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            try {
                toggle.isChecked = prefs.getBoolean(key, false)
                combine(BehaviorSettings.ready, BehaviorSettings.state) { loaded, config ->
                    config.takeIf { loaded }
                }.collect { config ->
                    if (config == null) {
                        mode.setSummary(R.string.behavior_not_ready)
                        return@collect
                    }
                    val selected = config.externalRecordingMode ?: if (toggle.isChecked) "full" else "balanced"
                    mode.setSummary(choices.getValue(selected))
                    apps.isVisible = selected == "custom"
                    val names = config.externalRecordingPackages
                    val excluded = names.count { it in config.recordingExcludedPackages }
                    apps.summary = getString(R.string.external_recording_count, names.size - excluded, excluded)
                    if (!prompted && config.externalRecordingMode == null && ServicePreferences.recordExternalAppSpecificStorage) {
                        prompted = true
                        if (!childFragmentManager.isStateSaved && childFragmentManager.findFragmentByTag(MODE_TAG) == null &&
                            childFragmentManager.findFragmentByTag(APPS_TAG) == null) choose(enable = false)
                    }
                }
            } finally {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
    }
}

class ExternalRecordingDialog : AppCompatDialogFragment() {
    private var selected = 0

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selected", selected)
        super.onSaveInstanceState(outState)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val enable = requireArguments().getBoolean("enable")
        val previous = BehaviorSettings.state.value.externalRecordingMode
        val modes = choices.keys.toList()
        selected = savedInstanceState?.getInt("selected")
            ?: modes.indexOf(previous ?: if (enable) "balanced" else "full")
        // 部分 ROM 的单选列表固定为一行，使用可换行的按钮保留性能和范围说明。
        val builder = MaterialAlertDialogBuilder(requireContext())
        val group = RadioGroup(builder.context).apply {
            val inset = (resources.displayMetrics.density * 20).toInt()
            setPaddingRelative(inset, inset / 2, inset, 0)
            choices.values.forEachIndexed { index, label ->
                addView(MaterialRadioButton(context).apply {
                    id = View.generateViewId()
                    setText(label)
                    setPaddingRelative(inset / 2, inset / 2, 0, inset / 2)
                    isChecked = selected == index
                })
            }
        }
        val dialog = builder
            .setTitle(if (!enable && previous == null) R.string.external_recording_upgrade else R.string.external_recording_mode)
            .setView(android.widget.ScrollView(builder.context).apply { addView(group) })
            .setPositiveButton(if (modes[selected] == "custom") R.string.external_recording_apps else R.string.save) { _, _ ->
                if (!BehaviorSettings.ready.value) {
                    Toast.makeText(requireContext(), R.string.behavior_not_ready, Toast.LENGTH_LONG).show()
                } else if (modes[selected] == "custom") {
                    (requireParentFragment() as MoreOptionsFragment).chooseExternalApps(enable)
                } else {
                    BehaviorSettings.saveExternalRecording(modes[selected], packages = null, enable = enable)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        group.setOnCheckedChangeListener { _, id ->
            val index = group.indexOfChild(group.findViewById<View>(id))
            if (index !in modes.indices) return@setOnCheckedChangeListener
            selected = index
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                ?.setText(if (modes[index] == "custom") R.string.external_recording_apps else R.string.save)
        }
        return dialog
    }
}

private fun MoreOptionsFragment.chooseExternalApps(enable: Boolean) {
    val before = BehaviorSettings.state.value.externalRecordingPackages
    AppPickerDialog().apply {
        arguments = bundleOf("title" to R.string.external_recording_apps,
            "summary" to R.string.external_recording_picker, "positive" to R.string.save)
        setAllAppsSupplier {
            runCatching {
                CleanerClient.service?.getInstalledPackages(0)?.takeIf { it.isComplete }
                    ?.list?.distinctBy { it.packageName }
            }.getOrNull()
        }
        setSelection(before)
        addOnPositiveButtonClickListener { checked ->
            BehaviorSettings.saveExternalRecording("custom", checked.mapTo(mutableSetOf()) { it.packageName }, enable)
        }
    }.show(childFragmentManager, APPS_TAG)
}
