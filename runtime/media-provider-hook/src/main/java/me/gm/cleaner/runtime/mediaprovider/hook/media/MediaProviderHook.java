package me.gm.cleaner.runtime.mediaprovider.hook.media;

import me.gm.cleaner.runtime.mediaprovider.hook.fuse.FuseJavaGate;
import me.gm.cleaner.runtime.mediaprovider.hook.policy.HookPolicyCache;
import me.gm.cleaner.runtime.mediaprovider.hook.policy.HookSystemProperties;

import android.os.Binder;
import android.os.Process;
import android.util.Log;

import de.robv.android.xposed.XposedHelpers;

/**
 * MediaProvider Hook 引导装配器。
 *
 * 职责：
 * - 提供共享工具方法（isFuseThread, getCallingPackage）
 * - 装配子组件：MediaDatabaseAdapter + FuseJavaGate
 *
 * 不直接注册任何 Hook——具体 Hook 注册委托给子组件。
 */
public class MediaProviderHook {
    static final int TYPE_CONNECTION = 1;
    static final int TYPE_INSERT = 2;

    private final MediaProviderHooksService mService;
    private final ClassLoader mClassLoader;
    private final Class<?> mMediaProviderClass;
    private final MediaDatabaseAdapter mDatabaseAdapter;
    private final FuseJavaGate mFuseJavaGate;

    public MediaProviderHook(MediaProviderHooksService service,
                             ClassLoader classLoader, Class<?> mediaProviderClass) {
        mService = service;
        mClassLoader = classLoader;
        mMediaProviderClass = mediaProviderClass;

        // 1. 装配数据库适配器（注册 scan + insert Hook）
        mDatabaseAdapter = new MediaDatabaseAdapter(this, mService, mClassLoader, mMediaProviderClass);

        // 2. 判断 FUSE 是否可用。
        // 优先使用 server 端探测并发布到 DataBus 的 PlatformCapabilities 快照；
        // 仅在首轮 DataBus 不可用时回退到系统属性判断，避免构造期误禁用 FUSE Hook。
        final var policyCache = HookPolicyCache.INSTANCE;
        final boolean hasPlatformCapabilities = policyCache.getPlatformCapabilitiesLoaded();
        final boolean isFuseAvailable = hasPlatformCapabilities
                ? policyCache.getFuseAvailableFromCache()
                : isFuseAvailableFallback();
        Log.i("MC_REDIRECT", "[MediaProviderHook] isFuseAvailable=" + isFuseAvailable
                + " source=" + (hasPlatformCapabilities ? "databus" : "fallback")
                + " SDK=" + (hasPlatformCapabilities
                ? policyCache.getSdkVersionIntFromCache()
                : android.os.Build.VERSION.SDK_INT)
                + " persist.sys.fuse=" + HookSystemProperties.get("persist.sys.fuse", "(null)"));

        if (isFuseAvailable) {
            // 3. 注册 query Hook（需 FUSE 可用）
            mDatabaseAdapter.initQueryHookIfFuseAvailable();
            // 4. 装配 FUSE 门（注册所有 FUSE Java 方法 Hook）
            mFuseJavaGate = new FuseJavaGate(this, mService, mClassLoader, mMediaProviderClass);
        } else {
            mFuseJavaGate = null;
        }
    }

    private boolean isFuseAvailableFallback() {
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
                || HookSystemProperties.getBoolean("persist.sys.fuse", false);
    }

    // ── 共享工具方法 ──

    boolean isFuseThread() {
        try {
            final var fuseDaemonCls = XposedHelpers.findClass(
                    "com.android.providers.media.fuse.FuseDaemon", mClassLoader);
            return (boolean) XposedHelpers.callStaticMethod(
                    fuseDaemonCls, "native_is_fuse_thread");
        } catch (final XposedHelpers.ClassNotFoundError e) {
            return false;
        }
    }

    String getCallingPackage(final Object mp) {
        final var threadLocal = (ThreadLocal<?>) XposedHelpers.getObjectField(mp, "mCallingIdentity");
        return (String) XposedHelpers.callMethod(threadLocal.get(), "getPackageName");
    }

    /** 只接受与本次外部 Binder 请求一致、由 MediaProvider 校验的调用包。 */
    String externalCallingPackage(Object mp, int uid) {
        if (uid != Binder.getCallingUid() || uid == Process.myUid()
                || !Process.isApplicationUid(uid)) return null;
        final var local = (ThreadLocal<?>) XposedHelpers.getObjectField(mp, "mCallingIdentity");
        final Object identity = local.get();
        if (identity == null) return null;
        try {
            if (XposedHelpers.getIntField(identity, "uid") != uid) return null;
        } catch (NoSuchFieldError | IllegalAccessError | IllegalArgumentException unsupported) {
            // OEM 调用身份缺少 uid 时，仍允许原有按包名重定向。
            return null;
        }
        final String pkg = (String) XposedHelpers.callMethod(identity, "getPackageName");
        return pkg == null || pkg.isEmpty() ? null : pkg;
    }
}
