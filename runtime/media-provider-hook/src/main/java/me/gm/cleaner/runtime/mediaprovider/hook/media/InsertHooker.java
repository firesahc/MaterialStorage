package me.gm.cleaner.runtime.mediaprovider.hook.media;

import me.gm.cleaner.runtime.mediaprovider.hook.bridge.HookDataBusBridge;
import me.gm.cleaner.runtime.mediaprovider.hook.policy.HookPolicyCache;
import me.gm.cleaner.runtime.mediaprovider.hook.policy.NativeHookStatus;

import android.content.ContentValues;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.FileUtils;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.RequiresApi;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

import me.gm.cleaner.core.common.err.ErrorCodes;
import me.gm.cleaner.runtime.mediaprovider.hook.bridge.AbstractGuardedHook;
import org.json.JSONObject;
import me.gm.cleaner.core.storage.redirect.databus.DataBusProtocol;

/**
 * MediaProvider insertFile Hook。
 *
 * <p>在副本中补全未指定的路径，拒绝时不改写宿主参数。
 * 允许时才提交原有列变换与重定向，内部处理异常由 AbstractGuardedHook 隔离。
 */
@RequiresApi(api = Build.VERSION_CODES.Q)
public class InsertHooker extends AbstractGuardedHook {
    private final static String DIRECTORY_THUMBNAILS = ".thumbnails";

    private final static int IMAGES_MEDIA = 1;
    private final static int IMAGES_MEDIA_ID = 2;
    private final static int IMAGES_MEDIA_ID_THUMBNAIL = 3;
    private final static int IMAGES_THUMBNAILS = 4;
    private final static int IMAGES_THUMBNAILS_ID = 5;

    private final static int AUDIO_MEDIA = 100;
    private final static int AUDIO_MEDIA_ID = 101;
    private final static int AUDIO_MEDIA_ID_GENRES = 102;
    private final static int AUDIO_MEDIA_ID_GENRES_ID = 103;
    private final static int AUDIO_GENRES = 106;
    private final static int AUDIO_GENRES_ID = 107;
    private final static int AUDIO_GENRES_ID_MEMBERS = 108;
    private final static int AUDIO_GENRES_ALL_MEMBERS = 109;
    private final static int AUDIO_PLAYLISTS = 110;
    private final static int AUDIO_PLAYLISTS_ID = 111;
    private final static int AUDIO_PLAYLISTS_ID_MEMBERS = 112;
    private final static int AUDIO_PLAYLISTS_ID_MEMBERS_ID = 113;
    private final static int AUDIO_ARTISTS = 114;
    private final static int AUDIO_ARTISTS_ID = 115;
    private final static int AUDIO_ALBUMS = 116;
    private final static int AUDIO_ALBUMS_ID = 117;
    private final static int AUDIO_ARTISTS_ID_ALBUMS = 118;
    private final static int AUDIO_ALBUMART = 119;
    private final static int AUDIO_ALBUMART_ID = 120;
    private final static int AUDIO_ALBUMART_FILE_ID = 121;

    private final static int VIDEO_MEDIA = 200;
    private final static int VIDEO_MEDIA_ID = 201;
    private final static int VIDEO_MEDIA_ID_THUMBNAIL = 202;
    private final static int VIDEO_THUMBNAILS = 203;
    private final static int VIDEO_THUMBNAILS_ID = 204;

    private final static int DOWNLOADS = 800;
    private final static int DOWNLOADS_ID = 801;

    private final MediaProviderHook mHook;
    private final ClassLoader mClassLoader;
    private final MediaProviderHooksService mService;

    private final boolean mCanReject;

    InsertHooker(MediaProviderHook hook, ClassLoader classLoader,
                 MediaProviderHooksService service, Method method) {
        super("InsertHooker", "insertFile", new int[0]);
        mHook = hook;
        mClassLoader = classLoader;
        mService = service;
        mCanReject = MediaInsertPolicy.supports(method);
    }

    private final static Pattern KNOWN_APP_DIR_PATHS = Pattern.compile(
            "(?i)(^/storage/[^/]+/(?:([0-9]+)/)?Android/(?:data|media|obb|sandbox)/)([^/]+)(/.*)?");

    private String extractPathOwnerPackageName(String path) {
        final var m = KNOWN_APP_DIR_PATHS.matcher(path);
        if (m.matches()) {
            return m.group(3);
        }
        return null;
    }

