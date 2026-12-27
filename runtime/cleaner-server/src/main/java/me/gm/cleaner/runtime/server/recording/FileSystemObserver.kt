package me.gm.cleaner.runtime.server.recording

import android.annotation.SuppressLint
import android.database.Cursor
import android.util.Log
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.gm.cleaner.core.config.ServicePreferences
import me.gm.cleaner.core.common.RuntimeFileUtils
import me.gm.cleaner.runtime.server.VfsRuntimePolicy
import me.gm.cleaner.runtime.server.record.FileSystemRecord.Companion.create
import me.gm.cleaner.runtime.server.record.FileSystemRecordDao
import me.gm.cleaner.runtime.server.record.FileSystemRecordDatabase
import me.gm.cleaner.model.FileSystemRecordContract
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_DELETE_ALL
import me.gm.cleaner.runtime.server.lifecycle.BaseObserver
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_DELETE_APP_SPECIFIC
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_DISTINCT
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_QUERIED
import me.gm.cleaner.model.FileSystemRecordContract.PRUNE_UNINSTALLED
import me.gm.cleaner.runtime.server.CleanerServer
import java.io.File

class FileSystemObserver(private val server: CleanerServer) : BaseObserver() {
    private val TAG = "FileSystemObserver"
    private val database: FileSystemRecordDatabase
    private val dao: FileSystemRecordDao

    /*  java.lang.SecurityException: Unable to find app for caller android.app.IApplicationThread$Stub$Proxy@4073f87 (pid=20560) when getting content provider settings
        at android.os.Parcel.createExceptionOrNull(Parcel.java:2425)
        at android.os.Parcel.createException(Parcel.java:2409)
        at android.os.Parcel.readException(Parcel.java:2392)
        at android.os.Parcel.readException(Parcel.java:2334)
        at android.app.IActivityManager$Stub$Proxy.getContentProvider(IActivityManager.java:6039)
        at android.app.ActivityThread.acquireProvider(ActivityThread.java:7204)
        at android.app.ContextImpl$ApplicationContentResolver.acquireProvider(ContextImpl.java:3343)
        at android.content.ContentResolver.acquireProvider(ContentResolver.java:2510)
        at android.provider.Settings$ContentProviderHolder.getProvider(Settings.java:2737)
        at android.provider.Settings$NameValueCache.getStringForUser(Settings.java:2910)
        at android.provider.Settings$Global.getStringForUser(Settings.java:15075)
        at android.provider.Settings$Global.getString(Settings.java:15063)
        at android.database.sqlite.SQLiteCompatibilityWalFlags.initIfNeeded(SQLiteCompatibilityWalFlags.java:105)
        at android.database.sqlite.SQLiteCompatibilityWalFlags.isLegacyCompatibilityWalEnabled(SQLiteCompatibilityWalFlags.java:57)
        at android.database.sqlite.SQLiteDatabase.<init>(SQLiteDatabase.java:321)
        at android.database.sqlite.SQLiteDatabase.openDatabase(SQLiteDatabase.java:762)
        at android.database.sqlite.SQLiteDatabase.openDatabase(SQLiteDatabase.java:752)
        at android.database.sqlite.SQLiteOpenHelper.getDatabaseLocked(SQLiteOpenHelper.java:373)
        at android.database.sqlite.SQLiteOpenHelper.getWritableDatabase(SQLiteOpenHelper.java:316)
        at androidx.sqlite.db.framework.FrameworkSQLiteOpenHelper$OpenHelper.getWritableSupportDatabase(FrameworkSQLiteOpenHelper.java:151)
        at androidx.sqlite.db.framework.FrameworkSQLiteOpenHelper.getWritableDatabase(FrameworkSQLiteOpenHelper.java:112)
        at androidx.room.RoomDatabase.inTransaction(RoomDatabase.java:706)
        at androidx.room.RoomDatabase.assertNotSuspendingTransaction(RoomDatabase.java:483)
        at me.gm.cleaner.runtime.server.record.FileSystemRecordDao_Impl.insert(FileSystemRecordDao_Impl.java:66)
        at me.gm.cleaner.runtime.server.recording.FileSystemObserver$1.onEvent(FileSystemObserver.java:32)
        at me.gm.cleaner.server.IFileSystemObserver$Stub.onTransact(IFileSystemObserver.java:67)
        at android.os.Binder.execTransactInternal(Binder.java:1187)
        at android.os.Binder.execTransact(Binder.java:1146)
     */
    @SuppressLint("PrivateApi", "SoonBlockedPrivateApi")
    private fun fixSecurityException() {
        try {
            val cls = Class.forName("android.database.sqlite.SQLiteCompatibilityWalFlags")
            val field = cls.getDeclaredField("sInitialized")
            field.isAccessible = true
            field[null] = true
        } catch (e: ClassNotFoundException) {
            Log.w(TAG, "fixSecurityException: SQLiteCompatibilityWalFlags not found", e)
        } catch (e: NoSuchFieldException) {
            Log.w(TAG, "fixSecurityException: sInitialized field not found", e)
        } catch (e: IllegalAccessException) {
            Log.w(TAG, "fixSecurityException: failed to set sInitialized", e)
        }
    }

