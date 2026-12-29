package me.gm.cleaner.client

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.gm.cleaner.R
import me.gm.cleaner.browser.filepicker.FilePickerDialog
import me.gm.cleaner.client.ui.storageredirect.MimeUtils
import me.gm.cleaner.client.ui.storageredirect.MountWizard
import me.gm.cleaner.client.ui.storageredirect.RedirectReachabilityAnalyzer
import me.gm.cleaner.dao.AppLabelCache
import me.gm.cleaner.dao.RootPreferences
import me.gm.cleaner.core.config.ConfiguredPolicyStoreProvider
import me.gm.cleaner.core.config.getPackageSrZipped
import me.gm.cleaner.core.config.replaceRedirectRules
import me.gm.cleaner.databinding.PromptDialogBinding
import me.gm.cleaner.settings.theme.ThemeUtil
import me.gm.cleaner.core.common.RuntimeFileUtils
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.util.getParcelableExtraCompat
import java.io.File
import kotlin.io.path.Path
import kotlin.io.path.pathString

abstract class BasePromptActivity : AppCompatActivity() {
    private lateinit var packageInfo: PackageInfo
    private var submitting = false
    private lateinit var dialog: AlertDialog

    override fun attachBaseContext(newBase: Context) {
        val configuration = newBase.resources.configuration
        configuration.setLocale(RootPreferences.locale)
        AppCompatDelegate.setDefaultNightMode(ThemeUtil.getDarkTheme())
        super.attachBaseContext(newBase.createConfigurationContext(configuration))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.hasExtra(Intent.EXTRA_INTENT)) {
            /** from [ServerBridgeActivity] */
            lifecycleScope.launch {
                if (withTimeoutOrNull(5000) { BehaviorSettings.ready.first { it } } == null) {
                    finish()
                    return@launch
                }
                onReceive(intent.getParcelableExtraCompat(Intent.EXTRA_INTENT)!!)
            }
        }
    }

    private fun createRecommendMountRule(
        packageInfo: PackageInfo, intent: Intent
    ): Pair<String, String> {
        val label = AppLabelCache.getPackageLabel(packageInfo)
        val path = intent.getStringExtra(Intent.EXTRA_STREAM)!!
        val mediaType = MimeUtils.resolveMediaType(MimeUtils.resolveMimeType(File(path)))
        val wizard = MountWizard(packageInfo)
        val recommendMountRule = when (intent.action) {
            NotificationService.ACTION_REDIRECTED_TO_INTERNAL ->
                wizard.getRecommendDirs(mediaType)[0].resolve(label).path to Path(path).parent.pathString

            NotificationService.ACTION_MEDIA_NOT_FOUND -> {
                val standardParents = RuntimeFileUtils.standardDirs
                    .map { RuntimeFileUtils.externalStorageDir.resolve(it) }
                val recommendAccessibleDir = standardParents.firstOrNull {
                    RuntimeFileUtils.startsWith(it, path)
                }?.path ?: Path(path).parent.pathString
                recommendAccessibleDir to recommendAccessibleDir
            }

            else -> throw IllegalArgumentException()
        }

        return recommendMountRule
    }

    fun onReceive(intent: Intent) {
        if (Process.myUid().toUserId() > 0) return
        packageInfo = intent.getParcelableExtraCompat(Intent.EXTRA_PACKAGE_NAME)!!
        if (packageInfo.packageName in BehaviorSettings.state.value.suppressedPromptPackages) {
            finish()
            return
        }
        var recommendMountRule = createRecommendMountRule(packageInfo, intent)

        val binding = PromptDialogBinding.inflate(layoutInflater)
        binding.mountRule.add1.isVisible = false
        binding.mountRule.add2.isVisible = false
        binding.mountRule.text1.text = recommendMountRule.first
        binding.mountRule.text2.text = recommendMountRule.second
        binding.mountRule.frame1.setOnClickListener {
            FilePickerDialog()
                .apply {
                    setPath(recommendMountRule.first)
                    setSelectType(FilePickerDialog.Companion.SelectType.SELECT_FOLDER)
                    addOnPositiveButtonClickListener { dir ->
                        recommendMountRule = dir.toString() to recommendMountRule.second
                        binding.mountRule.text1.text = dir.toString()
                    }
                }
                .show(supportFragmentManager, null)
        }
        binding.mountRule.frame2.setOnClickListener {
            FilePickerDialog()
                .apply {
                    setPath(recommendMountRule.second)
                    setSelectType(FilePickerDialog.Companion.SelectType.SELECT_FOLDER)
                    addOnPositiveButtonClickListener { dir ->
                        recommendMountRule = recommendMountRule.first to dir.toString()
                        binding.mountRule.text2.text = dir.toString()
                    }
                }
                .show(supportFragmentManager, null)
        }
        binding.migrate.isVisible =
            intent.action == NotificationService.ACTION_REDIRECTED_TO_INTERNAL

        val packageName = packageInfo.packageName
        val prompt = intent.getStringExtra(Intent.EXTRA_TITLE)!!
        dialog = MaterialAlertDialogBuilder(this)
            .setMessage(prompt + "\n" + getString(R.string.add_mount_rule_to_fix_prompt))
            .setView(binding.root)
            .setPositiveButton(R.string.yes) { _, _ ->
                if (submitting) return@setPositiveButton
                submitting = true
                val migrate = intent.action == NotificationService.ACTION_REDIRECTED_TO_INTERNAL &&
                    binding.migrate.isVisible && binding.migrate.isChecked
                if (binding.suppressPrompt.isChecked) suppressPrompts(packageName)
                val target = packageInfo
                lifecycleScope.launch {
                    var report: FileMigration.Report? = null
                    var syncFailed = false
                    val error = withContext(Dispatchers.IO) {
                        val names = queryAssociations(target)
                            ?: return@withContext R.string.storage_redirect_associations_unavailable
                        val wizard = MountWizard(target)
                        val store = ConfiguredPolicyStoreProvider.instance
                        val revision = store.readRedirect().revision
                        val answers = wizard.retrodictAnswers(
                            store.getPackageSrZipped(packageName),
                            names.uidPackages,
                        )
                        answers.q2 = true
                        answers.updateMountRules {
                            when (intent.action) {
                                NotificationService.ACTION_REDIRECTED_TO_INTERNAL -> {
                                    add(size - 1, recommendMountRule)
                                }

                                NotificationService.ACTION_MEDIA_NOT_FOUND -> {
                                    add(0, recommendMountRule)
                                }
                            }
                        }
                        val rules = wizard.createRules(answers, names.uidPackages)
                        val current = queryAssociations(target)
                            ?: return@withContext R.string.storage_redirect_associations_unavailable
                        if (current != names) return@withContext R.string.storage_redirect_associations_changed

                        val writeResult = store.updateRedirect(revision) {
                            it.replaceRedirectRules(rules, names.processPackages)
                        }
                        if (!writeResult.success) {
                            Log.e("MC/Policy", "put redirect failed: ${writeResult.error}")
                            return@withContext R.string.storage_redirect_policy_write_failed
                        }
                        try {
                            if (migrate) {
                                val path = requireNotNull(intent.getStringExtra(Intent.EXTRA_STREAM))
                                val mounted = requireNotNull(intent.getStringExtra(Intent.EXTRA_TEXT))
                                val targetPath = RedirectReachabilityAnalyzer.mountedPath(rules, path)
                                val entry = FileMigration.Entry(mounted, targetPath, path)
                                report = FileMigration.run(applicationContext, listOf(entry))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w("MC/Policy", "Migration outcome unknown", e)
                            return@withContext R.string.editor_files_unknown
                        } finally {
                            if (writeResult.changed) {
                                syncFailed = try {
                                    CleanerClient.service?.run {
                                        notifySrChanged()
                                        remount(names.processPackages.toTypedArray())
                                    } == null
                                } catch (_: Exception) {
                                    true
                                }
                            }
                        }
                        null
                    }
                    val message = listOfNotNull(
                        report?.message(this@BasePromptActivity),
                        if (syncFailed) getString(R.string.editor_sync_unknown) else null,
                        error?.let { getString(it) },
                    ).joinToString("\n")
                    if (report != null && !isFinishing) {
                        dialog = MaterialAlertDialogBuilder(this@BasePromptActivity)
                            .setMessage(message)
                            .setPositiveButton(android.R.string.ok, null)
                            .setOnDismissListener { finish() }
                            .show()
                    } else {
                        if (message.isNotEmpty()) Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
            }
            .setNegativeButton(R.string.no) { _, _ ->
                if (binding.suppressPrompt.isChecked) suppressPrompts(packageName)
                finish()
            }
            .setCancelable(false)
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
    }

    private fun suppressPrompts(packageName: String) {
        BehaviorSettings.set(BehaviorSettings.Kind.PROMPT, packageName, true)
    }

    override fun onResume() {
        super.onResume()
        if (submitting) return
        if (!::packageInfo.isInitialized) return
        if (packageInfo.packageName in BehaviorSettings.state.value.suppressedPromptPackages) {
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Dismiss the dialogs to avoid the window is leaked
        if (::dialog.isInitialized) {
            dialog.dismiss()
        }
    }
}
