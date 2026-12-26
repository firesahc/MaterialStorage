package me.gm.cleaner.runtime.server.process;

import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import me.gm.cleaner.core.common.RuntimeFileUtils;
import me.gm.cleaner.runtime.server.CleanerServer;
import me.gm.cleaner.runtime.server.ServerConstants;
import me.gm.cleaner.runtime.server.util.StringUtils;

public class ActivityManagerLogsObserver extends BaseProcessObserver {

    public static final class ParsedProcLine {
        public final int pid;
        public final String processName;
        public final String principal;

        ParsedProcLine(int pid, String processName, String principal) {
            this.pid = pid;
            this.processName = processName;
            this.principal = principal;
        }
    }

    /**
     * Start-proc 行纯解析。threadtime 的 pid/tid 列非定宽，
     * 禁止按 tag 下标过滤——历史教训：INDEX_OF_TAG 按发射线程位宽随机丢行。
     * 无 brace 的 FastRestart 行同样接受（常被杀应用复活走此格式，
     * 以 ` for ` 为界；进程名/uid 段不可能含空格）。
     * 校验顺序与原内联逻辑一致（分隔符先验再切分），仅把无副作用的
     * 格式校验提前，避免为异形行触发 PackageInfoMapper 全量初始化。
     */
    static ParsedProcLine parseStartProcLine(String line, String amStartProc) {
        final var indexOfStartProc = line.indexOf(amStartProc);
        if (indexOfStartProc == -1) {
            return null;
        }
        // $pid:$processName/$logFormatAppPrincipalName for pre-top-activity, content provider, service {$packageName/$className} caller=$packageName
        // FastRestart 复活行无 brace：.../u0a273 for FastRestart com.tencent.mm caller=null
        // 有 brace 用 brace（与原逻辑完全一致）；无 brace 才退到 ` for ` 边界。
        final var indexOfBrace = line.indexOf('{');
        final int end;
        if (indexOfBrace != -1) {
            end = indexOfBrace;
        } else {
            final var forBoundary = line.indexOf(" for ", indexOfStartProc);
            if (forBoundary == -1) {
                return null;
            }
            end = forBoundary;
        }
        final var start = StringUtils.substring(line, indexOfStartProc + 28, end);
        // 异形行（如厂商定制 kill-reason 行）可能缺分隔符，先验下标再切分。
        final var startSlash = start.indexOf('/');
        final var startSpace = start.indexOf(' ');
        // FastRestart 无 brace 行：principal 直达行尾，没有尾随空格。
        final var principalEnd = startSpace == -1 ? start.length() : startSpace;
        if (startSlash == -1 || principalEnd <= startSlash) {
            return null;
        }
        final var startColon = start.indexOf(':');
        if (startColon == -1 || startColon > startSlash) {
            return null;
        }
        final var pidStr = StringUtils.substring(start, 0, startColon);
        if (!isDigitsOnly(pidStr)) {
            return null;
        }
        return new ParsedProcLine(
                Integer.parseInt(pidStr),
                StringUtils.substring(start, startColon + 1, startSlash),
                StringUtils.substring(start, startSlash + 1, principalEnd));
    }

    /**
     * Killing 行纯解析，同上禁止下标过滤。
     * $pid:$processName/$logFormatAppPrincipalName (adj 0): stop $packageName due to from pid $pid
     */
    static ParsedProcLine parseKillingLine(String line, String amKilling, String phantomProcessRecord) {
        final var indexOfKilling = line.indexOf(amKilling);
        if (indexOfKilling == -1 || line.length() < indexOfKilling + 25) {
            return null;
        }
        final var killing = StringUtils.substring(line, indexOfKilling + 25);
        if (killing.startsWith(phantomProcessRecord)) {
            return null;
        }
        // 同 start 分支：异形行缺分隔符时跳过，避免 substring 抛异常。
        final var killingSlash = killing.indexOf('/');
        final var killingSpace = killing.indexOf(' ');
        if (killingSlash == -1 || killingSpace == -1 || killingSpace <= killingSlash) {
            return null;
        }
        final var killingColon = killing.indexOf(':');
        if (killingColon == -1 || killingColon > killingSlash) {
            return null;
        }
        final var pidStr = StringUtils.substring(killing, 0, killingColon);
        if (!isDigitsOnly(pidStr)) {
            return null;
        }
        return new ParsedProcLine(
                Integer.parseInt(pidStr),
                StringUtils.substring(killing, killingColon + 1, killingSlash),
                StringUtils.substring(killing, killingSlash + 1, killingSpace));
    }

