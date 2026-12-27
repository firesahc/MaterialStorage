package me.gm.cleaner.client.ui

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.R
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.client.PackageAssociations
import me.gm.cleaner.client.queryAssociations
import me.gm.cleaner.core.config.ConfiguredPolicyStoreProvider
import me.gm.cleaner.core.config.PolicyStoreFailureKind
import me.gm.cleaner.core.config.removeReadOnlyRules
import me.gm.cleaner.core.config.removeRedirectRules
import me.gm.cleaner.dao.AppLabelCache

/** 确认绑定本次预览及页面。重建时丢弃旧确认，不能恢复后自动提交。 */
internal fun Fragment.confirmDeletion(
    @StringRes title: Int, message: String, @StringRes action: Int, confirm: () -> Unit,
) {
    val owner = viewLifecycleOwner
    val dialog = MaterialAlertDialogBuilder(requireContext())
        .setTitle(title)
        .setMessage(message)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(action) { _, _ ->
            if (viewLifecycleOwnerLiveData.value === owner && !isStateSaved) confirm()
        }.create()
    val observer = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) = dialog.dismiss()
    }
    owner.lifecycle.addObserver(observer)
    dialog.setOnDismissListener { owner.lifecycle.removeObserver(observer) }
    dialog.show()
}

internal data class RuleDeletion(
    val mount: Boolean, val names: List<String>, val revision: String,
) {
    fun matches(associations: PackageAssociations?, currentRevision: String): Boolean =
        associations != null && revision == currentRevision && names.isNotEmpty() &&
            names == if (mount) associations.processPackages else associations.uidPackages
}

private fun currentRevision(mount: Boolean): String {
    val snapshot = ConfiguredPolicyStoreProvider.instance.snapshots.value
    return if (mount) snapshot.redirect.revision else snapshot.readOnly.revision
}

internal fun Fragment.confirmRuleDeletion(model: AppListModel, mount: Boolean) {
    val scope = viewLifecycleOwner.lifecycleScope
    val context = requireContext().applicationContext
    scope.launch {
        val preview = withContext(Dispatchers.IO) {
            val linked = queryAssociations(model.packageInfo) ?: return@withContext null
            val names = if (mount) linked.processPackages else linked.uidPackages
            val request = RuleDeletion(mount, names, currentRevision(mount))
            val labels = names.joinToString("\n") { name ->
                val label = if (name == model.packageInfo.packageName) model.label
                    else AppLabelCache.getLabelIfCached(name)
                if (label.isNullOrBlank() || label == name) name else "$label ($name)"
            }
            request to labels
        }
        if (preview == null) {
            Toast.makeText(context, R.string.storage_redirect_associations_unavailable, Toast.LENGTH_LONG).show()
            return@launch
        }
        val (request, labels) = preview
        val reason = when {
            request.names.size == 1 -> ""
            mount -> getString(R.string.delete_shared_process) + "\n"
            else -> getString(R.string.delete_shared_uid) + "\n"
        }
        val title = if (mount) R.string.delete_all_mount_rules else R.string.delete_all_read_only
        val message = reason + getString(R.string.delete_rules_scope, request.names.size, labels)
        confirmDeletion(title, message, R.string.delete_rules_action) {
            scope.launch {
                val result = withContext(Dispatchers.IO) { request.commit(model) }
                Toast.makeText(context, result, Toast.LENGTH_LONG).show()
            }
        }
    }
}

@StringRes
private fun RuleDeletion.commit(model: AppListModel): Int {
    val linked = queryAssociations(model.packageInfo) ?: return R.string.storage_redirect_associations_unavailable
    if (!matches(linked, currentRevision(mount))) return R.string.delete_scope_changed
    val store = ConfiguredPolicyStoreProvider.instance
    val result = if (mount) {
        store.updateRedirect(revision) { it.removeRedirectRules(names) }
    } else {
        store.updateReadOnly(revision) { it.removeReadOnlyRules(names) }
    }
    if (!result.success) return when (result.failureKind) {
        PolicyStoreFailureKind.REVISION_CONFLICT -> R.string.delete_scope_changed
        PolicyStoreFailureKind.CORRUPT_SOURCE -> R.string.storage_redirect_policy_corrupt
        else -> R.string.storage_redirect_policy_write_failed
    }
    if (!result.changed) return R.string.delete_rules_unchanged
    val service = CleanerClient.service ?: return R.string.delete_sync_unknown
    return try {
        if (mount) {
            service.notifySrChanged()
            if (model.mountState != AppListModel.STATE_UNMOUNTED) service.remount(names.toTypedArray())
        } else service.notifyReadOnlyChanged()
        R.string.delete_rules_done
    } catch (_: Exception) {
        R.string.delete_sync_unknown
    }
}
