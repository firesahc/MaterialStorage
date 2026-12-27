package me.gm.cleaner.client.ui

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.widget.SearchView
import androidx.core.view.MenuCompat
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.asLiveData
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView.Adapter.StateRestorationPolicy
import com.google.android.material.appbar.AppBarLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.R
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.client.BehaviorSettings
import me.gm.cleaner.app.BaseFragment
import me.gm.cleaner.core.config.ConfiguredPolicyStoreProvider
import me.gm.cleaner.core.config.ServicePreferences
import me.gm.cleaner.core.config.removeReadOnlyRules
import me.gm.cleaner.core.config.removeRedirectRules
import me.gm.cleaner.databinding.MountAppPickerFragmentBinding
import me.gm.cleaner.util.buildStyledTitle
import me.gm.cleaner.util.colorAccent
import me.gm.cleaner.util.fitsSystemWindowInsets
import me.gm.cleaner.util.fixEdgeEffect
import me.gm.cleaner.util.overScrollIfContentScrollsPersistent
import me.gm.cleaner.util.submitListKeepPosition
import me.gm.cleaner.widget.ThemedTabBorderSwipeRefreshLayout

class MountAppPickerFragment : BaseFragment() {
    private val viewModel: MountAppPickerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setHasOptionsMenu(true)
    }

    private fun removeUninstalledSettings(
        names: List<String>, redirectRevision: String, readOnlyRevision: String,
    ) {
        viewLifecycleOwner.lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    if (names.isEmpty() || !BehaviorSettings.ready.value ||
                        CleanerClient.service?.confirmUninstalledPackages(names.toTypedArray()) != true
                    ) return@withContext R.string.uninstalled_check_failed
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("MC/Policy", "Cannot confirm uninstalled packages", e)
                    return@withContext R.string.uninstalled_check_failed
                }
                val store = ConfiguredPolicyStoreProvider.instance
                val snapshot = store.snapshots.value
                if (snapshot.redirect.revision != redirectRevision || snapshot.readOnly.revision != readOnlyRevision) {
                    return@withContext R.string.delete_scope_changed
                }
                val redirect = store.updateRedirect(redirectRevision) {
                    it.removeRedirectRules(names)
                }
                if (!redirect.success) return@withContext R.string.storage_redirect_policy_write_failed
                val readOnly = store.updateReadOnly(readOnlyRevision) {
                    it.removeReadOnlyRules(names)
                }
                if (!readOnly.success) return@withContext if (redirect.changed) {
                    R.string.delete_uninstalled_partial
                } else R.string.storage_redirect_policy_write_failed
                BehaviorSettings.removePackages(names.toSet())
                null
            }
            if (error != null) Toast.makeText(requireContext(), error, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        val binding = MountAppPickerFragmentBinding.inflate(inflater)
        val toolbar = setAppBar(binding.root)
        toolbar.title = getString(R.string.mount_app_picker_title)
        toolbar.setNavigationIcon(R.drawable.ic_outline_close_24)
        toolbar.setNavigationOnClickListener { requireActivity().onBackPressed() }

        val adapter = AppListAdapter(
            fragment = this,
            navDestinationId = R.id.mount_app_picker_fragment,
            navAction = { model ->
                MountAppPickerFragmentDirections
                    .mountAppPickerToStorageRedirectAction(model.packageInfo)
            }
        ).apply {
            stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
        }
        val list = binding.list
        list.adapter = adapter
        list.layoutManager = GridLayoutManager(requireContext(), 1)
        list.setHasFixedSize(true)
        list.fixEdgeEffect()
        list.overScrollIfContentScrollsPersistent()
        binding.listContainer.setOnRefreshListener {
            viewModel.loadApps()
        }
        binding.retry.setOnClickListener { viewModel.loadApps() }
        binding.retryRefresh.setOnClickListener { viewModel.loadApps() }

        viewModel.uninstalledPackagesLiveData.observe(viewLifecycleOwner) { mutableUninstalledPackages ->
            if (mutableUninstalledPackages.isNotEmpty()) {
                val uninstalledPackages = mutableUninstalledPackages.toList()
                (mutableUninstalledPackages as MutableList).clear()
                val snapshot = ConfiguredPolicyStoreProvider.instance.snapshots.value
                confirmDeletion(
                    R.string.delete_uninstalled_title,
                    getString(R.string.delete_uninstalled_scope, uninstalledPackages.joinToString("\n")),
                    R.string.delete,
                ) {
                    removeUninstalledSettings(
                        uninstalledPackages, snapshot.redirect.revision, snapshot.readOnly.revision,
                    )
                }
            }
        }
        // 根据最近一次提交的列表判断是否可继续展示，异步差分期间 itemCount 可能仍是旧值。
        var hasItems = false
        viewModel.appsFlow.asLiveData().observe(viewLifecycleOwner) { apps ->
            val refreshing = binding.listContainer.isRefreshing
            val loading = apps is AppListState.Loading
            val failed = apps is AppListState.Error
            if (apps is AppListState.Done) hasItems = apps.list.isNotEmpty()
            // 失败提示是界面状态，重复搜索或旋转无需再次弹出消息。
            binding.refreshWarning.isVisible = failed && hasItems
            binding.warningContainer.isVisible = failed && !hasItems
            binding.emptyMessage.isVisible = !loading && !failed && !hasItems
            binding.listContainer.isVisible = !failed || hasItems
            if (loading && !refreshing && !hasItems) binding.progress.show() else binding.progress.hide()
            // 终态直接停止刷新，不能依赖可能被后续 submitList 取代的提交回调。
            binding.listContainer.isRefreshing = loading && (refreshing || hasItems)
            if (apps is AppListState.Done) {
                if (refreshing) adapter.submitListKeepPosition(list, apps.list)
                else adapter.submitList(apps.list)
            }
        }
        return binding.root
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        inflater.inflate(R.menu.applist_toolbar, menu)
        val menuView = menu.findItem(R.id.menu_view).subMenu!!
        MenuCompat.setGroupDividerEnabled(menuView, true)
        super.onCreateOptionsMenu(menu, inflater)
        when (ServicePreferences.sortBy) {
            ServicePreferences.SORT_BY_NAME ->
                menu.findItem(R.id.menu_sort_by_name).isChecked = true

            ServicePreferences.SORT_BY_UPDATE_TIME ->
                menu.findItem(R.id.menu_sort_by_update_time).isChecked = true
        }
        menu.findItem(R.id.menu_rule_count).isChecked = ServicePreferences.ruleCount
        menu.findItem(R.id.menu_mount_state).isChecked = ServicePreferences.mountState
        menu.findItem(R.id.menu_hide_system_app).isChecked = ServicePreferences.isHideSystemApp
        menu.findItem(R.id.menu_hide_disabled_app).isChecked = ServicePreferences.isHideDisabledApp
        menu.findItem(R.id.menu_hide_no_storage_permissions).isChecked =
            ServicePreferences.isHideNoStoragePermissionApp
        arrayOf(
            menu.findItem(R.id.menu_header_sort), menu.findItem(R.id.menu_header_hide)
        ).forEach {
            it.title = requireContext().buildStyledTitle(
                it.title!!,
                androidx.appcompat.R.attr.textAppearancePopupMenuHeader,
                requireContext().colorAccent
            )
        }

        // SearchView setup — manual, not via BaseServiceSettingsFragment
        val searchItem = menu.findItem(R.id.menu_search)
        if (viewModel.isSearching) {
            searchItem.expandActionView()
        }
        searchItem.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                viewModel.isSearching = true
                return true
            }

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                viewModel.isSearching = false
                return true
            }
        })
        val searchView = searchItem.actionView as SearchView
        searchView.setQuery(viewModel.queryText, false)
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String): Boolean {
                viewModel.queryText = query
                return true
            }

            override fun onQueryTextChange(newText: String): Boolean {
                viewModel.queryText = newText
                return false
            }
        })
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_sort_by_name -> {
                item.isChecked = true
                ServicePreferences.sortBy = ServicePreferences.SORT_BY_NAME
            }

            R.id.menu_sort_by_update_time -> {
                item.isChecked = true
                ServicePreferences.sortBy = ServicePreferences.SORT_BY_UPDATE_TIME
            }

            R.id.menu_rule_count -> {
                val ruleCount = !item.isChecked
                item.isChecked = ruleCount
                ServicePreferences.ruleCount = ruleCount
            }

            R.id.menu_mount_state -> {
                val mountState = !item.isChecked
                item.isChecked = mountState
                ServicePreferences.mountState = mountState
            }

            R.id.menu_hide_system_app -> {
                val isHideSystemApp = !item.isChecked
                item.isChecked = isHideSystemApp
                ServicePreferences.isHideSystemApp = isHideSystemApp
            }

            R.id.menu_hide_disabled_app -> {
                val isHideDisabledApp = !item.isChecked
                item.isChecked = isHideDisabledApp
                ServicePreferences.isHideDisabledApp = isHideDisabledApp
            }

            R.id.menu_hide_no_storage_permissions -> {
                val isHideNoStoragePermissionApp = !item.isChecked
                item.isChecked = isHideNoStoragePermissionApp
                ServicePreferences.isHideNoStoragePermissionApp = isHideNoStoragePermissionApp
            }

            R.id.menu_refresh -> {
                requireView().findViewById<ThemedTabBorderSwipeRefreshLayout>(R.id.list_container)
                    .isRefreshing = true
                viewModel.loadApps()
            }

            R.id.menu_diagnostics_archive -> {
                exportDiagnosticsArchiveAndShare(requireContext())
            }

            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        val appBarLayout = requireActivity().findViewById<AppBarLayout>(R.id.toolbar_container)
        val list = requireView().findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list) ?: return
        appBarLayout.setLiftOnScrollTargetView(list)
    }
}
