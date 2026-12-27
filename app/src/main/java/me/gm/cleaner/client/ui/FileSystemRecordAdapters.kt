package me.gm.cleaner.client.ui

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.ProgressBar
import androidx.core.os.bundleOf
import androidx.core.text.buildSpannedString
import androidx.core.text.strikeThrough
import androidx.core.view.forEach
import androidx.fragment.app.FragmentActivity
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.BaseKtListAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import me.gm.cleaner.R
import me.gm.cleaner.client.BehaviorSettings
import me.gm.cleaner.client.BehaviorSettings.Kind
import me.gm.cleaner.client.getPathWithEvent
import me.gm.cleaner.databinding.FilesystemRecordItemBinding
import me.gm.cleaner.databinding.LoadingMoreItemBinding
import me.gm.cleaner.util.ClipboardUtils
import me.gm.cleaner.util.FormatUtils
import me.gm.cleaner.util.OpenUtils
import java.io.File

class FileSystemRecordAdapter(private val fragment: FileSystemRecordFragment) :
    BaseKtListAdapter<FileSystemRecordModel, FileSystemRecordAdapter.ViewHolder>(CALLBACK) {
    private val activity: FragmentActivity = fragment.requireActivity()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder = ViewHolder(
        FilesystemRecordItemBinding.inflate(LayoutInflater.from(parent.context))
    )

    @SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val binding = holder.binding
        val model = getItem(position)
        val packageInfo = model.packageInfo
        val icon = packageInfo?.let {
            val resources = binding.root.resources
            AppIconCache.get(it.packageName, it.lastUpdateTime)?.newDrawable(resources)
                ?: run {
                    val loaded = it.applicationInfo?.loadIcon(binding.root.context.packageManager)
                    loaded?.constantState?.let { state ->
                        AppIconCache.put(it.packageName, it.lastUpdateTime, state)
                    }
                    loaded
                }
        }
        binding.icon.setImageDrawable(icon)
        binding.title.text = if (packageInfo != null) {
            model.label
        } else {
            model.event.packageName
        }
        binding.time.text = FormatUtils.formatDateTime(activity, model.event.timeMillis)
        val path = model.event.path
        val pathWithEvent = getPathWithEvent(path, model.event.flags, fragment)
        binding.path.text = if (model.isReadOnlyPath) {
            buildSpannedString { strikeThrough { append(pathWithEvent) } }
        } else {
            pathWithEvent
        }
        var x = Float.NaN
        var y = Float.NaN
        binding.root.setOnTouchListener { _, motionEvent ->
            x = motionEvent.x
            y = motionEvent.y
            false
        }
        binding.root.setOnClickListener {
            it.showContextMenu(x, y)
        }
        binding.root.setOnCreateContextMenuListener { menu, _, _ ->
            activity.menuInflater.inflate(R.menu.filesystem_record_items, menu)
            menu.setHeaderTitle(path.substringAfterLast(File.separator))
            if (packageInfo == null) menu.removeItem(R.id.menu_settings)
            val name = model.event.packageName
            if (!BehaviorSettings.ready.value) {
                menu.findItem(R.id.menu_hide_records).isEnabled = false
                menu.findItem(R.id.menu_stop_recording).isEnabled = false
            }
            val config = BehaviorSettings.state.value
            val stop = name !in config.recordingExcludedPackages
            if (!stop) menu.findItem(R.id.menu_stop_recording).setTitle(R.string.menu_resume_recording)
            menu.forEach {
                it.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        R.id.menu_hide_records -> hideRecords(name)
                        R.id.menu_stop_recording -> {
                            if (stop) {
                                StopRecordingDialog().apply {
                                    arguments = bundleOf("packageName" to name)
                                }.show(fragment.childFragmentManager, null)
                            } else {
                                BehaviorSettings.set(Kind.RECORDING, name, false) {
                                    fragment.view?.let {
                                        Snackbar.make(it, R.string.behavior_saved, Snackbar.LENGTH_LONG).show()
                                    }
                                }
                            }
                            true
                        }
                        else -> onContextItemSelected(item, model)
                    }
                }
            }
        }
    }

    private fun hideRecords(name: String): Boolean {
        if (name in BehaviorSettings.state.value.hiddenRecordPackages) {
            Snackbar.make(fragment.requireView(), R.string.behavior_changed, Snackbar.LENGTH_LONG).show()
            return true
        }
        BehaviorSettings.hideRecords(name) savedHide@{ newlyHidden ->
            val view = fragment.view ?: return@savedHide
            if (!newlyHidden) {
                Snackbar.make(view, R.string.behavior_changed, Snackbar.LENGTH_LONG).show()
                return@savedHide
            }
            val saved = BehaviorSettings.state.value
            Snackbar.make(view, R.string.behavior_hidden_saved, Snackbar.LENGTH_LONG)
                .setAction(R.string.undo) { BehaviorSettings.undoHide(name, saved) }
                .show()
        }
        return true
    }

    private fun onContextItemSelected(item: MenuItem, model: FileSystemRecordModel): Boolean {
        val path = model.event.path
        when (item.itemId) {
            R.id.menu_settings -> {
                if (model.packageInfo == null) {
                    return false
                }
                val navController = fragment.findNavController()
                if (navController.currentDestination?.id == R.id.service_settings_fragment) {
                    val direction = ServiceSettingsFragmentDirections
                        .serviceSettingsToStorageRedirectAction(model.packageInfo)
                    navController.navigate(direction)
                }
            }

            R.id.menu_open -> {
                OpenUtils.open(fragment.requireContext(), path, model.event.flags)
            }

            R.id.menu_copy -> {
                ClipboardUtils.put(activity, path)
                Snackbar.make(
                    fragment.requireView(), fragment.getString(R.string.copied, path),
                    Snackbar.LENGTH_SHORT
                ).show()
            }

            else -> return false
        }
        return true
    }

    class ViewHolder(val binding: FilesystemRecordItemBinding) :
        RecyclerView.ViewHolder(binding.root)

    companion object {
        private val CALLBACK = object : DiffUtil.ItemCallback<FileSystemRecordModel>() {
            override fun areItemsTheSame(
                oldItem: FileSystemRecordModel, newItem: FileSystemRecordModel
            ): Boolean = oldItem.event == newItem.event

            override fun areContentsTheSame(
                oldItem: FileSystemRecordModel, newItem: FileSystemRecordModel
            ): Boolean = oldItem.event == newItem.event
        }
    }
}

class LoadingMoreAdapter : RecyclerView.Adapter<LoadingMoreAdapter.ViewHolder>() {
    private lateinit var progressBar: ProgressBar

    fun setProgress(progress: Int) {
        if (::progressBar.isInitialized) {
            progressBar.isIndeterminate = progress == -1
            progressBar.progress = progress
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder = ViewHolder(
        LoadingMoreItemBinding.inflate(LayoutInflater.from(parent.context))
    )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        progressBar = holder.binding.progress
        setProgress(-1)
    }

    override fun getItemCount(): Int = 1

    class ViewHolder(val binding: LoadingMoreItemBinding) : RecyclerView.ViewHolder(binding.root)
}
