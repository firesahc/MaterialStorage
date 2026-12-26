package me.gm.cleaner.runtime.server.process;

import static me.gm.cleaner.core.common.AndroidFilesystemConfig.AID_APP_START;

import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.Log;
import android.util.SparseArray;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import api.SystemService;
import me.gm.cleaner.core.common.AndroidFilesystemConfig;
import me.gm.cleaner.core.common.RuntimeFileUtils;
import me.gm.cleaner.runtime.server.VfsRuntimePolicy;

public class PackageInfoMapper {
    private static final String TAG = "PackageInfoMapper";

    private static final PolicyMappingCache<Maps> CACHE = new PolicyMappingCache<>(
            VfsRuntimePolicy.INSTANCE::currentPolicy,
            policy -> buildMaps(policy.getStorage().getRedirectRules().keySet()));

    private record Maps(
            SparseArray<String> redirected,
            SparseArray<String> ordinary,
            SparseArray<Map<String, String>> sharedProcesses,
            Map<String, String> systemRedirected,
            Map<String, String> systemOrdinary,
            Map<String, Integer> principalUids,
            boolean trusted) {
        String lookup(int uid, String processName, boolean includeOrdinary) {
            if (RuntimeFileUtils.INSTANCE.toAppId(uid) < AID_APP_START) {
                final var name = systemRedirected.get(processName);
                return name == null && includeOrdinary ? systemOrdinary.get(processName) : name;
            }
            final var shared = sharedProcesses.get(uid);
            if (shared != null) return shared.get(processName);
            final var name = redirected.get(uid);
            return name == null && includeOrdinary ? ordinary.get(uid) : name;
        }
    }

    public static void invalidate() {
        CACHE.invalidate();
    }

    private static Maps buildMaps(Set<String> srPackages) {
        final long start = SystemClock.elapsedRealtime();
        int componentQueries = 0;
        // 全部先建在局部变量上，填充完成后一次性发布。
        final var uidToSrPackageNames = new SparseArray<String>();
        final var uidToPackageNames = new SparseArray<String>();
        final var sharedUserIdEnabledUidToProcessNamesToPackageName =
                new SparseArray<Map<String, String>>();
        final var processNameToSystemSrPackageNames = new ArrayMap<String, String>();
        final var processNameToSystemPackageNames = new ArrayMap<String, String>();
        final var logFormatAppPrincipalNamesToUid = new ArrayMap<String, Integer>();

        // 第一遍（尽力而为）：全量枚举已安装包。
        // 这一遍只服务于重定向全量包与系统应用 processName 反查，
        // 对存储重定向本身并非必需，真正必需的是第二遍。
        // fullOk 仅在无异常且至少拿到一个包时成立：在真机上包列表永不为空，
        // 全空即全量接口静默退化的失败信号，不能仅凭无异常就采信。
        boolean fullOk = true;
        int installedTotal = 0;
        try {
            for (final var userId : SystemService.getUserIdsNoThrow()) {
                final var installed = SystemService.getInstalledPackagesNoThrow(0, userId);
                if (installed == null) {
                    continue;
                }
                installedTotal += installed.size();
                for (final var pi : installed) {
                    componentQueries += putMappings(pi, userId, srPackages, uidToSrPackageNames, uidToPackageNames,
                            sharedUserIdEnabledUidToProcessNamesToPackageName,
                            processNameToSystemSrPackageNames, processNameToSystemPackageNames,
                            logFormatAppPrincipalNamesToUid);
                }
            }
        } catch (final Throwable t) {
            Log.w(TAG, "full package enumeration failed, relying on targeted pass", t);
            fullOk = false;
        }
        if (installedTotal == 0) {
            fullOk = false;
        }

        // 第二遍（权威）：只针对已配置重定向的包，逐包取包信息补齐。
        // 起因是全量枚举在部分系统上会静默退化为空列表（不是抛异常），
        // 一旦如此，上面那一遍什么都建不出来，getUid 会全部返回 -1，
        // 观察器在 uid 为 -1 时走进系统应用分支拿到空包名，于是静默丢弃：
        // 不报错、不挂载、不留任何日志。
        // 逐包取包信息不经过全量枚举接口，因此不受该退化影响；
        // 且数量等于已配置包数（通常个位数），比重建全量表便宜得多。
        // targetedOk 要求每个已配置包在每个用户上都拿到非空结果：
        // 缺席包保持 NOTREADY 保守回退，宁可降级也不伪装可信。
        boolean targetedOk = true;
        try {
            for (final var userId : SystemService.getUserIdsNoThrow()) {
                for (final var packageName : srPackages) {
                    final var pi = SystemService.getPackageInfoNoThrow(packageName, 0, userId);
                    if (pi == null) {
                        targetedOk = false;
                    } else {
                        componentQueries += putMappings(pi, userId, srPackages, uidToSrPackageNames, uidToPackageNames,
                                sharedUserIdEnabledUidToProcessNamesToPackageName,
                                processNameToSystemSrPackageNames, processNameToSystemPackageNames,
                                logFormatAppPrincipalNamesToUid);
                    }
                }
            }
        } catch (final Throwable t) {
            Log.w(TAG, "targeted package enumeration failed", t);
            targetedOk = false;
        }
        if (srPackages.isEmpty()) {
            targetedOk = false;
        }

        Log.i(TAG, "package maps built: elapsedMs=" + (SystemClock.elapsedRealtime() - start)
                + " installed=" + installedTotal + " componentQueries=" + componentQueries
                + " sr=" + srPackages.size()
                + " srUids=" + uidToSrPackageNames.size()
                + " principalNames=" + logFormatAppPrincipalNamesToUid.size());
        return new Maps(uidToSrPackageNames, uidToPackageNames,
                sharedUserIdEnabledUidToProcessNamesToPackageName,
                processNameToSystemSrPackageNames, processNameToSystemPackageNames,
                logFormatAppPrincipalNamesToUid, fullOk || targetedOk);
    }