    private final CleanerServer mServer;
    private volatile boolean mHasAmStart = false;
    private static final String TAG = "ActivityManagerLogsObserver";
    private final ObserverStallPolicy mPolicy = new ObserverStallPolicy();
    private final ScheduledExecutorService mMonitor = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean mExhausted;
    private Process mProbe;
    // 仅监督线程读写。连续安静或探针不可用时限制开销，活跃后恢复正常采样。
    private long mNextProbeAt;
    private ObserverStallPolicy.Probe mLastProbe;
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();

    /**
     * 当前 AM 日志采集子进程。
     *
     * <p>生命周期契约（本项目对 logcat 子进程的统一约定）：
     * 子进程必须由创建者持有句柄，并在**调用线程内同步终结**。
     * 原因：服务退出的路径是 {@code onDestroy()} → {@code System.exit(0)}，
     * JVM 会立即终止；把终结动作委托给另一个线程的 finally 块，
     * 必然来不及执行（实测：优雅退出后该 logcat 变为 PPID=1 的孤儿进程）。
     */
    private volatile Process mLogcatProcess;

    private volatile boolean mStopping;

    public ActivityManagerLogsObserver(final CleanerServer server) {
        mServer = server;
    }

    static String readerCommand(String command, long sinceMillis) {
        return command + String.format(java.util.Locale.ROOT, " -T %d.%03d",
                sinceMillis / 1000, sinceMillis % 1000);
    }

