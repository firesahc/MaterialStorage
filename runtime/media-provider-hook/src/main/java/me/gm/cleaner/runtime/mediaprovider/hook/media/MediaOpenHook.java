package me.gm.cleaner.runtime.mediaprovider.hook.media;

import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import me.gm.cleaner.runtime.mediaprovider.hook.bridge.AbstractGuardedHook;

/** 在系统权限检查成功和首次打开底层文件之间追加只读检查。 */
final class MediaOpenHook {
    private static final String TAG = "MC_REDIRECT";
    private static final String OPEN = "openFileAndEnforcePathPermissionsHelper";

    /** 两个入口都通过校验才允许开始注册。 */
    static final class Contract {
        final Method open;
        final Method access;

        Contract(Class<?> provider, int sdk) throws NoSuchMethodException {
            open = sdk == Build.VERSION_CODES.R
                    ? provider.getDeclaredMethod(OPEN, Uri.class, int.class, String.class,
                            CancellationSignal.class)
                    : provider.getDeclaredMethod(OPEN, Uri.class, int.class, String.class,
                            CancellationSignal.class, Bundle.class);
            access = provider.getDeclaredMethod("checkAccess",
                    Uri.class, Bundle.class, File.class, boolean.class);
            if (open.getReturnType() != ParcelFileDescriptor.class || access.getReturnType() != void.class
                    || Modifier.isStatic(open.getModifiers()) || Modifier.isStatic(access.getModifiers())) {
                throw new NoSuchMethodException("unexpected MediaProvider open contract");
            }
        }
    }

    static void install(Class<?> provider, MediaProviderHook hook, MediaProviderHooksService service) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        try {
            final Contract contract = new Contract(provider, Build.VERSION.SDK_INT);
            final MediaOpenScope scope = new MediaOpenScope();
            final var inner = XposedBridge.hookMethod(contract.access, AbstractGuardedHook.afterSuccess(
                    "MediaOpenHook", "checkAccess", param -> {
                        final int uid = Binder.getCallingUid();
                        if (!scope.matches(param.thisObject, param.args[0], uid,
                                Boolean.TRUE.equals(param.args[3]), param.args[1] == Bundle.EMPTY)
                                || hook.isFuseThread()) return;
                        final String pkg = hook.externalCallingPackage(param.thisObject, uid);
                        final File file = (File) param.args[2];
                        if (pkg == null || file == null || !file.isAbsolute()) return;
                        if (service.isReadOnlyForMediaFile(pkg, file.getPath())) {
                            Log.i(TAG, "[MediaOpenHook] denied before file open uid=" + uid);
                            param.setThrowable(new FileNotFoundException("EPERM: denied by read-only rule"));
                        }
                    }));
            try {
                // 此回调只管理栈，不能因业务熔断或宿主异常跳过出栈。
                XposedBridge.hookMethod(contract.open, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        scope.enter(param, param.thisObject, param.args[0], Binder.getCallingUid(),
                                (String) param.args[2]);
                    }

                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        scope.leave(param);
                    }
                });
            } catch (Throwable failure) {
                // 即使卸载失败，没有外层作用域的检查也不会作出拒绝。
                inner.unhook();
                throw failure;
            }
            Log.i(TAG, "[MediaOpenHook] installed " + contract.open);
        } catch (NoSuchMethodException unsupported) {
            Log.w(TAG, "[MediaOpenHook] unsupported contract: " + unsupported.getMessage());
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (Throwable failure) {
            Log.e(TAG, "[MediaOpenHook] installation failed", failure);
        }
    }
}
