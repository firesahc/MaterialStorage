package me.gm.cleaner.client.ui

import android.app.Dialog
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.R
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.client.PackageAssociations
import me.gm.cleaner.client.queryAssociations
import me.gm.cleaner.client.ui.storageredirect.MountWizard
import me.gm.cleaner.client.ui.storageredirect.RedirectReachabilityAnalyzer
import me.gm.cleaner.core.common.RuntimeFileUtils
import me.gm.cleaner.core.config.ConfigSourceHealth
import me.gm.cleaner.core.config.ConfiguredPolicyStoreProvider
import me.gm.cleaner.core.config.PolicyStoreFailureKind
import me.gm.cleaner.core.config.toPolicyRuleIndex
import me.gm.cleaner.dao.ServiceMoreOptionsPreferences

internal enum class BatchAction(val title: Int) {
    IMPORT(R.string.import_title), MOUNT(R.string.apply_mount_rules_template_to_title),
    READ_ONLY(R.string.apply_read_only_template_to_title),
}

private class BatchError(val messageRes: Int) : Exception()

private fun MoreOptionsFragment.runBatch(fallback: Int, action: suspend () -> Unit) {
    lifecycleScope.launch {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("MC/Policy", "Batch action failed", e)
            Toast.makeText(requireContext(), (e as? BatchError)?.messageRes ?: fallback, Toast.LENGTH_LONG).show()
        }
    }
}

internal fun MoreOptionsFragment.exportMountRules(uri: Uri) = runBatch(R.string.batch_export_failed) {
    val resolver = requireContext().contentResolver
    withContext(Dispatchers.IO) {
        val store = ConfiguredPolicyStoreProvider.instance
        val text = synchronized(store) {
            when (store.readRedirect().health) {
                ConfigSourceHealth.CORRUPT -> throw BatchError(R.string.storage_redirect_policy_corrupt)
                ConfigSourceHealth.MISSING -> "{}"
                ConfigSourceHealth.VALID -> store.readRawRedirect()
            }
        }
        checkNotNull(resolver.openOutputStream(uri)).use { it.write(text.toByteArray()) }
    }
    Toast.makeText(requireContext(), R.string.batch_export_done, Toast.LENGTH_SHORT).show()
}

