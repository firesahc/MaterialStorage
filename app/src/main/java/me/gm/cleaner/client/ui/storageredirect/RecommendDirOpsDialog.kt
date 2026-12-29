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
        val args = requireArguments()
        val legacy = !args.containsKey(KEY_MOVES)
        val key = if (legacy) KEY_ENTRIES else KEY_MOVES
        val dirOps = if (args.containsKey(key)) {
            args.getSerializableCompat<ArrayList<Pair<String, String>>>(key)
        } else null
        // 旧版将操作类型与路径分开存储。遇到复制或损坏的类型列表时只能返回重新确认。
        if (dirOps.isNullOrEmpty() ||
            (legacy && !canRestoreMoves(dirOps.size, args.getBooleanArray(KEY_MOVE_ITEMS)))
        ) {
            return MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.storage_redirect_dir_operation_recommendation)
                .setNeutralButton(R.string.editor_back, null)
                .create()
        }
        val entries = dirOps
            .map { (from, to) -> getString(R.string.storage_redirect_move_dir, from, to) }
            .toTypedArray()
        val choices = DirectorySelection(dirOps, savedInstanceState?.getBooleanArray(KEY_SELECTED))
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
        private const val KEY_MOVES: String = "me.gm.cleaner.key.moves"
        private const val KEY_ENTRIES: String = "me.gm.cleaner.key.entries"
        private const val KEY_MOVE_ITEMS: String = "me.gm.cleaner.key.moveItems"
        private const val KEY_SELECTED: String = "me.gm.cleaner.key.selectedDirOps"

        fun newInstance(moves: List<MountWizard.DirOp>): RecommendDirOpsDialog =
            RecommendDirOpsDialog().apply {
                arguments = bundleOf(KEY_MOVES to moves.mapTo(ArrayList()) { it.from to it.to })
            }
    }
}

internal fun canRestoreMoves(size: Int, legacy: BooleanArray?): Boolean =
    legacy != null && legacy.size == size && legacy.all { it }

/** 只接受本次对话中用户勾选的项，旧版本参数里的推荐默认值不能作为同意。 */
internal class DirectorySelection(
    private val paths: List<Pair<String, String>>,
    restored: BooleanArray? = null,
) {
    val checked = restored?.takeIf { it.size == paths.size }?.copyOf() ?: BooleanArray(paths.size)
    private var submitted = false

    fun submit(run: Boolean): List<FileMigration.Entry>? {
        if (submitted || (run && checked.none { it })) return null
        submitted = true
        if (!run) return emptyList()
        return paths.mapIndexedNotNull { index, (from, to) ->
            if (checked[index]) FileMigration.Entry(from, to) else null
        }
    }
}
