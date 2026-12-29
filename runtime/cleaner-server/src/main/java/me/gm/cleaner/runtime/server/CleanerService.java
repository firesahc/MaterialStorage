package me.gm.cleaner.runtime.server;

import static hidden.HiddenApiBridge.PackageInfo_isOverlayPackage;
import android.app.AppOpsManager;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.system.Os;
import android.util.Log;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import api.SystemService;
import hidden.HiddenApiBridge;
import me.gm.cleaner.runtime.server.BuildConfig;
import kotlin.io.path.PathsKt;
import me.gm.cleaner.browser.IRootFileService;
import me.gm.cleaner.browser.IRootWorkerService;
import me.gm.cleaner.core.common.RuntimeFileUtils;
import me.gm.cleaner.model.BulkCursor;
import me.gm.cleaner.model.FileModel;
import me.gm.cleaner.model.FileSystemEvent;
import me.gm.cleaner.model.OrchestratedStatus;
import me.gm.cleaner.model.PackageStatus;
import me.gm.cleaner.model.ParceledListSlice;
import me.gm.cleaner.core.common.nio.RootFileService;
import me.gm.cleaner.core.common.nio.RootWorkerService;
import me.gm.cleaner.server.ICleanerService;
import me.gm.cleaner.server.IFileChangeObserver;
import me.gm.cleaner.runtime.server.hookbridge.MediaProviderHookGateway;
import me.gm.cleaner.runtime.server.process.ActivityManagerLogsObserver;
import me.gm.cleaner.runtime.server.recording.FileSystemObserver;
import me.gm.cleaner.runtime.server.lifecycle.ObserverManager;
import me.gm.cleaner.runtime.server.storage.StorageEventListenerDelegate;
import me.gm.cleaner.runtime.server.storage.StorageMountObserver;

public class CleanerService extends ICleanerService.Stub {
    private static final String TAG = "CleanerService";
    private final CleanerServer mServer;
    private final int mManagerAid;
    private final RemoteCallbackList<IFileChangeObserver> mFileChangeObservers = new RemoteCallbackList<>();
    private final StoragePolicyChangeCoordinator mStoragePolicyChangeCoordinator;

    public CleanerService(final CleanerServer service, final int uid) {
        mServer = service;
        mManagerAid = uid;
        mStoragePolicyChangeCoordinator = new StoragePolicyChangeCoordinator(service);
    }

    private void enforceManager(final Object func) {
        final var callingPid = Binder.getCallingPid();
        final var callingUid = Binder.getCallingUid();
        if (callingPid == Os.getpid() || RuntimeFileUtils.INSTANCE.toAppId(callingUid) == mManagerAid) {
            return;
        }
        throw new SecurityException(String.valueOf(func));
    }

    @Override
    public int getServerVersion() {
        if (RuntimeFileUtils.INSTANCE.toAppId(Binder.getCallingUid()) != mManagerAid) {
            return 0;
        }
        return BuildConfig.VERSION_CODE;
    }

    @Override
    public int getServerException() {
        enforceManager(BuildConfig.DEBUG ? "getServerException" : 1);
        final var observers = ObserverManager.INSTANCE.getObservers();
        if (observers.isEmpty() && !MediaProviderHookGateway.pingBinder()) {
            return 4;
        }
        // 注册表遍历无序，先采集后按优先级返回，启动状态不得遮蔽已确认的观察器故障。
        final var health = new ObserverHealth();
        for (final var observer : observers) {
            if (observer instanceof final ActivityManagerLogsObserver am) {
                // Binder 只读监督结果，查询本身不启动探针、不重启进程。
                health.recoveryRequired = am.requiresServerRecovery();
                health.waitingForStart = !am.hasAmStart();
            } else if (observer instanceof StorageMountObserver) {
                health.storageUnavailable = !StorageEventListenerDelegate.isPrimaryStorageMounted;
            }
        }
        return health.exception();
    }

    static final class ObserverHealth {
        boolean recoveryRequired;
        boolean storageUnavailable;
        boolean waitingForStart;