    init {
        fixSecurityException()
        val dpsContext = server.createDeviceProtectedStorageContext()
        database = Room
            .databaseBuilder(
                dpsContext,
                FileSystemRecordDatabase::class.java,
                FileSystemRecordContract.DATABASE_NAME
            )
            .addMigrations(MIGRATION_2_3)
            // 已发布旧版的 Room 版本是 2；回退安装旧版时，fallback 会清空记录库而不是崩溃。
            // 记录库是诊断/审计数据，接受该回退边界；规则与设置不在此库。
            .fallbackToDestructiveMigration()
            .build()
        dao = database.fileSystemRecordDao()
    }

    private fun isAppSpecificStorage(packageName: String, path: String): Boolean =
        RuntimeFileUtils.startsWith(
            RuntimeFileUtils.buildExternalStorageAppDataDirs(packageName),
            RuntimeFileUtils.getPathAsUser(path, 0)
        )

    private fun onVerifiedEvent(
        timeMillis: Long, packageName: String, path: String, flags: Int
    ) {
        val isAppSpecificStorage = isAppSpecificStorage(packageName, path)
        recordEvent(timeMillis, packageName, path, flags, isAppSpecificStorage)
    }

    private fun recordEvent(
        timeMillis: Long, packageName: String, path: String, flags: Int,
        isAppSpecificStorage: Boolean
    ) {
        // 与 refreshPolicy 的提交互斥，Binder 回调在锁外执行。
        synchronized(VfsRuntimePolicy) {
            val policy = VfsRuntimePolicy.currentPolicy().behavior
            if (!policy.behaviorTrusted) throw BehaviorUnavailable()
            if (!policy.shouldRecordShared(packageName)) return
            val record = create(timeMillis, packageName, path, flags, isAppSpecificStorage)
            if (policy.upsertRecords) dao.upsert(record) else dao.insert(record)
        }
        server.cleanerService.dispatchFileChange(
            timeMillis, packageName, path, flags, isAppSpecificStorage
        )
    }

    internal class BehaviorUnavailable : IllegalStateException()

    fun onEvent(timeMillis: Long, packageName: String, path: String, flags: Int) {
        val policy = VfsRuntimePolicy.currentPolicy().behavior
        if (!policy.behaviorTrusted) throw BehaviorUnavailable()
        if (!policy.shouldRecordShared(packageName)) return
        val parent = RuntimeFileUtils.externalStorageDirParent
        dispatchSharedEvent(path, { RuntimeFileUtils.childOf(parent, it) }) { verified ->
            onVerifiedEvent(timeMillis, packageName, verified, flags)
        }
    }

    private fun <T> filtered(
        hideSpecific: Boolean, queryText: String?, revision: String?,
        action: (Boolean, List<String>, String, String) -> T,
    ): T {
        val config = ServicePreferences.behaviorStore.read()
        check(revision == null || config.displayRevision == revision) { "Display filter changed" }
        val hidden = config.hiddenRecordPackages
        val overflow = if (hidden.size > 900) hidden.joinToString("\n", "\n", "\n") else ""
        val bound = if (overflow.isEmpty()) hidden.toList() else emptyList()
        return action(hideSpecific, bound, overflow, queryText.orEmpty())
    }

    fun queryAllRecords(hideSpecific: Boolean, queryText: String?, revision: String?): Cursor =
        filtered(hideSpecific, queryText, revision, dao::queryVisible)

    fun pruneFiltered(hideSpecific: Boolean, queryText: String?, revision: String): Int =
        filtered(hideSpecific, queryText, revision, dao::deleteVisible)

    fun queryDistinctRecordsInclude(vararg packageNames: String): Cursor =
        dao.queryInclude(*packageNames)

    fun countRecordsInclude(vararg packageNames: String): Int = dao.countInclude(*packageNames)

    fun databaseCount(): Int = dao.count()

    fun prune(
        method: Long, packageNames: Array<String>?,
        isHideAppSpecificStorage: Boolean, queryText: String?
    ) {
        when (method.toInt()) {
            PRUNE_DELETE_ALL -> database.clearAllTables()
            PRUNE_DELETE_APP_SPECIFIC -> dao.deleteAppSpecificStorageRecords()
            PRUNE_UNINSTALLED -> {
                val cutoff = System.currentTimeMillis()
                withUninstalledPackages(dao.recordedPackages()) { names ->
                    database.runInTransaction {
                        names.chunked(900).forEach { dao.deleteTimeBefore(cutoff, *it.toTypedArray()) }
                    }
                }
            }

            PRUNE_DISTINCT -> dao.distinct()
            PRUNE_QUERIED -> throw IllegalStateException("A confirmed display revision is required")
        }
    }

    public override fun onDestroy() {
        super.onDestroy()
        database.close()
    }

    companion object {
        const val DATABASE_NAME: String = FileSystemRecordContract.DATABASE_NAME

        /**
         * 2 → 3：只增加查询/upsert 所需索引，不改表结构和数据。
         *
         * 索引名必须与 Room 由 @Entity(indices=...) 生成的名称一致，否则迁移后
         * Room 的 schema 校验会失败。
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_FileSystemRecord_time_millis` " +
                        "ON `FileSystemRecord` (`time_millis`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_FileSystemRecord_package_name_path_flags` " +
                        "ON `FileSystemRecord` (`package_name`, `path`, `flags`)"
                )
            }
        }
    }
}

/** 明确不在共享存储内才过滤。路径解析或记录失败必须交给消费者决定重试或隔离。 */
internal inline fun dispatchSharedEvent(
    path: String,
    isShared: (String) -> Boolean,
    record: (String) -> Unit,
) {
    if (isShared(path)) {
        record(path)
        return
    }
    val canonical = File(path).canonicalPath
    if (isShared(canonical)) record(canonical)
}
