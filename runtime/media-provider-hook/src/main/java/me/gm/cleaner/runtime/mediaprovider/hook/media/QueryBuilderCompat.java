package me.gm.cleaner.runtime.mediaprovider.hook.media;

import android.net.Uri;
import android.os.Bundle;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Optional;
import java.util.function.Consumer;

/** MediaProvider 可独立于系统更新，按声明匹配普通查询入口。 */
final class QueryBuilderCompat {
    private QueryBuilderCompat() {}

    static Method resolve(Class<?> provider) {
        for (boolean extended : new boolean[]{true, false}) {
            for (Class<?> c = provider; c != null; c = c.getSuperclass()) {
                try {
                    Method method = extended
                            ? c.getDeclaredMethod("getQueryBuilder", int.class, int.class,
                                    Uri.class, Bundle.class, Consumer.class, Optional.class)
                            : c.getDeclaredMethod("getQueryBuilder", int.class, int.class,
                                    Uri.class, Bundle.class, Consumer.class);
                    if (Modifier.isStatic(method.getModifiers()) || method.getReturnType().isPrimitive()) {
                        continue;
                    }
                    method.setAccessible(true);
                    return method;
                } catch (NoSuchMethodException | SecurityException ignored) {
                    // 继续匹配父类或旧签名。
                }
            }
        }
        return null;
    }

    static Object invoke(Method method, Object target, int type, int table, Uri uri,
                         Bundle args, Consumer<String> consumer) throws Throwable {
        try {
            if (method.getParameterCount() == 6) {
                return method.invoke(target, type, table, uri, args, consumer, Optional.empty());
            }
            return method.invoke(target, type, table, uri, args, consumer);
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }
}