    @Override
    protected void handleBefore(XC_MethodHook.MethodHookParam param) throws Throwable {
        if (mHook.isFuseThread()) {
            Log.d("MC_REDIRECT", "[InsertHooker] Skipping - on FUSE thread");
            return;
        }
        final boolean modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R;
        // 保留旧重定向对 mediaType 和 extras 的参数约束，未知布局不改写。
        final int mediaTypeIndex = modern ? 6 : 4;
        if (param.args.length <= mediaTypeIndex || !(param.args[mediaTypeIndex] instanceof Integer)
                || (modern && param.args[4] != null && !(param.args[4] instanceof Bundle))) {
            return;
        }
        final int match = (int) param.args[modern ? 2 : 1];
        final Uri uri = (Uri) param.args[modern ? 3 : 2];
        final ContentValues values = (ContentValues) param.args[modern ? 5 : 3];
        final boolean predicted = TextUtils.isEmpty(values.getAsString(MediaStore.MediaColumns.DATA));
        final ContentValues working = predicted
                ? ensureUniqueFileColumns(param.thisObject, match, uri, values,
                        values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
                : values;
        final String data = working.getAsString(MediaStore.MediaColumns.DATA);
        final int uid = Binder.getCallingUid();
        final String caller = modern && mCanReject
                ? mHook.externalCallingPackage(param.thisObject, uid) : null;
        if (caller != null) {
            final String target = MediaInsertPolicy.target(data, predicted,
                    values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH),
                    match == IMAGES_MEDIA || match == VIDEO_MEDIA || match == AUDIO_MEDIA);
            if (target != null && mService.isReadOnlyForPackage(caller, target)) {
                Log.i("MC_REDIRECT", "[InsertHooker] denied before insert uid=" + uid);
                param.setResult(null);
                return;
            }
        }

        final String callingPkg = caller != null ? caller : mHook.getCallingPackage(param.thisObject);
        final String localMountedPath = HookPolicyCache.INSTANCE.getMountedPath(callingPkg, data);
        final boolean redirect = localMountedPath != null && !data.equals(localMountedPath) &&
                TextUtils.isEmpty(extractPathOwnerPackageName(localMountedPath));
        if (predicted) {
            // 交由宿主创建目录并最终确定唯一文件名。
            working.remove(MediaStore.MediaColumns.DATA);
            applyColumns(values, working);
        }
        if (redirect) {
            values.put(MediaStore.MediaColumns.DATA, localMountedPath);
            Log.i("MC_REDIRECT", "[InsertHooker] PATH REDIRECTED (local cache): " + data + " -> " + localMountedPath);
            emitRedirectNotice(callingPkg, data, localMountedPath, "INSERT");
        }
    }

