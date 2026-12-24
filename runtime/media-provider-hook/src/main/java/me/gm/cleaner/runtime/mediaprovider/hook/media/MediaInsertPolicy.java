package me.gm.cleaner.runtime.mediaprovider.hook.media;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

/** 只对已知的 MediaProvider 建项契约提前拒绝。 */
final class MediaInsertPolicy {
    private MediaInsertPolicy() {}

    private static final String[] PARAMETERS = {
            "com.android.providers.media.util.SQLiteQueryBuilder",
            "com.android.providers.media.DatabaseHelper",
            "int", "android.net.Uri", "android.os.Bundle", "android.content.ContentValues", "int"
    };

    static boolean supports(Method method) {
        if (Modifier.isStatic(method.getModifiers()) || !"insertFile".equals(method.getName())) {
            return false;
        }
        final Class<?>[] args = method.getParameterTypes();
        final String[] names = new String[args.length];
        for (int i = 0; i < args.length; i++) names[i] = args[i].getName();
        return knownSignature(method.getReturnType().getName(), names);
    }

    static boolean knownSignature(String result, String[] args) {
        return "android.net.Uri".equals(result) && Arrays.equals(PARAMETERS, args);
    }

    /** 只检查原始路径。预测文件名可能因重名和 pending 状态而改变。 */
    static String target(String data, boolean predicted, String relativePath, boolean stableDefault) {
        if (data == null || !data.startsWith("/storage/") || data.endsWith("/")
                || data.contains("/../") || data.contains("/./")
                || data.endsWith("/..") || data.endsWith("/.")) {
            return null;
        }
        if (!predicted) return data;
        final String parent = data.substring(0, data.lastIndexOf('/'));
        if (!parent.startsWith("/storage/")) return null;
        if (relativePath == null || relativePath.isEmpty()) {
            // 通用文件集合可按 MIME 重新选取默认目录。
            return stableDefault ? parent : null;
        }
        if (relativePath.startsWith("/")) return null;
        final String relative = relativePath.endsWith("/")
                ? relativePath.substring(0, relativePath.length() - 1) : relativePath;
        return parent.endsWith("/" + relative) ? parent : null;
    }
}