internal fun MoreOptionsFragment.selectBatchApps(action: BatchAction, uri: Uri? = null) =
    runBatch(R.string.batch_apps_unavailable) {
        val resolver = requireContext().contentResolver
        val imported = uri?.let {
            val bytes = withContext(Dispatchers.IO) {
                try {
                    checkNotNull(resolver.openInputStream(it)).use { stream -> stream.readBytes() }
                } catch (e: Exception) {
                    throw BatchError(R.string.batch_read_failed)
                }
            }
            withContext(Dispatchers.Default) {
                try {
                    parseMountImport(bytes.decodeToString(throwOnInvalidSequence = true))
                } catch (e: Exception) {
                    throw BatchError(R.string.batch_invalid_file)
                }
            }
        }
        val (apps, defaults) = withContext(Dispatchers.IO) {
            if (imported != null) {
                val service = checkNotNull(CleanerClient.service)
                val counts = ConfiguredPolicyStoreProvider.instance.readSnapshot().toPolicyRuleIndex()
                // 保留旧版按包名导入未安装应用配置的能力。
                imported.keys.mapNotNull { service.getPackageInfo(it, 0) } to
                    imported.keys.filterTo(mutableSetOf()) { counts.srCount(it) == 0 }
            } else {
                val packages = CleanerClient.service?.getInstalledPackages(0)
                check(packages != null && packages.isComplete)
                packages.list.filter { it.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
                    .distinctBy { it.packageName } to emptySet<String>()
            }
        }
        if (apps.isEmpty() && defaults.isEmpty()) throw BatchError(R.string.batch_empty)
        if (childFragmentManager.isStateSaved) return@runBatch
        AppPickerDialog().apply {
            arguments = bundleOf("title" to action.title, "summary" to R.string.batch_scope,
                "positive" to R.string.batch_preview)
            setAllAppsSupplier { apps }
            setSelection(defaults)
            onPreview { picker, checked ->
                (picker.requireParentFragment() as MoreOptionsFragment).previewBatch(action, checked, imported)
            }
        }.show(childFragmentManager, null)
    }

private fun MoreOptionsFragment.previewBatch(
    action: BatchAction, selected: Set<PackageInfo>, imported: Map<String, MountPairs>?,
) = runBatch(R.string.storage_redirect_policy_invalid) {
    if (selected.isEmpty()) throw BatchError(R.string.batch_none_selected)
    val preview = withContext(Dispatchers.IO) {
        val snapshot = ConfiguredPolicyStoreProvider.instance.readSnapshot()
        if (snapshot.redirect.health == ConfigSourceHealth.CORRUPT ||
            action == BatchAction.READ_ONLY && snapshot.readOnly.health == ConfigSourceHealth.CORRUPT
        ) throw BatchError(R.string.storage_redirect_policy_corrupt)
        val associations = mutableMapOf<PackageInfo, PackageAssociations>()
        val plan = when (action) {
            BatchAction.IMPORT -> RuleBatchPlan.mounts(snapshot, selected.associate {
                it.packageName to checkNotNull(imported).getValue(it.packageName)
            })
            BatchAction.MOUNT -> {
                val answers = ServiceMoreOptionsPreferences.editMountRulesTemplate
                RuleBatchPlan.mounts(snapshot, selected.associate { info ->
                    val names = queryAssociations(info) ?: throw BatchError(R.string.storage_redirect_associations_unavailable)
                    associations[info] = names
                    info.packageName to MountWizard(info).createRules(answers, names.uidPackages)
                })
            }
            BatchAction.READ_ONLY -> {
                val paths = ServiceMoreOptionsPreferences.editReadOnlyTemplate.sorted()
                val mounts = snapshot.mountPairs()
                RuleBatchPlan.readOnly(snapshot, selected.associate { info ->
                    val rules = mounts[info.packageName].orEmpty()
                    info.packageName to paths.map { RedirectReachabilityAnalyzer.mountedPath(rules, it) }
                        .filterNot { RuntimeFileUtils.isKnownAppDirPaths(it, info.packageName) }
                })
            }
        }
        BatchPreview(action, plan, associations)
    }
    if (preview.plan.changedCount == 0) throw BatchError(R.string.batch_unchanged)
    if (!childFragmentManager.isStateSaved) {
        BatchPreviewDialog().apply { initial = preview }.show(childFragmentManager, null)
    }
}

internal class BatchPreview(
    val action: BatchAction,
    val plan: RuleBatchPlan,
    val associations: Map<PackageInfo, PackageAssociations>,
)

internal class BatchPreviewModel : ViewModel() {
    var pending: BatchPreview? = null
}

class BatchPreviewDialog : AppCompatDialogFragment() {
    internal var initial: BatchPreview? = null
    private val model: BatchPreviewModel by viewModels()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        if (savedInstanceState == null) model.pending = initial
        val preview = model.pending ?: return MaterialAlertDialogBuilder(requireContext())
            .setMessage(R.string.batch_picker_expired).setPositiveButton(android.R.string.ok, null).create()
        val groups = preview.plan.changes.keys.groupBy { preview.plan.changes.getValue(it) }
        val message = buildString {
            append(getString(R.string.batch_counts, groups[RuleChange.ADD].orEmpty().size,
                groups[RuleChange.REPLACE].orEmpty().size, groups[RuleChange.CLEAR].orEmpty().size,
                groups[RuleChange.KEEP].orEmpty().size))
            append("\n\n").append(getString(R.string.batch_scope))
            for ((change, title) in listOf(RuleChange.CLEAR to R.string.batch_clear,
                RuleChange.REPLACE to R.string.batch_replace, RuleChange.ADD to R.string.batch_add)) {
                val packages = groups[change] ?: continue
                append("\n\n").append(getString(title)).append('\n').append(packages.sorted().joinToString("\n"))
            }
        }
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(preview.action.title).setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (preview.action == BatchAction.IMPORT) R.string.import_title else R.string.batch_apply) { _, _ ->
                if (model.pending === preview) {
                    model.pending = null
                    (requireParentFragment() as MoreOptionsFragment).commitBatch(preview)
                }
            }.create()
    }
}

private fun MoreOptionsFragment.commitBatch(preview: BatchPreview) = runBatch(R.string.batch_unknown) {
    val synced = withContext(Dispatchers.IO) {
        for ((info, expected) in preview.associations) {
            val current = queryAssociations(info) ?: throw BatchError(R.string.storage_redirect_associations_unavailable)
            if (current != expected) throw BatchError(R.string.storage_redirect_associations_changed)
        }
        val result = preview.plan.commit(ConfiguredPolicyStoreProvider.instance)
        if (!result.success) throw BatchError(when (result.failureKind) {
            PolicyStoreFailureKind.REVISION_CONFLICT -> R.string.batch_conflict
            PolicyStoreFailureKind.CORRUPT_SOURCE -> R.string.storage_redirect_policy_corrupt
            PolicyStoreFailureKind.INVALID_MUTATION -> R.string.storage_redirect_policy_invalid
            else -> R.string.batch_unknown
        })
        if (!result.changed) throw BatchError(R.string.batch_unchanged)
        try {
            val service = CleanerClient.service ?: return@withContext false
            if (preview.action == BatchAction.READ_ONLY) service.notifyReadOnlyChanged() else service.notifySrChanged()
            true
        } catch (e: Exception) {
            Log.w("MC/Policy", "Cannot confirm service notification", e)
            false
        }
    }
    val message = if (synced) getString(R.string.batch_saved, preview.plan.changedCount)
        else getString(R.string.batch_pending)
    Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
}
