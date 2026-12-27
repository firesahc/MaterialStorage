package me.gm.cleaner.client.ui.storageredirect

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.os.bundleOf
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.gm.cleaner.R
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.client.ui.storageredirect.ExitMode.Companion.SAVE_AND_REMOUNT_AND_EXIT
import me.gm.cleaner.util.getSerializableCompat

class RecommendDirOpsDialog : AppCompatDialogFragment() {
    private val parentFragment: StorageRedirectFragment
            by lazy { requireParentFragment() as StorageRedirectFragment }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dirOps = requireArguments().getSerializableCompat<ArrayList<Pair<String, String>>>(KEY_ENTRIES)
            ?: return MaterialAlertDialogBuilder(requireContext()).setCancelable(true).create().apply { dismiss() }
        val moveItems = requireArguments().getBooleanArray(KEY_MOVE_ITEMS)!!
        val entries = dirOps
            .mapIndexed { index, (from, to) ->
                if (moveItems[index]) {
                    getString(R.string.storage_redirect_move_dir, from, to)
                } else {
                    getString(R.string.storage_redirect_copy_dir, from, to)
                }
            }
            .toTypedArray()
        val checkedItems = requireArguments().getBooleanArray(KEY_CHECKED_ITEMS)!!

        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.storage_redirect_dir_operation_recommendation)
            .setMultiChoiceItems(entries, checkedItems) { dialog, which, isChecked ->
                checkedItems[which] = isChecked
                (dialog as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).isEnabled =
                    checkedItems.any { it }
            }
            .setPositiveButton(R.string.editor_save_run) { _, _ ->
                val chosen = dirOps.indices.filter { checkedItems[it] }
                parentFragment.save(SAVE_AND_REMOUNT_AND_EXIT) {
                    executeFileActions(chosen) { index ->
                        val (from, to) = dirOps[index]
                        if (moveItems[index]) CleanerClient.service?.move(from, to)
                        else CleanerClient.service?.copy(from, to)
                    }
                }
            }
            .setNegativeButton(R.string.editor_save_only) { _, _ ->
                parentFragment.onNavigateUp(SAVE_AND_REMOUNT_AND_EXIT)
            }
            .setNeutralButton(R.string.editor_back, null)
            .create().apply {
                setOnShowListener {
                    getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = checkedItems.any { it }
                }
            }
    }

    companion object {
        private const val KEY_ENTRIES: String = "me.gm.cleaner.key.entries"
        private const val KEY_MOVE_ITEMS: String = "me.gm.cleaner.key.moveItems"
        private const val KEY_CHECKED_ITEMS: String = "me.gm.cleaner.key.checkedItems"

        fun newInstance(
            entries: ArrayList<Pair<String, String>>,
            moveItems: BooleanArray,
            checkedItems: BooleanArray
        ): RecommendDirOpsDialog = RecommendDirOpsDialog().apply {
            arguments = bundleOf(
                KEY_ENTRIES to entries,
                KEY_MOVE_ITEMS to moveItems,
                KEY_CHECKED_ITEMS to checkedItems
            )
        }
    }
}