    @Override
    public void onStart() {
        // 注册前固定首轮起点，覆盖排队和创建子进程期间的 AM 事件。所有构建均保留系统日志。
        final long startedAt = System.currentTimeMillis();
        super.onStart();
        // @see https://stackoverflow.com/questions/13931729/filtering-logcat-logs-on-commandline
        // /system/bin/logcat -s ActivityManager:V -v threadtime
        final var logcat = new char[0x35];

        logcat[0x0] = '%';
        logcat[0x1] = 'x';
        logcat[0x2] = 'u';
        logcat[0x3] = '~';
        logcat[0x4] = 'z';
        logcat[0x5] = 'j';
        logcat[0x6] = '}';
        logcat[0x7] = '>';
        logcat[0x8] = 'p';
        logcat[0x9] = 'z';
        logcat[0xa] = 'z';
        logcat[0xb] = ':';
        logcat[0xc] = 'z';
        logcat[0xd] = 'x';
        logcat[0xe] = '\u007F';
        logcat[0xf] = 'z';
        logcat[0x10] = '{';
        logcat[0x11] = 'o';
        logcat[0x12] = '<';
        logcat[0x13] = '0';
        logcat[0x14] = 'm';
        logcat[0x15] = '?';
        logcat[0x16] = 'a';
        logcat[0x17] = 'B';
        logcat[0x18] = 'V';
        logcat[0x19] = 'J';
        logcat[0x1a] = 'R';
        logcat[0x1b] = 'L';
        logcat[0x1c] = 'R';
        logcat[0x1d] = '^';
        logcat[0x1e] = 'e';
        logcat[0x1f] = 'H';
        logcat[0x20] = 'D';
        logcat[0x21] = 'a';
        logcat[0x22] = 'f';
        logcat[0x23] = 'g';
        logcat[0x24] = 'q';
        logcat[0x25] = '>';
        logcat[0x26] = 'S';
        logcat[0x27] = '&';
        logcat[0x28] = '*';
        logcat[0x29] = '~';
        logcat[0x2a] = ')';
        logcat[0x2b] = '~';
        logcat[0x2c] = 'c';
        logcat[0x2d] = '~';
        logcat[0x2e] = 'h';
        logcat[0x2f] = 'o';
        logcat[0x30] = 'k';
        logcat[0x31] = 'd';
        logcat[0x32] = 'x';
        logcat[0x33] = '\u007F';
        logcat[0x34] = 'v';

        for (int i = 0; i < 0x35; ++i) {
            logcat[i] ^= (i + 0x35) % 43;
        }
        // ActivityManager: Start proc
        final var amStartProc = new char[0x1b];

        amStartProc[0x0] = 'A';
        amStartProc[0x1] = 'b';
        amStartProc[0x2] = 'v';
        amStartProc[0x3] = 'j';
        amStartProc[0x4] = 'r';
        amStartProc[0x5] = 'l';
        amStartProc[0x6] = 'r';
        amStartProc[0x7] = '~';
        amStartProc[0x8] = 'E';
        amStartProc[0x9] = 'h';
        amStartProc[0xa] = 'd';
        amStartProc[0xb] = 'j';
        amStartProc[0xc] = 'k';
        amStartProc[0xd] = 'h';
        amStartProc[0xe] = '|';
        amStartProc[0xf] = '5';
        amStartProc[0x10] = '0';
        amStartProc[0x11] = 'B';
        amStartProc[0x12] = 'f';
        amStartProc[0x13] = 'r';
        amStartProc[0x14] = 'f';
        amStartProc[0x15] = 'a';
        amStartProc[0x16] = '6';
        amStartProc[0x17] = 'g';
        amStartProc[0x18] = 'j';
        amStartProc[0x19] = 'v';
        amStartProc[0x1a] = 'y';

        for (int i = 0; i < 0x1b; ++i) {
            amStartProc[i] ^= (i + 0x1b) % 27;
        }
        // ActivityManager: Killing
        final var amKilling = new char[0x18];

        amKilling[0x0] = 'B';
        amKilling[0x1] = 'g';
        amKilling[0x2] = 'q';
        amKilling[0x3] = 'o';
        amKilling[0x4] = 'q';
        amKilling[0x5] = 'a';
        amKilling[0x6] = '}';
        amKilling[0x7] = 's';
        amKilling[0x8] = 'F';
        amKilling[0x9] = 'm';
        amKilling[0xa] = 'c';
        amKilling[0xb] = 'o';
        amKilling[0xc] = 'h';
        amKilling[0xd] = 'u';
        amKilling[0xe] = 'c';
        amKilling[0xf] = '(';
        amKilling[0x10] = '3';
        amKilling[0x11] = '_';
        amKilling[0x12] = 'i';
        amKilling[0x13] = 'm';
        amKilling[0x14] = 'n';
        amKilling[0x15] = 'j';
        amKilling[0x16] = 'j';
        amKilling[0x17] = 'b';

        for (int i = 0; i < 0x18; ++i) {
            amKilling[i] ^= (i + 0x18) % 21;
        }
        // PhantomProcessRecord
        final var phantomProcessRecord = new char[0x14];

        phantomProcessRecord[0x0] = 'Q';
        phantomProcessRecord[0x1] = 'j';
        phantomProcessRecord[0x2] = 'b';
        phantomProcessRecord[0x3] = 'j';
        phantomProcessRecord[0x4] = 'q';
        phantomProcessRecord[0x5] = 'i';
        phantomProcessRecord[0x6] = 'j';
        phantomProcessRecord[0x7] = 'X';
        phantomProcessRecord[0x8] = '{';
        phantomProcessRecord[0x9] = 'e';
        phantomProcessRecord[0xa] = 'h';
        phantomProcessRecord[0xb] = 'i';
        phantomProcessRecord[0xc] = '~';
        phantomProcessRecord[0xd] = '}';
        phantomProcessRecord[0xe] = ']';
        phantomProcessRecord[0xf] = 'u';
        phantomProcessRecord[0x10] = 'r';
        phantomProcessRecord[0x11] = '}';
        phantomProcessRecord[0x12] = 'r';
        phantomProcessRecord[0x13] = 'e';

        for (int i = 0; i < 0x14; ++i) {
            phantomProcessRecord[i] ^= (i + 0x14) % 19;
        }
        final String command = new String(logcat);
        mMonitor.scheduleWithFixedDelay(() -> inspectReader(command), 15, 15, TimeUnit.SECONDS);
        mExecutor.execute(() -> {
            try {
                boolean recovering = false;
                while (!mStopping) {
                    try {
                        // 重拉从创建前开始跟踪，之前的缺口由存活进程挂载核对补偿。
                        final long since = recovering ? System.currentTimeMillis() : startedAt;
                        final var child = openChild(readerCommand(command, since), false);
                        if (child == null) return;
                        mPolicy.opened(SystemClock.elapsedRealtime());
                        try (var reader = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                            if (recovering && !mStopping) {
                                mPolicy.processing(SystemClock.elapsedRealtime(), true);
                                remountAllWithCheck();
                                mPolicy.processing(SystemClock.elapsedRealtime(), false);
                                Log.i(TAG, "local reader reopened, mount check requested");
                            }
                            readLines(reader, new String(amStartProc), new String(amKilling),
                                    new String(phantomProcessRecord));
                            if (!mStopping) Log.w(TAG, "AM reader EOF");
                        }
                    } catch (IOException | RuntimeException e) {
                        if (!mStopping) Log.w(TAG, "AM reader failed", e);
                    } finally {
                        closeChild(false);
                    }
                    if (mStopping) return;
                    final long delay = mPolicy.onFailure(SystemClock.elapsedRealtime());
                    if (delay < 0) break;
                    Log.w(TAG, "local reader retry delayMs=" + delay);
                    Thread.sleep(delay);
                    recovering = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                mMonitor.shutdownNow();
                closeChild(true);
                mExecutor.shutdown();
                if (!mStopping) {
                    mExhausted = true;
                    Log.e(TAG, "AM observation stopped, server recovery required");
                    try {
                        mServer.noticeDispatcher.broadcastIntent(broadcastIntent ->
                                broadcastIntent.setAction(ServerConstants.ACTION_LOGCAT_SHUTDOWN)
                        );
                    } catch (final Throwable t) {
                        Log.w(TAG, "broadcast logcat shutdown failed", t);
                    }
                }
            }
        });
    }

    private void readLines(BufferedReader reader, String amStartProc, String amKilling,
                           String phantomProcessRecord) throws IOException {
        for (String line; !mStopping && (line = reader.readLine()) != null; ) {
            if (mStopping) return;
            mPolicy.processing(SystemClock.elapsedRealtime(), true);
            try {
                final var parsedStart = parseStartProcLine(line, amStartProc);
                if (parsedStart != null) {
                    if (!mHasAmStart) {
                        mHasAmStart = true;
                    }
                    final var uid = PackageInfoMapper.getUid(parsedStart.principal);
                    if (uid < 0) {
                        recoverStart(parsedStart);
                        continue;
                    }
                    if (!ProcessKey.accepts(parsedStart.pid, uid)) {
                        continue;
                    }
                    // 与 BaseProcessObserver 候选资格一致：隔离进程不进挂载链。
                    if (RuntimeFileUtils.INSTANCE.isIsolatedUid(uid)) {
                        continue;
                    }
                    if (!isMounterActiveForUid(uid)) {
                        continue;
                    }
                    final String packageName;
                    if (getMounter().mountForAllPackages()) {
                        packageName = PackageInfoMapper.getPackageName(uid, parsedStart.processName);
                    } else {
                        packageName = PackageInfoMapper.getSrPackageName(uid, parsedStart.processName);
                    }
                    if (!TextUtils.isEmpty(packageName)) {
                        Log.i("MC_REDIRECT", "[AMLogsObserver] Process start detected: pkg=" + packageName + " pid=" + parsedStart.pid + " uid=" + uid);
                        Log.i("MC_REDIRECT", "[AMLogsObserver] Triggering bindMount for " + packageName);
                        getMounter().bindMountAsync(packageName, parsedStart.pid, uid);
                    }
                } else {
                    final var parsedKilling = parseKillingLine(
                            line, amKilling, phantomProcessRecord);
                    if (parsedKilling == null) {
                        continue;
                    }
                    final var uid = PackageInfoMapper.getUid(parsedKilling.principal);
                    if (uid < 0) {
                        recheckExit(parsedKilling);
                        continue;
                    }
                    if (!ProcessKey.accepts(parsedKilling.pid, uid)) {
                        continue;
                    }
                    if (!isMounterActiveForUid(uid)) {
                        continue;
                    }
                    final var packageName = PackageInfoMapper.getPackageName(uid, parsedKilling.processName);
                    if (!TextUtils.isEmpty(packageName)) {
                        getMounter().notifyProcessKilled(packageName, parsedKilling.pid);
                    }
                }
            } catch (StringIndexOutOfBoundsException | NumberFormatException e) {
                Log.w(TAG, "malformed AM line", e);
            } finally {
                mPolicy.processing(SystemClock.elapsedRealtime(), false);
            }
        }
    }

    /** 纯 JVM 数字判定，拒绝空串，超出 int 范围的数字由逐行异常处理跳过。 */
    static boolean isDigitsOnly(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    public boolean hasAmStart() {
        return mHasAmStart;
    }

    public boolean requiresServerRecovery() {
        if (mStopping) return false;
        if (mExhausted) return true;
        final var action = mPolicy.inspect(SystemClock.elapsedRealtime());
        if (action.getRequiresRecovery()) {
            Log.w(TAG, "AM reader recovery required: " + action);
            return true;
        }
        return false;
    }

    private void inspectReader(String command) {
        if (mStopping) return;
        final long now = SystemClock.elapsedRealtime();
        if (mPolicy.inspect(now) != ObserverStallPolicy.Action.PROBE) {
            mNextProbeAt = 0;
            mLastProbe = null;
            return;
        }
        if (now < mNextProbeAt) return;
        final long progress = mPolicy.progressAt();
        final var child = mLogcatProcess;
        if (child == null) return;
        final var result = probeInput(command, now - progress);
        if (mStopping || mLogcatProcess != child) return;
        final var action = mPolicy.confirm(SystemClock.elapsedRealtime(), progress, result);
        if (result != mLastProbe || action == ObserverStallPolicy.Action.REOPEN) {
            Log.i(TAG, "AM reader idleMs=" + (now - progress) + " input=" + result + " action=" + action);
        }
        mNextProbeAt = result == ObserverStallPolicy.Probe.INPUT ? 0 : now + 60_000L;
        mLastProbe = result;
        if (action == ObserverStallPolicy.Action.REOPEN) {
            synchronized (this) {
                if (!mStopping && mLogcatProcess == child && mPolicy.progressAt() == progress) {
                    // 仅关闭当前读取器。原消费线程退出 readLine 后串行重拉，避免并发处理。
                    closeChild(false);
                }
            }
        }
    }

    // 同一过滤流中只取上次读取之后的首条消息。缓冲区标题不属于输入，探针失败不算挂起。
    private ObserverStallPolicy.Probe probeInput(String command, long idleMs) {
        final long since = (System.currentTimeMillis() - idleMs) / 1000 + 1;
        try {
            final var probe = openChild(command + " -d -T " + since + ".000 -m 1", true);
            if (probe == null || !probe.waitFor(5, TimeUnit.SECONDS) || probe.exitValue() != 0) {
                return ObserverStallPolicy.Probe.UNKNOWN;
            }
            try (var reader = new BufferedReader(new InputStreamReader(probe.getInputStream()))) {
                for (String line; (line = reader.readLine()) != null; ) {
                    if (line.contains(" ActivityManager:")) return ObserverStallPolicy.Probe.INPUT;
                }
            }
            return ObserverStallPolicy.Probe.QUIET;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ObserverStallPolicy.Probe.UNKNOWN;
        } catch (IOException | RuntimeException e) {
            return ObserverStallPolicy.Probe.UNKNOWN;
        } finally {
            closeChild(true);
        }
    }

    @Override
    public void onDestroy() {
        mStopping = true;
        mMonitor.shutdownNow();
        mExecutor.shutdownNow();
        closeChild(true);
        closeChild(false);
        super.onDestroy();
    }

    // 创建、登记和停止使用同一把锁，保证 onDestroy 返回后不会新建读取或探针进程。
    private synchronized Process openChild(String command, boolean probe) throws IOException {
        if (mStopping || (probe && mMonitor.isShutdown())) return null;
        final var child = Runtime.getRuntime().exec(command);
        if (probe) mProbe = child;
        else mLogcatProcess = child;
        return child;
    }

    private synchronized void closeChild(boolean probe) {
        final var child = probe ? mProbe : mLogcatProcess;
        if (child == null) return;
        if (probe) mProbe = null;
        else mLogcatProcess = null;
        destroyProcess(child);
    }

    /**
     * 终结一个 logcat 子进程：先 SIGTERM 优雅退出，超时后 SIGKILL 兜底。
     *
     * <p>每步独立兜底异常：回收失败不得向上抛出，否则会中断服务退出流程。
     */
    private static void destroyProcess(final Process process) {
        try {
            process.destroy();
            if (!process.waitFor(1, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(500, TimeUnit.MILLISECONDS);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            forceStop(process);
        } catch (final RuntimeException e) {
            Log.w(TAG, "destroy logcat process failed", e);
            forceStop(process);
        }
    }

    private static void forceStop(Process process) {
        try {
            process.destroyForcibly();
        } catch (RuntimeException e) {
            Log.w(TAG, "force stop logcat failed", e);
        }
    }
}
