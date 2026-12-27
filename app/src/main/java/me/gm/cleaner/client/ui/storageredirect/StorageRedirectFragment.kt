package me.gm.cleaner.client.ui.storageredirect

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.IntDef
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.navigation.fragment.navArgs
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.BuildConfig
import me.gm.cleaner.R
import me.gm.cleaner.app.BaseFragment
import me.gm.cleaner.app.ConfirmationDialog
import me.gm.cleaner.app.InfoDialog
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.client.PackageAssociations
import me.gm.cleaner.client.queryAssociations
import me.gm.cleaner.client.ui.storageredirect.ConnectionState.Companion.LEVEL_ERROR
import me.gm.cleaner.client.ui.storageredirect.ConnectionState.Companion.LEVEL_INFO
import me.gm.cleaner.client.ui.storageredirect.ExitMode.Companion.ASK_OR_EXIT
import me.gm.cleaner.client.ui.storageredirect.ExitMode.Companion.EXIT
import me.gm.cleaner.client.ui.storageredirect.ExitMode.Companion.SAVE_AND_EXIT
import me.gm.cleaner.client.ui.storageredirect.ExitMode.Companion.SAVE_AND_REMOUNT_AND_EXIT
import me.gm.cleaner.dao.AppLabelCache
import me.gm.cleaner.dao.ServiceMoreOptionsPreferences
import me.gm.cleaner.databinding.StorageRedirectFragmentBinding
import me.gm.cleaner.net.NetworkConnectionState
import me.gm.cleaner.util.DividerDecoration
import me.gm.cleaner.core.config.PolicyStoreResult
import me.gm.cleaner.core.common.RuntimeFileUtils
import me.gm.cleaner.util.PermissionUtils
import me.gm.cleaner.core.common.RuntimeSystemProperties
import me.gm.cleaner.util.fixEdgeEffect
import me.gm.cleaner.util.listFormat
import me.gm.cleaner.util.overScrollIfContentScrollsPersistent
import me.gm.cleaner.widget.recyclerview.submitDiffList

class StorageRedirectFragment : BaseFragment() {
    private val args: StorageRedirectFragmentArgs by navArgs()
    private val viewModel: StorageRedirectViewModel by viewModels()
    private val preferenceChanged: Boolean
        get() = viewModel.hasUnsavedChanges()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setHasOptionsMenu(true)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        val binding = StorageRedirectFragmentBinding.inflate(layoutInflater)
        setAppBar(binding.root)
        val toolbar = requireToolbar()
        toolbar.setNavigationOnClickListener { onNavigateUp(ASK_OR_EXIT) }
        toolbar.setNavigationIcon(R.drawable.ic_outline_close_24)
        toolbar.title = AppLabelCache.getPackageLabel(args.pi)

        val list = binding.list
        requireAppBarLayout().setLiftOnScrollTargetView(list)
        val mountHeaderAdapter = MountHeaderAdapter()
        val buttonsAdapter = ButtonsAdapter(this, viewModel)
        val adapters = ConcatAdapter(mountHeaderAdapter, buttonsAdapter)
        list.adapter = adapters
        val layoutManager = GridLayoutManager(requireContext(), 1)
        list.layoutManager = layoutManager
        list.setHasFixedSize(true)
        list.fixEdgeEffect()
        list.overScrollIfContentScrollsPersistent()
        list.addItemDecoration(DividerDecoration(list).apply {
            setDivider(resources.getDrawable(R.drawable.list_divider_material, null))
            setAllowDividerAfterLastItem(false)
        })

        val hintAdapter = HintCategoryAdapter()
        viewModel.hintsLiveData.observe(viewLifecycleOwner) { hints ->
            if (hints.isEmpty()) {
                adapters.removeAdapter(hintAdapter)
            } else {
                hintAdapter.submitList(hints) {
                    adapters.addAdapter(
                        adapters.adapters.indexOfFirst { it is StatusCategoryAdapter } + 1,
                        hintAdapter
                    )
                    if (savedInstanceState == null &&
                        layoutManager.findFirstCompletelyVisibleItemPosition() == 0
                    ) {
                        list.scrollToPosition(0)
                    }
                }
            }
        }

        val mountRuleTitleAdapter = MountRuleTitleAdapter()
        val mountRulesAdapter = MountRulesAdapter(this, viewModel)
        viewModel.mountRulesLiveData.observe(viewLifecycleOwner) { mountRules ->
            mountRulesAdapter.submitDiffList(mountRules)
            toolbar.subtitle = if (preferenceChanged) getString(R.string.storage_redirect_not_saved)
            else null
        }
        val wizardAdapter = WizardAdapter(this, viewModel)
        viewModel.associationLiveData.observe(viewLifecycleOwner) {
            wizardAdapter.notifyItemChanged(0)
            buttonsAdapter.notifyItemChanged(0)
        }