        int exception() {
            if (recoveryRequired) return 2;
            if (storageUnavailable) return 6;
            if (waitingForStart) return 3;
            return 0;
        }
    }

    @Override
    public int getServerPid() {
        enforceManager(BuildConfig.DEBUG ? "getServerPid" : 2);
        return Process.myPid();
    }

    @Override
    public ParceledListSlice<PackageInfo> getInstalledPackages(final int flags) {
        enforceManager(BuildConfig.DEBUG ? "getInstalledPackages" : 3);
        final var res = new ArrayList<>(SystemService.getInstalledPackagesFromAllUsersNoThrow(flags));
        res.removeIf(pi -> (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0 &&
                PackageInfo_isOverlayPackage(pi));
        return new ParceledListSlice<>(res);
    }

    @Override
    @Nullable
    public ParceledListSlice<PackageInfo> getPackagesForUid(final int uid) {
        enforceManager(BuildConfig.DEBUG ? "getPackagesForUid" : 33);
        if (uid < 0) return null;
        try {
            final String[] names = SystemService.getPackagesForUid(uid);
            if (names == null || names.length == 0) return null;
            final int user = RuntimeFileUtils.INSTANCE.toUserId(uid);
            final var packages = new ArrayList<PackageInfo>(names.length);
            for (final String name : names) {
                if (name == null || name.isEmpty()) return null;
                final var info = SystemService.getPackageInfo(name, 0, user);
                if (info == null || !name.equals(info.packageName) ||
                        info.applicationInfo == null || info.applicationInfo.uid != uid) return null;
                packages.add(info);
            }
            // Reject a package install/uninstall racing the per-package lookups.
            final String[] after = SystemService.getPackagesForUid(uid);
            if (after == null || names.length != after.length) return null;
            java.util.Arrays.sort(names);
            java.util.Arrays.sort(after);
            if (!java.util.Arrays.equals(names, after)) return null;
            return new ParceledListSlice<>(packages);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Unable to resolve UID membership", e);
            return null;
        }
    }

    @Override
    public PackageInfo getPackageInfo(@Nonnull final String packageName, final int flags) {
        enforceManager(BuildConfig.DEBUG ? "getPackageInfo" : 4);
        return SystemService.getPackageInfoNoThrow(packageName, flags, 0);
    }

    private int getOpMode(final ApplicationInfo appInfo, final String permissionName)
            throws RemoteException {
        final var opCode = HiddenApiBridge.permissionToOpCode(permissionName);
        if (opCode < 0) {
            return AppOpsManager.MODE_DEFAULT;
        }
        // minSdk=26 (Android 8.0/O)，getUidOps 在所有支持的设备上始终可用
        final var opToMode = SystemService.getUidOps(appInfo.uid, new int[]{opCode});
        if (opToMode == null) {
            return AppOpsManager.MODE_ERRORED;
        }
        return HiddenApiBridge.mapOpToMode(opToMode).get(0).getSecond();
    }

    @Override
    public int getPackagePermission(final ApplicationInfo appInfo, final String permissionName,
                                    final boolean isRuntime) throws RemoteException {
        enforceManager(BuildConfig.DEBUG ? "getPackagePermission" : 5);
        var runtimeResult = PackageManager.PERMISSION_DENIED;
        if (isRuntime) {
            runtimeResult = SystemService.checkPermission(permissionName, appInfo.uid);
        }
        // 始终检查 AppOps 模式，即使 runtime 权限检查返回 DENIED
        // 因为 setPackagePermission 同时设置了 runtime 权限和 AppOps 模式
        // 在 Android 15+ 上，READ/WRITE_EXTERNAL_STORAGE 已废弃，
        // grantRuntimePermission 可能失败，但 AppOps 仍然有效
        switch (getOpMode(appInfo, permissionName)) {
            case AppOpsManager.MODE_ALLOWED:
                return PackageManager.PERMISSION_GRANTED;
            case AppOpsManager.MODE_IGNORED:
                return AppOpsManager.MODE_IGNORED;
            case AppOpsManager.MODE_DEFAULT:
            case AppOpsManager.MODE_ERRORED:
                if (isRuntime) {
                    return runtimeResult;
                }
            default:
                return PackageManager.PERMISSION_DENIED;
        }
    }

    @Override
    public void setPackagePermission(final ApplicationInfo appInfo, final String permissionName,
                                     final boolean isRuntime, final int userId, final boolean grant)
            throws RemoteException {
        enforceManager(BuildConfig.DEBUG ? "setPackagePermission" : 6);
        if (isRuntime) {
            try {
                if (grant) {
                    SystemService.grantRuntimePermission(appInfo.packageName, permissionName, userId);
                } else {
                    SystemService.revokeRuntimePermission(appInfo.packageName, permissionName, userId);
                }
            } catch (NoSuchMethodError e) {
                // Android 15+ 上 IPermissionManager 接口方法签名可能已变更
                // 跳过 runtime 权限操作，仅设置 AppOps 模式
                Log.w(TAG, "setPackagePermission: runtime permission API not available, " +
                        "falling back to AppOps only", e);
            }
        }
        final var opCode = HiddenApiBridge.permissionToOpCode(permissionName);
        if (opCode >= 0) {
            final var mode = grant ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_IGNORED;
            SystemService.setUidMode(opCode, appInfo.uid, mode);
        } else {
            Log.w(TAG, "setPackagePermission: no AppOps mapping for " + permissionName);
        }
    }

    @Override
    public boolean isFuseBpfEnabled() {
        enforceManager(BuildConfig.DEBUG ? "isFuseBpfEnabled" : 7);
        return mServer.vfsLayerController.isFuseBpfEnabled();
    }

    @Override
    public PackageStatus getPackageStatus(@Nonnull final String packageName, final int flags) {
        enforceManager(BuildConfig.DEBUG ? "getPackageStatus" : 8);
        return mServer.vfsLayerController.getPackageStatus(packageName, flags);
    }

    @Override
    public Map<String, PackageStatus> getSrPackagesStatus(final int flags) {
        enforceManager(BuildConfig.DEBUG ? "getSrPackagesStatus" : 9);
        return mServer.vfsLayerController.getSrPackagesStatus(flags);
    }

    @Override
    public List<String> getMountedDirs() {
        enforceManager(BuildConfig.DEBUG ? "getMountedDirs" : 10);
        return mServer.vfsLayerController.getMountedDirs();
    }

    @Override
    public void notifyPreferencesChanged() {
        enforceManager(BuildConfig.DEBUG ? "notifyPreferencesChanged" : 12);
        mStoragePolicyChangeCoordinator.onPreferencesChanged();
    }

    @Override
    public void notifySrChanged() {
        enforceManager(BuildConfig.DEBUG ? "notifySrChanged" : 13);
        mStoragePolicyChangeCoordinator.onStorageRedirectChanged();
    }

    @Override
    public void notifyReadOnlyChanged() {
        enforceManager(BuildConfig.DEBUG ? "notifyReadOnlyChanged" : 14);
        mStoragePolicyChangeCoordinator.onReadOnlyChanged();
    }

    @Override
    public void remount(@Nonnull final String[] packageNames) {
        enforceManager(BuildConfig.DEBUG ? "remount" : 15);
        mServer.vfsLayerController.remount(packageNames);
    }

    @Override
    public void registerFileChangeObserver(final IFileChangeObserver observer) {
        enforceManager(BuildConfig.DEBUG ? "registerFileChangeObserver" : 16);
        mFileChangeObservers.register(observer);
    }

    @Override
    public void unregisterFileChangeObserver(final IFileChangeObserver observer) {
        enforceManager(BuildConfig.DEBUG ? "unregisterFileChangeObserver" : 17);
        mFileChangeObservers.unregister(observer);
    }

    public synchronized void dispatchFileChange(
            final long timeMillis, final String packageName, final String path, final int flags,
            final boolean isAppSpecificStorage) {
        int i = mFileChangeObservers.beginBroadcast();
        while (i > 0) {
            i--;
            final var observer = mFileChangeObservers.getBroadcastItem(i);
            if (observer != null) {
                try {
                    observer.onEvent(timeMillis, packageName, path, flags, isAppSpecificStorage);
                } catch (final RemoteException ignored) {
                }
            }
        }
        mFileChangeObservers.finishBroadcast();
    }

    @Override
    public void pruneRecords(final long method, @Nullable final String[] packageNames,
                             final boolean isHideAppSpecificStorage, @Nullable final String queryText) {
        enforceManager(BuildConfig.DEBUG ? "pruneRecords" : 18);
        final var observer = ObserverManager.INSTANCE.getObserver(FileSystemObserver.class);
        if (observer == null) throw new IllegalStateException("Recording unavailable");
        observer.prune(method, packageNames, isHideAppSpecificStorage, queryText);
    }

    @Override
    public BulkCursor<FileSystemEvent> queryAllRecords(final boolean isHideAppSpecificStorage,
                                                       @Nullable final String queryText) {
        enforceManager(BuildConfig.DEBUG ? "queryAllRecords" : 19);
        return openRecords(isHideAppSpecificStorage, queryText, null);
    }

    @Override
    public BulkCursor<FileSystemEvent> queryFilteredRecords(boolean hideSpecific, String queryText,
                                                             String displayRevision) {
        enforceManager(BuildConfig.DEBUG ? "queryFilteredRecords" : 34);
        return openRecords(hideSpecific, queryText, java.util.Objects.requireNonNull(displayRevision));
    }

    @Override
    public int pruneFilteredRecords(boolean hideSpecific, String queryText, String displayRevision) {
        enforceManager(BuildConfig.DEBUG ? "pruneFilteredRecords" : 35);
        final var observer = ObserverManager.INSTANCE.getObserver(FileSystemObserver.class);
        if (observer == null) throw new IllegalStateException("Recording unavailable");
        return observer.pruneFiltered(hideSpecific, queryText, java.util.Objects.requireNonNull(displayRevision));
    }

    @Override
    public int applyBehaviorSettings(String revision) {
        enforceManager(BuildConfig.DEBUG ? "applyBehaviorSettings" : 36);
        return mStoragePolicyChangeCoordinator.applyBehaviorSettings(revision);
    }

    @Override
    public boolean confirmUninstalledPackages(String[] names) {
        enforceManager(BuildConfig.DEBUG ? "confirmUninstalledPackages" : 37);
        return me.gm.cleaner.runtime.server.recording.UninstalledRecordPrunerKt.confirmUninstalled(names);
    }

    @Override
    public void pruneUninstalledRecords() {
        enforceManager(BuildConfig.DEBUG ? "pruneUninstalledRecords" : 38);
        pruneRecords(me.gm.cleaner.model.FileSystemRecordContract.PRUNE_UNINSTALLED, null, false, null);
    }

    private BulkCursor<FileSystemEvent> openRecords(boolean isHideAppSpecificStorage,
                                                   String queryText, String displayRevision) {
        final var observer = ObserverManager.INSTANCE.getObserver(FileSystemObserver.class);
        if (observer == null) throw new IllegalStateException("Recording unavailable");
        return new BulkCursor<>(
                observer.queryAllRecords(isHideAppSpecificStorage, queryText, displayRevision),
                cursor -> new FileSystemEvent(
                        cursor.getLong(1),
                        cursor.getString(2),
                        cursor.getString(3),
                        cursor.getInt(4)
                )
        );
    }

    @Override
    public ParceledListSlice<FileSystemEvent> queryDistinctRecordsInclude(
            @Nonnull final String[] packageNames) {
        enforceManager(BuildConfig.DEBUG ? "queryDistinctRecordsInclude" : 20);
        final var observer = ObserverManager.INSTANCE.getObserver(FileSystemObserver.class);
        if (observer == null) {
            return new ParceledListSlice<>(Collections.emptyList());
        }
        final var cursor = observer.queryDistinctRecordsInclude(packageNames);
        final var res = new ArrayList<FileSystemEvent>(cursor.getCount());
        while (cursor.moveToNext()) {
            res.add(new FileSystemEvent(
                    0,
                    cursor.getString(0),
                    cursor.getString(1),
                    cursor.getInt(2)
            ));
        }
        cursor.close();
        return new ParceledListSlice<>(res);
    }

    @Override
    public int countRecordsInclude(@Nonnull final String[] packageNames) {
        enforceManager(BuildConfig.DEBUG ? "countRecordsInclude" : 21);
        final var observer = ObserverManager.INSTANCE.getObserver(FileSystemObserver.class);
        if (observer == null) {
            return 0;
        }
        return observer.countRecordsInclude(packageNames);
    }

    @Override
    public int databaseCount() {
        enforceManager(BuildConfig.DEBUG ? "databaseSize" : 22);
        final var observer = ObserverManager.INSTANCE.getObserver(FileSystemObserver.class);
        if (observer == null) {
            return 0;
        }
        return observer.databaseCount();
    }

    @Override
    public IRootFileService newRootFileService() {
        enforceManager(BuildConfig.DEBUG ? "newRootFileService" : 23);
        return new RootFileService(mManagerAid);
    }

    @Override
    public IRootWorkerService newRootWorkerService() {
        enforceManager(BuildConfig.DEBUG ? "newRootWorkerService" : 24);
        return new RootWorkerService(mManagerAid);
    }

    @Override
    public FileModel createFileModel(@Nonnull final String path) {
        enforceManager(BuildConfig.DEBUG ? "createFileModel" : 25);
        return new FileModel(Paths.get(path));
    }

    @Override
    public ParceledListSlice<FileModel> listFiles(@Nonnull final String path) {
        enforceManager(BuildConfig.DEBUG ? "listFiles" : 26);
        try {
            return new ParceledListSlice<>(
                    PathsKt.listDirectoryEntries(Paths.get(path), "*").stream()
                            .map(FileModel::new)
                            .collect(Collectors.toList())
            );
        } catch (final Exception e) {
            return new ParceledListSlice<>(Collections.emptyList());
        }
    }

    @Override
    public int migrate(String from, String alternate, String target, boolean copy) {
        enforceManager(BuildConfig.DEBUG ? "migrate" : 39);
        return RuntimeFileUtils.INSTANCE.migrate(from, alternate, target, copy);
    }

    @Override
    public boolean move(String from, String to) {
        enforceManager(BuildConfig.DEBUG ? "move" : 27);
        final var srcPath = Paths.get(from);
        final var dstPath = Paths.get(to);
        return RuntimeFileUtils.INSTANCE.move(srcPath, dstPath);
    }

    @Override
    public boolean copy(final String from, final String to) {
        enforceManager(BuildConfig.DEBUG ? "copy" : 28);
        final var srcPath = Paths.get(from);
        final var dstPath = Paths.get(to);
        return RuntimeFileUtils.INSTANCE.copy(srcPath, dstPath);
    }

    @Override
    public void exit() {
        enforceManager(BuildConfig.DEBUG ? "exit" : 29);
        mServer.onDestroy();
        System.exit(0);
    }

    @Override
    public OrchestratedStatus getOrchestratedStatus() {
        enforceManager(BuildConfig.DEBUG ? "getOrchestratedStatus" : 30);
        return mServer.layerOrchestrator.collectStatusForIpc();
    }

    @Override
    public ParcelFileDescriptor openDiagnosticsArchive() throws RemoteException {
        enforceManager(BuildConfig.DEBUG ? "openDiagnosticsArchive" : 31);
        try {
            return DiagnosticArchive.INSTANCE.open(mServer);
        } catch (final Exception e) {
            final var remoteException = new RemoteException("openDiagnosticsArchive failed: " +
                    e.getMessage());
            remoteException.initCause(e);
            throw remoteException;
        }
    }

    @Override
    public Bundle getLogDirStats() {
        enforceManager(BuildConfig.DEBUG ? "getLogDirStats" : 32);
        return mServer.mAutoLogging.getLogDirStats();
    }
}