    enum Mapping { UID, SHARED_PROCESS, SYSTEM_PROCESS, SKIP }

    // 只有以进程名建索引的包才需要额外跨进程读取全部组件。
    static Mapping mappingFor(int uid, String sharedUserId, boolean redirected) {
        if (uid < 0) return Mapping.SKIP;
        if (RuntimeFileUtils.INSTANCE.toAppId(uid) < AID_APP_START) return Mapping.SYSTEM_PROCESS;
        if (sharedUserId == null || sharedUserId.isEmpty()) return Mapping.UID;
        return redirected ? Mapping.SHARED_PROCESS : Mapping.SKIP;
    }

    /**
     * 单个包的映射登记。第一遍与第二遍共用（含 sharedUserId 分支与重定向判定优先级），
     * 只是把包信息换成入参传入。
     */
    private static int putMappings(
            final PackageInfo pi,
            final int userId,
            final Set<String> srPackages,
            final SparseArray<String> uidToSrPackageNames,
            final SparseArray<String> uidToPackageNames,
            final SparseArray<Map<String, String>> sharedUserIdEnabledUidToProcessNamesToPackageName,
            final Map<String, String> processNameToSystemSrPackageNames,
            final Map<String, String> processNameToSystemPackageNames,
            final Map<String, Integer> logFormatAppPrincipalNamesToUid) {
        // 单个包信息异常不得中断整张映射表的构建。
        if (pi == null || pi.applicationInfo == null) {
            return 0;
        }
        final var uid = pi.applicationInfo.uid;
        final var packageName = pi.packageName;
        final var sr = srPackages.contains(packageName);
        final var mapping = mappingFor(uid, pi.sharedUserId, sr);
        if (mapping == Mapping.SKIP) return 0;
        if (mapping == Mapping.UID) {
            (sr ? uidToSrPackageNames : uidToPackageNames).put(uid, packageName);
        } else {
            final var processNames = getProcessNames(packageName, userId);
            if (mapping == Mapping.SHARED_PROCESS) {
                var byProcess = sharedUserIdEnabledUidToProcessNamesToPackageName.get(uid);
                if (byProcess == null) {
                    byProcess = new ArrayMap<>(processNames.size());
                    sharedUserIdEnabledUidToProcessNamesToPackageName.put(uid, byProcess);
                }
                for (final var processName : processNames) {
                    byProcess.put(processName, packageName);
                }
            } else {
                final var byProcess = sr ? processNameToSystemSrPackageNames
                        : processNameToSystemPackageNames;
                processNames.forEach(processName -> byProcess.put(processName, packageName));
            }
        }
        // 主体名格式如 u0a123，统一去掉下划线后再建索引，保证查表口径一致。
        if (sr) {
            final var logFormatAppPrincipalName = AndroidFilesystemConfig
                    .getAppPrincipalName(uid)
                    .replace("_", "");
            logFormatAppPrincipalNamesToUid.put(logFormatAppPrincipalName, uid);
        }
        return mapping == Mapping.UID ? 0 : 1;
    }

    /**
     * 映射表是否已就绪。调用侧在做归属判定前必须先问这一句。
     * 语义：ready = published && trusted。published 指表对象已发布；
     * trusted 指全量成功或每个已配置包都拿到明确结果，空表发布后仍为 NOTREADY。
     * 必要性：映射不可用时 getSrPackageName 对所有 uid 都返回空，
     * 若直接拿它当判据，会把全部进程都判成非目标，
     * 表现为所有包显示未挂载，又一次静默降级。
     * 所以调用侧必须能区分映射说不属于与映射压根不可信。
     */
    public static boolean isMappingReady() {
        return CACHE.current().trusted;
    }