        viewModel.modeLiveData.observe(viewLifecycleOwner) { mode ->
            if (BuildConfig.DEBUG) Log.i("CleanerTest", "StorageRedirect: mode=$mode")
            val dynamicAdapters = listOf(mountRuleTitleAdapter, mountRulesAdapter, wizardAdapter)
            val currentAdapters = when (mode) {
                is Mode.Welcome -> emptyList()
                is Mode.Editor -> listOf(mountRuleTitleAdapter, mountRulesAdapter)
                is Mode.Wizard -> listOf(wizardAdapter)
                else -> {
                    Log.w("StorageRedirect", "unexpected mode: $mode")
                    emptyList()
                }
            }
            (dynamicAdapters - currentAdapters).forEach {
                adapters.removeAdapter(it)
            }
            currentAdapters.forEachIndexed { index, adapter ->
                adapters.addAdapter(
                    adapters.adapters.indexOfFirst { it is MountHeaderAdapter } + index + 1,
                    adapter
                )
            }
            buttonsAdapter.notifyItemChanged(0)
        }
        viewModel.testLiveData.observe(viewLifecycleOwner) {
            buttonsAdapter.notifyItemChanged(0)
        }
        viewModel.mountRulesLiveData.observe(viewLifecycleOwner) {
            if (viewModel.test.isNotEmpty()) {
                buttonsAdapter.notifyItemChanged(0)
            }
        }

        viewModel.ensureSettingsInitialized(args.pi)
        if (savedInstanceState == null) {
            if (args.pi.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 &&
                ("android.media" == args.pi.sharedUserId ||
                        args.pi.packageName.startsWith("com.") &&
                        args.pi.packageName.contains(".android.providers.media"))
            ) {
                InfoDialog.newInstance(getString(R.string.storage_redirect_confirm_media))
                    .show(childFragmentManager, null)
            }
            if (args.pi.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) {
                viewModel.addHint(
                    LEVEL_ERROR, getString(R.string.storage_redirect_warn_system)
                )
            }
            if (!PermissionUtils.containsStoragePermissions(args.pi)) {
                viewModel.addHint(
                    LEVEL_INFO, getString(R.string.storage_redirect_warn_no_storage_permissions)
                )
            }
            if (ServiceMoreOptionsPreferences.openWizardByDefault) {
                viewModel.mode = Mode.Wizard
            } else if (viewModel.mountRules.isNotEmpty()) {
                viewModel.mode = Mode.Editor
            }
        }

        if (RuntimeSystemProperties.getBoolean("persist.sys.fuse", false) ?: false &&
            CleanerClient.pingBinder()
        ) {
            val readOnlyHeaderAdapter = ReadOnlyHeaderAdapter()
            val readOnlyAdapter = ReadOnlyAdapter(this, viewModel)
            viewModel.readOnlyPathsLiveData.observe(viewLifecycleOwner) { readOnlyPaths ->
                readOnlyAdapter.submitDiffList(readOnlyPaths)
                toolbar.subtitle =
                    if (preferenceChanged) getString(R.string.storage_redirect_not_saved) else null
            }
            if (savedInstanceState == null) {
                adapters.addAdapter(readOnlyHeaderAdapter)
                adapters.addAdapter(readOnlyAdapter)
            }
        }

        val permissions = viewModel.loadStoragePermissions(args.pi)
        if (permissions.isNotEmpty()) {
            val permissionsAdapter = PermissionsCategoryAdapter(
                permissions, args.pi.applicationInfo, viewModel
            )
            if (savedInstanceState == null) {
                adapters.addAdapter(permissionsAdapter)
            }
        }

        lifecycleScope.launch {
            if (viewModel.runningStatus == null) {
                viewModel.loadRunningStatusAsync(args.pi.packageName, requireContext()).await()
            }
            val runningStatus = viewModel.runningStatus
            if (runningStatus?.isNotEmpty() == true) {
                val statusAdapter = StatusCategoryAdapter(runningStatus)
                if (savedInstanceState == null) {
                    adapters.addAdapter(0, statusAdapter)
                }
                if (savedInstanceState == null && layoutManager.findFirstCompletelyVisibleItemPosition() == 0) {
                    list.scrollToPosition(0)
                }
            }

        }

