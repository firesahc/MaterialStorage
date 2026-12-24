package me.gm.cleaner.runtime.server;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.os.Bundle;
import android.os.RemoteException;

import java.util.Objects;
import java.util.function.Consumer;

import api.SystemService;
import me.gm.cleaner.core.common.RuntimeFileUtils;

/**
 * Control-plane UI notice dispatcher.
 *
 * Server/runtime components report facts as DataBus events or callbacks. This
 * class is the single place that turns those facts into app-facing notices.
 */
public class NoticeDispatcher {
    private final CleanerServer mServer;

    public NoticeDispatcher(final CleanerServer server) {
        mServer = server;
    }

    private Intent buildIntent(final Consumer<Intent> callback) {
        final var extra = new Bundle(1);
        extra.putBinder(ServerConstants.EXTRA_BINDER, mServer.cleanerService);
        @SuppressLint("WrongConstant") final var intent = new Intent()
                .setClassName(mServer, ServerConstants.RECEIVER_ACTIVITY_NAME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                .setPackage(ServerConstants.APPLICATION_ID)
                .putExtra(Intent.EXTRA_RESTRICTIONS_BUNDLE, extra);
        callback.accept(intent);
        Objects.requireNonNull(intent.getAction());
        return intent;
    }

    private void broadcastIntentDelayed(final Consumer<Intent> callback, long delayMillis) {
        final var intent = buildIntent(callback);
        mServer.handler.postDelayed(() -> SystemService.startActivityNoThrow(intent, null, 0),
                delayMillis);
    }

    public void broadcastIntentDelayed(final Consumer<Intent> callback) {
        broadcastIntentDelayed(callback, 2000);
    }

    public void broadcastIntent(final Consumer<Intent> callback) {
        broadcastIntentDelayed(callback, 0);
    }

    // 只有 DataBus 提示走同步受理确认。包已不存在时，接收端无法显示提示，返回 null 表示策略跳过。
    private Integer dispatchNotice(String packageName, Consumer<Intent> callback) throws RemoteException {
        final var info = SystemService.getPackageInfo(packageName, 0, 0);
        if (info == null) return null;
        final var intent = buildIntent(callback);
        intent.putExtra(Intent.EXTRA_PACKAGE_NAME, info);
        return SystemService.startActivityWithResult(intent, null, 0);
    }

    public Integer showRedirectNotice(String packageName, String originalPath,
                                      String mountedPath, String type) throws RemoteException {
        return dispatchNotice(packageName, intent -> {
            intent.setAction(ServerConstants.ACTION_REDIRECTED_TO_INTERNAL);
            intent.putExtra(Intent.EXTRA_TEXT, mountedPath);
            intent.setType("INSERT".equals(type) ? "2" : "0");
            intent.putExtra(Intent.EXTRA_STREAM,
                    RuntimeFileUtils.INSTANCE.getPathAsUser(originalPath, 0));
        });
    }

    public Integer showMediaNotFoundNotice(String packageName, String path,
                                           boolean aggressive) throws RemoteException {
        return dispatchNotice(packageName, intent -> {
            intent.setAction(ServerConstants.ACTION_MEDIA_NOT_FOUND);
            intent.putExtra(Intent.EXTRA_TEXT, path);
            if (aggressive) {
                intent.setType(Intent.EXTRA_SUBJECT);
            }
            intent.putExtra(Intent.EXTRA_STREAM,
                    RuntimeFileUtils.INSTANCE.getPathAsUser(path, 0));
        });
    }
}