    public static String getSrPackageName(int uid, String processName) {
        if (uid < 0) return null;
        return CACHE.current().lookup(uid, processName, false);
    }

    // 主体名（去掉下划线归一化后）到 uid 再到重定向包名的映射：失败返回 -1，绝不抛异常。
    public static int getUid(String logFormatAppPrincipalName) {
        if (logFormatAppPrincipalName != null && TextUtils.isDigitsOnly(logFormatAppPrincipalName)) {
            try {
                return Integer.parseInt(logFormatAppPrincipalName);
            } catch (final NumberFormatException e) {
                return -1;
            }
        }
        final var maps = CACHE.current();
        if (logFormatAppPrincipalName != null) {
            final var uid = maps.principalUids.get(logFormatAppPrincipalName);
            if (uid != null) {
                return uid;
            }
        }
        // 映射表未收录时的兜底：建表时目标包尚未配置，或全量枚举退化为空。
        // 直接返回 -1 会让观察器静默丢弃该进程启动事件，所以尽力按算术还原，
        // 再用重定向包映射表复核身份，避免把非重定向包误判成挂载目标。
        final var uid = parseUidFromAppPrincipalName(logFormatAppPrincipalName);
        if (uid < 0) {
            return -1;
        }
        return maps.redirected.get(uid) != null ? uid : -1;
    }

    /**
     * 从主体名反推 uid，只接受 u用户号a应用号这一种形态。
     * 解析后会回环重编一次，只有能还原出同一个主名才接受；
     * 回环校验天然排除隔离进程、共享组与各类派生主体名，
     * 因此不会因解析过宽而把普通进程误认成重定向目标。
     */
    private static int parseUidFromAppPrincipalName(final String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return -1;
        }
        final var name = rawName.replace("_", "");
        if (name.length() < 3 || name.charAt(0) != 'u') {
            return -1;
        }
        final var indexOfA = name.indexOf('a', 1);
        if (indexOfA <= 1) {
            return -1;
        }
        final var userPart = name.substring(1, indexOfA);
        final var appPart = name.substring(indexOfA + 1);
        if (!TextUtils.isDigitsOnly(userPart) || !TextUtils.isDigitsOnly(appPart)) {
            return -1;
        }
        final long userId;
        final long appId;
        try {
            userId = Long.parseLong(userPart);
            appId = Long.parseLong(appPart);
        } catch (final NumberFormatException e) {
            return -1;
        }
        final long uid = userId * AndroidFilesystemConfig.AID_USER_OFFSET
                + appId + AndroidFilesystemConfig.AID_APP_START;
        if (uid <= 0 || uid > Integer.MAX_VALUE) {
            return -1;
        }
        final var resolved = (int) uid;
        if (!AndroidFilesystemConfig.getAppPrincipalName(resolved).replace("_", "").equals(name)) {
            return -1;
        }
        return resolved;
    }

    // getPackageStatus()、remountAll() 使用：进程号加读到的 uid 再到包名。
    public static String getPackageName(int uid, String processName) {
        if (uid < 0) return null;
        return CACHE.current().lookup(uid, processName, true);
    }

    // 直接核验当前用户的包声明，不使用按进程名反查的全局缓存。
    static Boolean declaresProcess(String packageName, int userId, int uid, String processName) {
        final var app = SystemService.getApplicationInfoNoThrow(packageName, 0, userId);
        if (app == null) return null;
        if (app.uid != uid || !packageName.equals(app.packageName)) return false;
        if (processName.equals(app.processName)) return true;
        final var pi = packageWithComponents(packageName, userId);
        if (pi == null || pi.applicationInfo == null) return null;
        return pi.applicationInfo.uid == uid && packageName.equals(pi.packageName)
                && componentProcessNames(pi).contains(processName);
    }

    private static PackageInfo packageWithComponents(String packageName, int userId) {
        return SystemService.getPackageInfoNoThrow(packageName,
                PackageManager.GET_ACTIVITIES |
                        PackageManager.GET_RECEIVERS |
                        PackageManager.GET_SERVICES |
                        PackageManager.GET_PROVIDERS, userId);
    }

    private static List<String> getProcessNames(String packageName, int userId) {
        return componentProcessNames(packageWithComponents(packageName, userId));
    }

    private static List<String> componentProcessNames(PackageInfo pi) {
        final var processNames = new ArrayList<String>();
        if (pi != null) {
            for (final var components : new ComponentInfo[][]{
                    pi.activities, pi.receivers, pi.services, pi.providers}) {
                if (components != null) {
                    for (final var component : components) {
                        processNames.add(component.processName);
                    }
                }
            }
        }
        return processNames;
    }
}