        viewLifecycleOwner.lifecycleScope.launch {
            if (viewModel.associations == null) {
                val names = withContext(Dispatchers.IO) { queryAssociations(args.pi) }
                if (viewModel.associations == null && names != null) {
                    showAssociations(names)
                } else if (viewModel.associations == null) {
                    Toast.makeText(requireContext(), R.string.storage_redirect_associations_unavailable,
                        Toast.LENGTH_LONG).show()
                }
            } else {
                viewModel.initMountWizard(args.pi)
            }
        }

        viewModel.appCategoryLiveData.observe(viewLifecycleOwner) { appCategory ->
            setHasOptionsMenu(false)
            setHasOptionsMenu(true)
        }

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    onNavigateUp(ASK_OR_EXIT)
                }
            }
        )
        super.onCreateView(inflater, container, savedInstanceState)
        return binding.root
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        menu.clear()
        when (viewModel.appCategory) {
            is NetworkConnectionState.Loading -> {
                inflater.inflate(R.menu.toolbar_app_category, menu)
                menu.findItem(R.id.menu_app_category).setIcon(R.drawable.outline_refresh_24)
            }

            is NetworkConnectionState.Success -> if (viewModel.appCategory.getOrNull() != null) {
                inflater.inflate(R.menu.toolbar_app_category, menu)
            }

            is NetworkConnectionState.Failure -> {
                inflater.inflate(R.menu.toolbar_app_category, menu)
                menu.findItem(R.id.menu_app_category)
                    .setIcon(R.drawable.outline_error_outline_24)
            }
        }
        inflater.inflate(R.menu.toolbar_save, menu)
        inflater.inflate(R.menu.toolbar_add_read_only_template, menu)
        inflater.inflate(R.menu.applist_item, menu)
        menu.findItem(R.id.menu_delete_all_mount_rules).setTitle(R.string.editor_clear_mount)
        menu.findItem(R.id.menu_delete_all_read_only).setTitle(R.string.editor_clear_read_only)
    }

    private fun showAssociations(names: PackageAssociations) {
        viewModel.initMountWizard(args.pi)
        viewModel.associations = names
        val hints = mutableListOf<Pair<Int, String>>()
        fun hint(packages: List<String>, id: Int, value: String?) {
            val others = packages.filterNot { it == args.pi.packageName }
            if (others.isNotEmpty()) {
                hints += LEVEL_INFO to getString(id, value, others.listFormat(getString(R.string.delimiter)))
            }
        }
        hint(names.uidPackages, R.string.storage_redirect_warn_shared_userid, args.pi.sharedUserId)
        hint(names.processPackages, R.string.storage_redirect_warn_shared_proc, args.pi.applicationInfo.processName)
        viewModel.replaceAssociationHints(hints)
    }

    private var checking = false
    private var saving: kotlinx.coroutines.Job? = null

    private fun withConfirmedPackages(action: (PackageAssociations) -> Unit) {
        if (checking || saving?.isActive == true) return
        viewLifecycleOwner.lifecycleScope.launch {
            checking = true
            val names = try {
                withContext(Dispatchers.IO) { queryAssociations(args.pi) }
            } finally {
                checking = false
            }
            if (names == null) {
                Toast.makeText(requireContext(), R.string.storage_redirect_associations_unavailable,
                    Toast.LENGTH_LONG).show()
                return@launch
            }
            if (names != viewModel.associations) {
                showAssociations(names)
                InfoDialog.newInstance(getString(R.string.storage_redirect_associations_changed) +
                    "\n\n" + getString(R.string.editor_mount_scope, names.processPackages.joinToString("\n")) +
                    "\n\n" + getString(R.string.editor_read_only_scope, names.uidPackages.joinToString("\n")))
                    .show(childFragmentManager, null)
                return@launch
            }
            action(names)
        }
    }

    private fun prepareSave(names: PackageAssociations) {
        if (viewModel.mode is Mode.Wizard) {
            val generated = viewModel.wizard.rulesForEditor(names.uidPackages, viewModel.mountRules)
            viewModel.updateMountRules {
                clear()
                addAll(generated)
                add(null to null)
            }
        }
        if (preferenceChanged) {
            val rules = viewModel.mountRules
            val inaccessible = mutableListOf<String>()
            val unverified = mutableListOf<String>()
            for (path in viewModel.readOnlyPaths) {
                val result = RedirectReachabilityAnalyzer.accessiblePlaces(rules, path)
                if (result.paths.isNotEmpty()) continue
                if (result.complete) inaccessible += path else unverified += path
            }
            if (inaccessible.isNotEmpty() || unverified.isNotEmpty()) {
                val warning = buildList {
                    if (unverified.isNotEmpty()) add(getString(
                        R.string.storage_redirect_read_only_paths_unverified,
                        unverified.joinToString("\n")
                    ))
                    if (inaccessible.isNotEmpty()) add(getString(
                        R.string.storage_redirect_read_only_paths_inaccessible,
                        inaccessible.joinToString("\n")
                    ))
                }.joinToString("\n\n")
                ConfirmationDialog
                    .newInstance(warning)
                    .apply {
                        addOnPositiveButtonClickListener {
                            onNavigateUp(SAVE_AND_REMOUNT_AND_EXIT)
                        }
                    }
                    .show(childFragmentManager, null)
            } else {
                val dirOps = viewModel.wizard.getRecommendDirOps(
                    viewModel.configuredMountRules(),
                    viewModel.mountRules
                )
                if (dirOps.isEmpty()) {
                    onNavigateUp(SAVE_AND_REMOUNT_AND_EXIT)
                } else {
                    val entries = ArrayList<Pair<String, String>>(dirOps.size)
                    val moveItems = ArrayList<Boolean>(dirOps.size)
                    val checkedItems = ArrayList<Boolean>(dirOps.size)
                    dirOps.forEach { op ->
                        entries += op.from to op.to
                        moveItems += op is MountWizard.DirOp.Move
                        checkedItems += op.checkByDefault
                    }
                    RecommendDirOpsDialog
                        .newInstance(
                            entries,
                            moveItems.toBooleanArray(),
                            checkedItems.toBooleanArray()
                        )
                        .show(childFragmentManager, null)
                }
            }
        } else if (viewModel.runningStatus?.isNotEmpty() == true &&
            viewModel.hasMountException
        ) {
            AskRemountDialog()
                .show(childFragmentManager, null)
        } else {
            onNavigateUp(SAVE_AND_EXIT)
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.menu_save -> {
            withConfirmedPackages(::prepareSave)
            true
        }

        R.id.menu_app_category -> {
            when (viewModel.appCategory) {
                is NetworkConnectionState.Loading -> {
                    InfoDialog
                        .newInstance(getString(R.string.loading))
                        .show(childFragmentManager, null)
                }

                is NetworkConnectionState.Success -> {
                    val appCategory = viewModel.appCategory.getOrNull()
                    if (appCategory != null) {
                        val paths = appCategory.marks.joinToString("\n")
                        val hint = when (appCategory.type) {
                            AppType.COMMON -> getString(
                                R.string.storage_redirect_app_category_hint,
                                getString(R.string.storage_redirect_common_type),
                                getString(R.string.storage_redirect_common_rationale),
                                paths
                            )

                            AppType.DOWNLOAD -> getString(
                                R.string.storage_redirect_app_category_hint,
                                getString(R.string.storage_redirect_download_type),
                                getString(R.string.storage_redirect_download_rationale),
                                paths
                            )

                            AppType.ALL_FILES_ACCESS -> getString(
                                R.string.storage_redirect_app_category_hint,
                                getString(R.string.storage_redirect_all_files_access_type),
                                getString(R.string.storage_redirect_all_files_access_rationale),
                                paths
                            )

                            else -> getString(R.string.storage_redirect_app_category_err)
                        } + if (ServiceMoreOptionsPreferences.isUsingDefaultRepo) {
                            getString(R.string.storage_redirect_app_category_default_repo_hint)
                        } else {
                            ""
                        }
                        InfoDialog
                            .newInstance(hint)
                            .show(childFragmentManager, null)
                    }
                }

                is NetworkConnectionState.Failure -> {
                    InfoDialog
                        .newInstance(getString(R.string.network_connection_failed))
                        .show(childFragmentManager, null)
                }
            }
            true
        }

        R.id.menu_add_read_only_template -> {
            viewModel.updateReadOnlyPaths {
                val rules = viewModel.mountRules
                val mountedReadOnlyPaths =
                    ServiceMoreOptionsPreferences.editReadOnlyTemplate.asSequence()
                        .map { path ->
                            RedirectReachabilityAnalyzer.mountedPath(rules, path)
                        }
                        .filterNot { path ->
                            RuntimeFileUtils.isKnownAppDirPaths(path, args.pi.packageName)
                        }
                        .filterNot { path ->
                            viewModel.readOnlyPaths.contains(path)
                        }
                        .sorted()
                        .toList()
                addAll(size - 1, mountedReadOnlyPaths)
            }
            true
        }

        R.id.menu_delete_all_mount_rules -> {
            if (BuildConfig.DEBUG) Log.i("CleanerTest", "StorageRedirect: delete all mount rules")
            viewModel.updateMountRules {
                clear()
                add(null to null)
            }
            true
        }

        R.id.menu_delete_all_read_only -> {
            viewModel.updateReadOnlyPaths {
                clear()
                add(null)
            }
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    fun onNavigateUp(@ExitMode mode: Int) {
        when (mode) {
            ASK_OR_EXIT -> if (preferenceChanged) {
                ConfirmationDialog
                    .newInstance(getString(R.string.quit_without_save))
                    .apply {
                        addOnPositiveButtonClickListener {
                            val parentFragment =
                                it.requireParentFragment() as StorageRedirectFragment
                            parentFragment.onNavigateUp(EXIT)
                        }
                    }
                    .show(childFragmentManager, null)
            } else {
                findNavController().navigateUp()
            }

            SAVE_AND_EXIT, SAVE_AND_REMOUNT_AND_EXIT -> save(mode)
            EXIT -> findNavController().navigateUp()
        }
    }

    internal fun save(
        @ExitMode mode: Int,
        directoryOps: () -> FileActionResult = { FileActionResult.COMPLETED },
    ) {
        withConfirmedPackages { names ->
            val remount = mode == SAVE_AND_REMOUNT_AND_EXIT
            val permissions = viewModel.permissionToGrant.toMap()
            val app = args.pi.applicationInfo
            saving = viewLifecycleOwner.lifecycleScope.launch {
                val warnings = mutableListOf<Int>()
                val failure = withContext(Dispatchers.IO) {
                    val mount = saveStep { viewModel.writeMountRules(names.processPackages) }
                    if (!mount.success) return@withContext ruleSaveMessages(mount, null)
                    if (mount.changed && !requestService { CleanerClient.service?.notifySrChanged() }) {
                        warnings += R.string.editor_sync_unknown
                    }
                    val readOnly = saveStep { viewModel.writeReadOnlyPaths(names.uidPackages) }
                    if (!readOnly.success) return@withContext ruleSaveMessages(mount, readOnly)
                    if (readOnly.changed && !requestService { CleanerClient.service?.notifyReadOnlyChanged() }) {
                        warnings += R.string.editor_sync_unknown
                    }
                    when (try {
                        directoryOps()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("MC/Policy", "Directory operation unconfirmed", e)
                        FileActionResult.UNKNOWN
                    }) {
                        FileActionResult.COMPLETED -> Unit
                        FileActionResult.FAILED -> warnings += R.string.editor_files_failed
                        FileActionResult.UNKNOWN -> warnings += R.string.editor_files_unknown
                    }
                    emptyList<Int>()
                }
                if (failure.isNotEmpty()) {
                    showSaveFeedback(failure + warnings)
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    permissions.forEach { (permission, grant) ->
                        if (grant != PackageManager.PERMISSION_GRANTED &&
                            (remount || viewModel.isRuntime(permission)) &&
                            !viewModel.setPackagePermission(app, permission, true)
                        ) warnings += R.string.editor_permission_unknown
                    }
                    if (remount && viewModel.runningStatus?.isNotEmpty() == true) {
                        val requested = requestService {
                            CleanerClient.service?.remount(names.processPackages.toTypedArray())
                        }
                        if (!requested) warnings += R.string.editor_remount_unknown
                    }
                }
                if (warnings.isNotEmpty()) showSaveFeedback(warnings.distinct())
                findNavController().navigateUp()
            }
        }
    }

    private fun showSaveFeedback(messages: List<Int>) {
        val message = messages.joinToString("\n") { getString(it) }
        val manager = requireActivity().supportFragmentManager
        if (!manager.isStateSaved) {
            InfoDialog.newInstance(message).show(manager, null)
        } else {
            Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
        }
    }

    private fun saveStep(write: () -> PolicyStoreResult): PolicyStoreResult = try {
        write()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("MC/Policy", "Unable to confirm rule write", e)
        PolicyStoreResult(success = false, changed = false, revision = "")
    }

    private fun requestService(call: () -> Unit?): Boolean = try {
        call() != null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("MC/Policy", "Service request unconfirmed", e)
        false
    }
}

@IntDef(value = [ASK_OR_EXIT, SAVE_AND_EXIT, SAVE_AND_REMOUNT_AND_EXIT, EXIT])
@Retention(AnnotationRetention.SOURCE)
annotation class ExitMode {
    companion object {
        const val ASK_OR_EXIT: Int = 0
        const val SAVE_AND_EXIT: Int = 1
        const val SAVE_AND_REMOUNT_AND_EXIT: Int = 2
        const val EXIT: Int = 3
    }
}
