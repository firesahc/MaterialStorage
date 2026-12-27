package me.gm.cleaner.client.ui

import android.app.Dialog
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.widget.Toast
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.R
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.databinding.MtrlAlertSelectDialogItemBinding
import me.gm.cleaner.model.FileSystemRecordContract.DATABASE_NAME
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_DELETE_ALL
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_DELETE_APP_SPECIFIC
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_DISTINCT
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_QUERIED
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_UNINSTALLED

class PruneRecordsDialog : AppCompatDialogFragment() {
    private val parentViewModel: FileSystemRecordViewModel by viewModels({ requireParentFragment() })

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val options = listOf(
            PRUNE_DELETE_ALL to R.string.filesystem_record_clear,
            PRUNE_DELETE_APP_SPECIFIC to R.string.filesystem_record_app_specific_storage,
            PRUNE_UNINSTALLED to R.string.filesystem_record_uninstalled_apps,
            PRUNE_DISTINCT to R.string.filesystem_record_distinct,
            PRUNE_QUERIED to R.string.filesystem_record_queried,
        )
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.filesystem_record_prune_records)
            .setItems(options.map { getString(it.second) }.toTypedArray(), null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        val list = dialog.listView
        val header = MtrlAlertSelectDialogItemBinding.inflate(LayoutInflater.from(requireContext()), list, false)
        val notice = getString(R.string.prune_scope_summary)
        header.text1.text = notice
        list.addHeaderView(header.root, null, false)
        val context = requireContext().applicationContext
        lifecycleScope.launch {
            val stats = withContext(Dispatchers.IO) {
                val count = runCatching { CleanerClient.service?.databaseCount() }.getOrNull()
                    ?: return@withContext null
                val size = context.createDeviceProtectedStorageContext().getDatabasePath(DATABASE_NAME).length()
                context.getString(R.string.filesystem_record_database_size, count, Formatter.formatFileSize(context, size))
            }
            if (stats != null) header.text1.text = "$stats\n\n$notice"
        }
        list.setOnItemClickListener { _, _, position, _ ->
            val (method, title) = options.getOrNull(position - list.headerViewsCount) ?: return@setOnItemClickListener
            confirm(method, title)
        }
        return dialog
    }

    private fun confirm(method: Int, title: Int) {
        val model = parentViewModel
        val context = requireContext().applicationContext
        fun feedback(message: Int) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        val connection = CleanerClient.connection ?: return feedback(R.string.prune_disconnected)
        val filter = if (method == PRUNE_QUERIED) {
            model.confirmedFilter() ?: return feedback(R.string.prune_wait_filter)
        } else null
        val message = if (filter == null) {
            getString(R.string.prune_global_scope)
        } else {
            getString(
                R.string.prune_filtered_scope,
                if (filter.text.isEmpty()) getString(R.string.prune_no_search) else "“${filter.text}”",
                getString(if (filter.hideSpecific) R.string.prune_specific_hidden else R.string.prune_specific_included),
                model.checkedFilterApps.size,
            )
        }
        requireParentFragment().confirmDeletion(title, message, R.string.delete) {
            if (CleanerClient.connection !== connection) return@confirmDeletion feedback(R.string.prune_disconnected)
            if (filter != null) {
                if (filter !== model.confirmedFilter()) return@confirmDeletion feedback(R.string.prune_filter_changed)
                model.pruneVisible(filter, ::feedback)
            } else {
                model.viewModelScope.launch {
                    model.setLoading()
                    try {
                        withContext(Dispatchers.IO) {
                            if (CleanerClient.connection !== connection) return@withContext false
                            if (method == PRUNE_UNINSTALLED) connection.remote.pruneUninstalledRecords()
                            else connection.remote.pruneRecords(method.toLong(), null, false, null)
                            true
                        }.also { sent ->
                            feedback(if (sent) R.string.prune_completed else R.string.prune_disconnected)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        feedback(if (method == PRUNE_UNINSTALLED && e is IllegalStateException)
                            R.string.filesystem_record_prune_uninstalled_failed else R.string.prune_result_unknown)
                    } finally {
                        model.reload()
                    }
                }
            }
        }
        dismiss()
    }
}
