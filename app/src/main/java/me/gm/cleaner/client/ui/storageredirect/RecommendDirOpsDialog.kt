package me.gm.cleaner.client.ui.storageredirect

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.os.bundleOf
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.gm.cleaner.R
import me.gm.cleaner.client.FileMigration
import me.gm.cleaner.client.ui.storageredirect.ExitMode.Companion.SAVE_AND_REMOUNT_AND_EXIT
import me.gm.cleaner.util.getSerializableCompat

class RecommendDirOpsDialog : AppCompatDialogFragment() {
    private val parentFragment: StorageRedirectFragment
            by lazy { requireParentFragment() as StorageRedirectFragment }
    private var selection: DirectorySelection? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        selection?.let { outState.putBooleanArray(KEY_SELECTED, it.checked.copyOf()) }
    }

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
        val choices = DirectorySelection(dirOps, moveItems, savedInstanceState?.getBooleanArray(KEY_SELECTED))
        selection = choices

        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.storage_redirect_dir_operation_recommendation)
            .setMultiChoiceItems(entries, choices.checked) { dialog, which, isChecked ->
                choices.checked[which] = isChecked
                (dialog as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).isEnabled =
                    choices.checked.any { it }
            }
            .setPositiveButton(R.string.editor_save_run) { _, _ ->
                choices.submit(run = true)?.let {
                    parentFragment.save(SAVE_AND_REMOUNT_AND_EXIT, it)
                }
            }
            .setNegativeButton(R.string.editor_save_only) { _, _ ->
                choices.submit(run = false)?.let {
                    parentFragment.save(SAVE_AND_REMOUNT_AND_EXIT, it)
                }
            }
            .setNeutralButton(R.string.editor_back, null)
            .create().apply {
                setOnShowListener {
                    getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = choices.checked.any { it }
                }
            }
    }

    companion object {
        private const val KEY_ENTRIES: String = "me.gm.cleaner.key.entries"
        private const val KEY_MOVE_ITEMS: String = "me.gm.cleaner.key.moveItems"
        private const val KEY_SELECTED: String = "me.gm.cleaner.key.selectedDirOps"

        fun newInstance(
            entries: ArrayList<Pair<String, String>>,
            moveItems: BooleanArray
        ): RecommendDirOpsDialog = RecommendDirOpsDialog().apply {
            arguments = bundleOf(
                KEY_ENTRIES to entries,
                KEY_MOVE_ITEMS to moveItems
            )
        }
    }
}

/** 只接受本次对话中用户勾选的项，旧版本参数里的推荐默认值不能作为同意。 */
internal class DirectorySelection(
    private val paths: List<Pair<String, String>>,
    private val moves: BooleanArray,
    restored: BooleanArray? = null,
) {
    val checked = restored?.takeIf { it.size == paths.size }?.copyOf() ?: BooleanArray(paths.size)
    private var submitted = false

    fun submit(run: Boolean): List<FileMigration.Entry>? {
        if (submitted || (run && checked.none { it })) return null
        submitted = true
        if (!run) return emptyList()
        return paths.mapIndexedNotNull { index, (from, to) ->
            if (checked[index]) FileMigration.Entry(from, to, copy = !moves[index]) else null
        }
    }
}
