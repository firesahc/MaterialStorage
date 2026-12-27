package me.gm.cleaner.client.ui

import android.app.Dialog
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import me.gm.cleaner.R
import me.gm.cleaner.client.BehaviorSettings
import me.gm.cleaner.client.BehaviorSettings.Kind
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.databinding.StopRecordingDialogBinding

class BehaviorMigrationDialog : AppCompatDialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.behavior_migration_title)
            .setMessage(R.string.behavior_migration_message)
            .setPositiveButton(R.string.behavior_manage) { _, _ ->
                BehaviorSettings.acknowledgeMigration()
                BehaviorListsDialog().show(parentFragmentManager, null)
            }
            .setNegativeButton(android.R.string.ok) { _, _ -> BehaviorSettings.acknowledgeMigration() }
            .create()
}

private val Kind.title: Int
    get() = when (this) {
        Kind.HIDDEN -> R.string.behavior_hidden_apps
        Kind.RECORDING -> R.string.behavior_recording_apps
        Kind.PROMPT -> R.string.behavior_prompt_apps
    }

class BehaviorListsDialog : AppCompatDialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val kinds = Kind.values()
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.behavior_manage)
            .setItems(kinds.map { getString(it.title) }.toTypedArray()) { _, index ->
                showBehaviorPicker(kinds[index])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
    }
}

internal fun Fragment.showBehaviorPicker(kind: Kind) {
    if (!BehaviorSettings.ready.value) {
        BehaviorSettings.retryLoad()
        Toast.makeText(requireContext(), R.string.behavior_not_ready, Toast.LENGTH_LONG).show()
        return
    }
    val config = BehaviorSettings.state.value
    val before = when (kind) {
        Kind.HIDDEN -> config.hiddenRecordPackages
        Kind.RECORDING -> config.recordingExcludedPackages
        Kind.PROMPT -> config.suppressedPromptPackages
    }
    val detail = when (kind) {
        Kind.HIDDEN -> R.string.behavior_hidden_summary
        Kind.RECORDING -> R.string.behavior_recording_summary
        Kind.PROMPT -> R.string.behavior_prompt_summary
    }
    AppPickerDialog().apply {
        arguments = bundleOf("title" to kind.title, "summary" to detail)
        setAllAppsSupplier {
            CleanerClient.getInstalledPackagesOrNull(0).orEmpty().distinctBy { it.packageName }
        }
        setSelection(before)
        addOnPositiveButtonClickListener { apps ->
            BehaviorSettings.update(kind, before, apps.mapTo(mutableSetOf()) { it.packageName })
        }
    }.show(parentFragmentManager, null)
}

class StopRecordingDialog : AppCompatDialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val name = requireNotNull(requireArguments().getString("packageName"))
        val binding = StopRecordingDialogBinding.inflate(layoutInflater)
        val owner = requireParentFragment()
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.menu_stop_recording)
            .setMessage(getString(R.string.confirm_stop_recording, name))
            .setView(binding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.menu_stop_recording) { _, _ ->
                if (!BehaviorSettings.ready.value) {
                    Toast.makeText(requireContext(), R.string.behavior_not_ready, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val hide = binding.hideHistory.isChecked
                BehaviorSettings.stopRecording(name, hide) { newlyHidden ->
                    val view = owner.view ?: return@stopRecording
                    val saved = BehaviorSettings.state.value
                    Snackbar.make(view, R.string.behavior_recording_saved, Snackbar.LENGTH_LONG).apply {
                        if (newlyHidden) {
                            setAction(R.string.undo_hide_only) { BehaviorSettings.undoHide(name, saved) }
                        }
                    }.show()
                }
            }
            .create()
    }
}
