package me.gm.cleaner.runtime.server;

import android.content.IIntentReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.RemoteException;
import android.util.Log;

import api.SystemService;
import me.gm.cleaner.runtime.server.process.PackageInfoMapper;
import me.gm.cleaner.runtime.server.lifecycle.BaseIntentObserver;
import me.gm.cleaner.runtime.server.lifecycle.ObserverManager;

public class PackageReceiver {
    private static final String TAG = "PackageReceiver";
    private final PackageInstallIndex mInstalledPackages = new PackageInstallIndex();
    private final CleanerServer mServer;

    public PackageReceiver(final CleanerServer server) {
        mServer = server;
    }

    public void registerPackageReceiver() {
        final var observer = ObserverManager.INSTANCE.getObserver(BaseIntentObserver.class);
        if (observer == null) {
            return;
        }
        for (final int user : SystemService.getUserIdsNoThrow()) {
            for (final var pi : SystemService.getInstalledPackagesNoThrow(0, user)) {
                if (pi == null || pi.applicationInfo == null) continue;
                final var key = InstalledPackageKey.from(pi.packageName, pi.applicationInfo.uid, user);
                if (key != null) mInstalledPackages.add(key, false);
            }
        }
        final var intentFilter = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        intentFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        intentFilter.addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED);
        intentFilter.addDataScheme("package");
        observer.registerReceiver(
                new IIntentReceiver.Stub() {
                    @Override
                    public void performReceive(final Intent intent, final int resultCode,
                                               final String data, final Bundle extras,
                                               final boolean ordered, final boolean sticky,
                                               final int sendingUser) {
                        try {
                            handlePackage(intent, sendingUser);
                        } finally {
                            if (ordered) {
                                try {
                                    SystemService.finishReceiver(this, resultCode, data,
                                            extras, false, intent.getFlags());
                                } catch (RemoteException e) {
                                    Log.w(TAG, "Failed to finish receiver", e);
                                }
                            }
                        }
                    }
                },
                intentFilter, -1, 0
        );
    }

    private void handlePackage(Intent intent, int sendingUser) {
        final int uid = intent.getIntExtra(Intent.EXTRA_UID, -1);
        final String name = intent.getData() == null ? null : intent.getData().getSchemeSpecificPart();
        // 部分系统更新广播不携带 UID，仍按主用户处理管理端 APK 路径刷新。
        if (Intent.ACTION_PACKAGE_REPLACED.equals(intent.getAction()) &&
                !intent.hasExtra(Intent.EXTRA_UID) && sendingUser == 0 &&
                ServerConstants.APPLICATION_ID.equals(name)) {
            notifyManagerUpdated();
            return;
        }
        final var key = InstalledPackageKey.from(name, uid, sendingUser);
        if (key == null || intent.getAction() == null) {
            Log.w(TAG, "Ignoring package event with inconsistent identity, user=" + sendingUser + " uid=" + uid);
            return;
        }
        // 即使策略未变，安装、更新和卸载也会改变 UID 与进程归属。
        PackageInfoMapper.invalidate();
        final boolean manager = key.getUserId() == 0 && ServerConstants.APPLICATION_ID.equals(name);
        switch (intent.getAction()) {
            case Intent.ACTION_PACKAGE_ADDED:
                if (!mInstalledPackages.add(key, intent.getBooleanExtra(Intent.EXTRA_REPLACING, false))) return;
                final var info = SystemService.getPackageInfoNoThrow(name, 0, key.getUserId());
                if (info == null || !key.getName().equals(info.packageName) ||
                        info.applicationInfo == null || info.applicationInfo.uid != uid || info.firstInstallTime <= 0) {
                    Log.w(TAG, "Skipping template for unconfirmed installation " + key);
                    return;
                }
                mServer.noticeDispatcher.broadcastIntentDelayed(event -> event
                        .setAction(ServerConstants.ACTION_PACKAGE_ADDED)
                        .putExtra(Intent.EXTRA_UID, uid)
                        .putExtra(Intent.EXTRA_PACKAGE_NAME, info));
                break;
            case Intent.ACTION_PACKAGE_REPLACED:
                if (manager) notifyManagerUpdated();
                break;
            case Intent.ACTION_PACKAGE_FULLY_REMOVED:
                mInstalledPackages.remove(key);
                if (manager) mServer.cleanerService.exit();
                break;
        }
    }

    private void notifyManagerUpdated() {
        mServer.noticeDispatcher.broadcastIntentDelayed(event -> event
                .setAction(ServerConstants.ACTION_MY_PACKAGE_REPLACED));
    }
}
