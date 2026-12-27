package me.gm.cleaner.client.ui

import android.app.Dialog
import android.content.DialogInterface
import android.content.pm.PackageInfo
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.viewModels
import androidx.lifecycle.asLiveData
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.gm.cleaner.R
import me.gm.cleaner.databinding.AppPickerDialogBinding
import me.gm.cleaner.util.overScrollIfContentScrollsPersistent
import me.gm.cleaner.util.submitListKeepPosition
import java.util.function.Consumer
import java.util.function.Supplier

class AppPickerDialog : AppCompatDialogFragment() {
    private val viewModel: AppPickerViewModel by viewModels()
    private val pendingPreActions: MutableList<Runnable> = mutableListOf()
    private val pendingPostActions: MutableList<Runnable> = mutableListOf()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            viewModel.init(pendingPreActions, pendingPostActions)
        } else if (!viewModel.started && arguments?.containsKey("summary") == true) {
            // 进程被回收后，旧的选择基准和回调已丢失，不能拿空名单提交。
            Toast.makeText(requireContext(), R.string.batch_picker_expired, Toast.LENGTH_LONG).show()
            dismiss()
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val binding = AppPickerDialogBinding.inflate(layoutInflater)
        arguments?.getInt("summary")?.takeIf { it != 0 }?.let {
            binding.pickerSummary.setText(it)
            binding.pickerSummary.isVisible = true
        }
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(arguments?.getInt("title", R.string.menu_hide_pick_apps) ?: R.string.menu_hide_pick_apps)
            .setView(binding.root)
            .setPositiveButton(arguments?.getInt("positive", android.R.string.ok) ?: android.R.string.ok) { _, _ ->
                viewModel.onPreview?.invoke(this, viewModel.checkedApps)
                viewModel.onPositiveButtonClickListeners.forEach { listener ->
                    listener.accept(viewModel.checkedApps)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        if (arguments?.containsKey("summary") == true) {
            dialog.setOnShowListener {
                val confirm = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                confirm.isEnabled = false
                viewModel.initialized.asLiveData().observe(this) { ready ->
                    confirm.isEnabled = ready && !viewModel.loadFailed && (viewModel.onPreview != null ||
                            viewModel.onPositiveButtonClickListeners.isNotEmpty())
                    if (ready) {
                        binding.progress.hide()
                        if (viewModel.loadFailed || (viewModel.allApps.isEmpty() && viewModel.checkedApps.isEmpty())) {
                            binding.pickerSummary.append(
                                "\n" + getString(if (viewModel.loadFailed) R.string.batch_apps_unavailable else R.string.batch_empty)
                            )
                        }
                    }
                }
            }
        }
        val adapter = AppPickerAdapter(viewModel)
        val list = binding.listContainer.recyclerView
        list.adapter = adapter
        list.layoutManager = GridLayoutManager(requireContext(), 1)
        list.overScrollIfContentScrollsPersistent()

        binding.menuSelectAll.setOnClickListener {
            viewModel.checkedApps += viewModel.showingApps
                .map { it.packageInfo }
        }
        binding.menuInvertSelection.setOnClickListener {
            val partition = viewModel.showingApps.partition { it.isChecked }
            viewModel.checkedApps = viewModel.checkedApps -
                    partition.first.map { it.packageInfo }.toSet() +
                    partition.second.map { it.packageInfo }
        }
        binding.menuUnselectAll.setOnClickListener {
            viewModel.checkedApps -= viewModel.showingApps
                .map { it.packageInfo }
        }

        binding.filterEdit.doAfterTextChanged { viewModel.filterText = it.toString() }

        viewModel.appsFlow.asLiveData().observe(this) { apps ->
            adapter.submitListKeepPosition(list, apps) {
                if (apps.isNotEmpty()) {
                    binding.progress.hide()
                }
            }
        }
        return dialog
    }

    private fun handlePreAction(action: Runnable) {
        if (!isAdded) {
            pendingPreActions += action
        } else {
            action.run()
        }
    }

    private fun handlePostAction(action: Runnable) {
        if (!isAdded) {
            pendingPostActions += action
        } else {
            action.run()
        }
    }

    /** The supplied listener is called when the user confirms a valid selection.  */
    fun addOnPositiveButtonClickListener(onPositiveButtonClickListener: Consumer<Set<PackageInfo>>) =
        handlePostAction {
            viewModel.onPositiveButtonClickListeners.add(onPositiveButtonClickListener)
        }

    /**
     * Removes a listener previously added via [AppPickerDialog.addOnPositiveButtonClickListener].
     */
    fun removeOnPositiveButtonClickListener(onPositiveButtonClickListener: Consumer<Set<PackageInfo>>) =
        handlePostAction {
            viewModel.onPositiveButtonClickListeners.remove(onPositiveButtonClickListener)
        }

    /**
     * Removes all listeners added via [AppPickerDialog.addOnPositiveButtonClickListener].
     */
    fun clearOnPositiveButtonClickListeners() = handlePostAction {
        viewModel.onPositiveButtonClickListeners.clear()
    }

    fun setAllAppsSupplier(allAppsSupplier: Supplier<List<PackageInfo>?>) = handlePreAction {
        viewModel.allAppsSupplier = allAppsSupplier
    }

    internal fun onPreview(listener: (AppPickerDialog, Set<PackageInfo>) -> Unit) =
        handlePostAction { viewModel.onPreview = listener }

    fun setSelectionApps(checkedApps: Set<PackageInfo>) = handlePostAction {
        viewModel.checkedApps = checkedApps
    }

    fun setSelection(checkedApps: Set<String>) = handlePostAction {
        viewModel.checkedApps = checkedApps.asSequence()
            .map { packageName ->
                viewModel.allApps.firstOrNull { packageName == it.packageName }
                    ?: PackageInfo().also { it.packageName = packageName }
            }
            .toSet()
    }
}
