package me.gm.cleaner.client.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import androidx.navigation.fragment.NavHostFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.R
import me.gm.cleaner.app.BaseActivity
import me.gm.cleaner.client.BehaviorSettings
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.client.NotificationService
import me.gm.cleaner.client.TemplateInstallation
import me.gm.cleaner.databinding.ServiceSettingsActivityBinding
import me.gm.cleaner.starter.BootStartup

class ServiceSettingsActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        BootStartup.onHomeOpened(applicationContext)
        super.onCreate(savedInstanceState)
        val binding = ServiceSettingsActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(BehaviorSettings.ready, BehaviorSettings.state) { ready, config ->
                    ready && config.migrationPending
                }.collect { pending ->
                    if (pending && supportFragmentManager.findFragmentByTag(MIGRATION_TAG) == null) {
                        BehaviorMigrationDialog().show(supportFragmentManager, MIGRATION_TAG)
                    }
                }
            }
        }
        if (intent.action == NotificationService.ACTION_MANAGE_TEMPLATE) openTemplateRules()
    }

    // 启动页可被外部调用。仅用通知中的身份定位，经服务重新取到当前安装包后再导航。
    private fun openTemplateRules() {
        val name = intent.getStringExtra(Intent.EXTRA_PACKAGE_NAME) ?: return
        val uid = intent.getIntExtra(Intent.EXTRA_UID, -1)
        val installed = intent.getLongExtra(NotificationService.EXTRA_INSTALLED_AT, 0L)
        if (!TemplateInstallation(name, uid, installed, 0L).eligible) return
        lifecycleScope.launch {
            val current = withContext(Dispatchers.IO) {
                try {
                    if (!CleanerClient.waitForBinder()) return@withContext null
                    val slice = CleanerClient.service?.getPackagesForUid(uid)
                    slice?.takeIf { it.isComplete }?.list?.singleOrNull {
                        it.packageName == name && it.applicationInfo?.uid == uid &&
                            it.firstInstallTime == installed
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            lifecycle.withResumed {
                intent.action = null
                val nav = (supportFragmentManager.findFragmentById(R.id.nav_host) as? NavHostFragment)
                    ?.navController ?: return@withResumed
                if (nav.currentDestination?.id != R.id.service_settings_fragment) return@withResumed
                if (current == null) {
                    Toast.makeText(this@ServiceSettingsActivity, R.string.template_target_unavailable,
                        Toast.LENGTH_LONG).show()
                    return@withResumed
                }
                nav.navigate(ServiceSettingsFragmentDirections.serviceSettingsToStorageRedirectAction(current))
            }
        }
    }

    private companion object {
        const val MIGRATION_TAG = "behavior-migration"
    }
}
