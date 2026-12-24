package me.gm.cleaner.runtime.server;

import static me.gm.cleaner.core.common.AndroidFilesystemConfig.AID_USER_OFFSET;

import android.content.IContentProvider;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;

import java.util.HashSet;
import java.util.Set;

import api.SystemService;
import hidden.HiddenApiBridge;
import hidden.ProcessObserverAdapter;
import hidden.UidObserverAdapter;
import me.gm.cleaner.runtime.server.hookbridge.MediaProviderHookGateway;
import me.gm.cleaner.runtime.server.ktx.IContentProviderKt;

public class BinderSender {
    private static final String TAG = "BinderSender";
    private static final Set<Integer> PID_SET = new HashSet<>();
    private static CleanerService sCleanerService;
    private static android.os.FileObserver rebindObserver;

    // 进程观察回调可能早于 App provider 就绪。由 App 显式请求同一实例回传，
    // 不依赖重复启动服务，也不从控制文件读取任何调用目标。
    private static void watchRebind(final CleanerService service) {
        final String token = System.getenv("MC_SUPERVISOR_TOKEN");
        if (token == null) return;
        final String dir = "/data/user_de/0/" + ServerConstants.APPLICATION_ID + "/files";
        rebindObserver = new android.os.FileObserver(dir, android.os.FileObserver.MOVED_TO) {
            private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
            private final Runnable resend = () -> sendBinderToManger(service, 0);
            @Override public void onEvent(int event, String path) {
                if (!("mc_supervisor.rebind." + token).equals(path)) return;
                handler.removeCallbacks(resend);
                handler.post(resend);
            }
        };
        rebindObserver.startWatching();
    }

    private static class ProcessObserver extends ProcessObserverAdapter {
        @Override
        public void onForegroundActivitiesChanged(final int pid, final int uid, final boolean foregroundActivities) {
            if (!foregroundActivities) {
                return;
            }
            if (PID_SET.add(pid)) {
                onActive(uid, pid);
            }
        }

        @Override
        public void onProcessDied(final int pid, final int uid) {
            PID_SET.remove(pid);
        }

        @Override
        public void onProcessStateChanged(final int pid, final int uid, final int procState) {
            if (PID_SET.add(pid)) {
                onActive(uid, pid);
            }
        }

        // API 35+新增，API 36起system_server实际下发：原生、无需logcat的进程启动信号。
        // processUid即onActive所需的uid；packageUid/packageName/processName暂忽略（保留用于未来精确定位）。
        @Override
        public void onProcessStarted(final int pid, final int processUid, final int packageUid,
                                     final String packageName, final String processName) {
            if (PID_SET.add(pid)) {
                onActive(processUid, pid);
            }
        }
    }

    private static class UidObserver extends UidObserverAdapter {

        @Override
        public void onUidActive(final int uid) {
            onActive(uid);
        }
    }

    private static void onActive(final int uid) {
        onActive(uid, -1);
    }

    private static void onActive(final int uid, final int pid) {
        final var packages = SystemService.getPackagesForUidNoThrow(uid);
        if (packages.isEmpty()) {
            return;
        }

        final var userId = uid / AID_USER_OFFSET;
        for (final var packageName : packages) {
            final var pi = SystemService.getPackageInfoNoThrow(packageName, PackageManager.GET_PERMISSIONS, userId);
            if (pi == null || pi.requestedPermissions == null) {
                continue;
            }

            if (pi.packageName.equals(ServerConstants.APPLICATION_ID)) {
                Log.i("MC_REDIRECT", "[BinderSender] App process active, triggering server reconnection");
                // Trigger CleanerHooksClient to reconnect to the fresh HooksBridgeProvider
                MediaProviderHookGateway.reconnectIfNeeded();
                sendBinderToManger(sCleanerService, userId);
                return;
            }
        }
    }

    public static void register(final CleanerService cleanerService) {
        sCleanerService = cleanerService;
        watchRebind(cleanerService);

        try {
            SystemService.registerProcessObserver(new ProcessObserver());
        } catch (final Throwable tr) {
            Log.w(TAG, "Failed to register process observer", tr);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                SystemService.registerUidObserver(new UidObserver(),
                        HiddenApiBridge.getActivityManager_UID_OBSERVER_ACTIVE(),
                        HiddenApiBridge.getActivityManager_PROCESS_STATE_UNKNOWN(),
                        null);
            } catch (final Throwable tr) {
                Log.w(TAG, "Failed to register uid observer", tr);
            }
        }
    }

    static void putServer(Bundle extra, android.os.IBinder binder) {
        extra.putBinder(ServerConstants.EXTRA_BINDER, binder);
        extra.putString("mc_supervisor", System.getenv("MC_SUPERVISOR_TOKEN"));
        extra.putInt("mc_child", android.os.Process.myPid());
    }

    static void sendBinderToManger(final Binder binder, final int userId) {
        sendBinderToUserApp(binder, ServerConstants.APPLICATION_ID, userId);
    }

    private static void sendBinderToUserApp(final Binder binder, final String packageName, final int userId) {
        final var name = packageName + ".binder";
        IContentProvider provider = null;

        /*
         When we pass IBinder through binder (and really crossed process), the receive side (here is system_server process)
         will always get a new instance of android.os.BinderProxy.

         In the implementation of getContentProviderExternal and removeContentProviderExternal, received
         IBinder is used as the key of a HashMap. But hashCode() is not implemented by BinderProxy, so
         removeContentProviderExternal will never work.

         Luckily, we can pass null. When token is token, count will be used.
         */
        final IBinder token = null;

        try {
            provider = SystemService.getContentProviderExternal(name, userId, token, name);
            if (provider == null) return;

            final var extra = new Bundle(1);
            putServer(extra, binder);

            final var reply = IContentProviderKt.callCompat(provider, null, name, "sendBinder", null, extra);
        } catch (final Throwable tr) {
            Log.w(TAG, "Failed to send binder to user app", tr);
        } finally {
            if (provider != null) {
                try {
                    SystemService.removeContentProviderExternal(name, token);
                } catch (final Throwable tr) {
                    Log.w(TAG, "Failed to remove content provider external", tr);
                }
            }
        }
    }
}