    private ContentValues ensureUniqueFileColumns(Object mp, int match, Uri uri,
                                                  ContentValues values, String mimeType) {
        final ContentValues working = new ContentValues(values);
        var defaultPrimary = Environment.DIRECTORY_DOWNLOADS;
        String defaultSecondary = null;
        switch (match) {
            case AUDIO_MEDIA:
            case AUDIO_MEDIA_ID:
                defaultPrimary = Environment.DIRECTORY_MUSIC;
                break;
            case VIDEO_MEDIA:
            case VIDEO_MEDIA_ID:
                defaultPrimary = Environment.DIRECTORY_MOVIES;
                break;
            case IMAGES_MEDIA:
            case IMAGES_MEDIA_ID:
                defaultPrimary = Environment.DIRECTORY_PICTURES;
                break;
            case AUDIO_ALBUMART:
            case AUDIO_ALBUMART_ID:
                defaultPrimary = Environment.DIRECTORY_MUSIC;
                defaultSecondary = DIRECTORY_THUMBNAILS;
                break;
            case VIDEO_THUMBNAILS:
            case VIDEO_THUMBNAILS_ID:
                defaultPrimary = Environment.DIRECTORY_MOVIES;
                defaultSecondary = DIRECTORY_THUMBNAILS;
                break;
            case IMAGES_THUMBNAILS:
            case IMAGES_THUMBNAILS_ID:
                defaultPrimary = Environment.DIRECTORY_PICTURES;
                defaultSecondary = DIRECTORY_THUMBNAILS;
                break;
            case AUDIO_PLAYLISTS:
            case AUDIO_PLAYLISTS_ID:
                defaultPrimary = Environment.DIRECTORY_MUSIC;
                break;
            case DOWNLOADS:
            case DOWNLOADS_ID:
                defaultPrimary = Environment.DIRECTORY_DOWNLOADS;
                break;
        }
        // Give ourselves reasonable defaults when missing
        if (TextUtils.isEmpty(values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))) {
            working.put(MediaStore.MediaColumns.DISPLAY_NAME, String.valueOf(System.currentTimeMillis()));
        }
        // Use default directories when missing
        if (TextUtils.isEmpty(values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))) {
            if (defaultSecondary != null) {
                working.put(MediaStore.MediaColumns.RELATIVE_PATH, defaultPrimary + "/" + defaultSecondary);
            } else {
                working.put(MediaStore.MediaColumns.RELATIVE_PATH, defaultPrimary + "/");
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            final var resolvedVolumeName = (String) XposedHelpers.callMethod(
                    mp, "resolveVolumeName", uri);
            final var volumePath = (File) XposedHelpers.callMethod(
                    mp, "getVolumePath", resolvedVolumeName);

            final var fileUtilsClass = XposedHelpers.findClass(
                    "com.android.providers.media.util.FileUtils", mClassLoader);
            final var isFuseThread = (boolean) XposedHelpers.callMethod(mp, "isFuseThread");
            XposedHelpers.callStaticMethod(fileUtilsClass, "sanitizeValues", working, !isFuseThread);
            XposedHelpers.callStaticMethod(
                    fileUtilsClass, "computeDataFromValues", working, volumePath, isFuseThread);

            var res = new File(working.getAsString(MediaStore.MediaColumns.DATA));
            res = (File) XposedHelpers.callStaticMethod(
                    fileUtilsClass, "buildUniqueFile",
                    res.getParentFile(), mimeType, res.getName());

            working.put(MediaStore.MediaColumns.DATA, res.getAbsolutePath());
        } else {
            final var resolvedVolumeName = (String) XposedHelpers.callMethod(
                    mp, "resolveVolumeName", uri);

            final var relativePath = XposedHelpers.callMethod(
                    mp, "sanitizePath",
                    working.getAsString(MediaStore.MediaColumns.RELATIVE_PATH)
            );
            final var displayName = XposedHelpers.callMethod(
                    mp, "sanitizeDisplayName",
                    working.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
            );

            var res = (File) XposedHelpers.callMethod(
                    mp, "getVolumePath", resolvedVolumeName);
            res = (File) XposedHelpers.callStaticMethod(
                    Environment.class, "buildPath", res, relativePath);
            res = (File) XposedHelpers.callStaticMethod(
                    FileUtils.class, "buildUniqueFile", res, mimeType, displayName);

            working.put(MediaStore.MediaColumns.DATA, res.getAbsolutePath());
        }

        return working;
    }

    private static void applyColumns(ContentValues values, ContentValues working) {
        values.putAll(working);
        for (final String key : new ArrayList<>(values.keySet())) {
            if (!working.containsKey(key)) {
                values.remove(key);
            }
        }
    }

    /**
     * 向 DataBus 写入重定向提示事件。
     * 服务端异步消费，断线补发由桥接层负责。
     */
    private static void emitRedirectNotice(String packageName, String originalPath,
                                           String mountedPath, String type) {
        try {
            final var event = new JSONObject();
            event.put("schemaVersion", 1);
            event.put("timeMillis", System.currentTimeMillis());
            event.put("packageName", packageName);
            event.put("originalPath", originalPath);
            event.put("mountedPath", mountedPath);
            event.put("type", type);
            event.put("reason", "REDIRECTED_TO_INTERNAL");
            HookDataBusBridge.INSTANCE.submitEvent(
                    DataBusProtocol.EVENT_REDIRECT_NOTICE, event.toString());
        } catch (Exception e) {
            Log.e("MC_REDIRECT", "[InsertHooker] DataBus write failed", e);
            recordDataBusWriteFailure("redirect_notice_write", e.getClass().getSimpleName());
        }
    }

    private static void recordDataBusWriteFailure(String stage, String reason) {
        NativeHookStatus.INSTANCE.recordHookError(
                ErrorCodes.HOOK_JAVA_BUS_WRITE_FAILED,
                "stage=" + stage + ", reason=" + reason);
    }
}
