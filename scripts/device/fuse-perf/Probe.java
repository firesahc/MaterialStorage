package dev.mcperfprobe.batch01;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** 仅在本测试包的外部缓存中操作。Activity 留在后台时也能原进程接收下一轮命令。 */
public final class Probe extends Activity {
    private static final String TAG = "MCPerfProbe";
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String label = intent.getStringExtra("label");
            if (label == null || !label.matches("[A-Za-z0-9_-]{1,64}")) return;
            if (!BUSY.compareAndSet(false, true)) {
                Log.e(TAG, label + " fail busy");
                return;
            }
            new Thread(() -> {
                try {
                    runRound(label, intent);
                    Log.i(TAG, label + " done");
                } catch (Exception e) {
                    Log.e(TAG, label + " fail " + e, e);
                } finally {
                    BUSY.set(false);
                }
            }, "mc-controller").start();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        IntentFilter filter = new IntentFilter(getPackageName() + ".RUN");
        // 仅接受 shell 或持有系统 DUMP 权限的诊断调用。启动 Intent 不执行负载。
        registerReceiver(receiver, filter, "android.permission.DUMP", null,
                Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_EXPORTED : 0);
        TextView view = new TextView(this);
        view.setText("MC FUSE Probe\nPID " + Process.myPid() + "\n等待 ADB 测试指令");
        setContentView(view);
        Log.i(TAG, "ready pid=" + Process.myPid() + " uid=" + Process.myUid());
    }

    @Override public void onDestroy() {
        unregisterReceiver(receiver);
        super.onDestroy();
    }

    private void runRound(String label, Intent intent) throws Exception {
        String action = intent.getStringExtra("action");
        int count = intent.getIntExtra("count", 1000);
        int depth = intent.getIntExtra("depth", 2);
        int threads = intent.getIntExtra("threads", 1);
        int delay = intent.getIntExtra("delayMs", 0);
        if (count < threads || count > 10000 || depth < 1 || depth > 8 ||
                !(threads == 1 || threads == 4 || threads == 8 || threads == 16) ||
                delay < 0 || delay > 60000) throw new IllegalArgumentException("options");
        if ("check".equals(action)) {
            Log.i(TAG, label + " pid=" + Process.myPid() + " uid=" + Process.myUid());
            return;
        }
        File dir = getExternalCacheDir();
        if (dir == null) throw new IOException("external cache unavailable");
        for (int i = 2; i <= depth; i++) dir = new File(dir, i == 2 ? "mc-perf" : "d" + i);
        if ("seed".equals(action)) dir.mkdirs();
        if (!dir.isDirectory()) throw new IOException("missing directory, run Seed first");
        final File root = dir;
        long[] samples = new long[count];
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(threads);
        AtomicReference<Exception> failure = new AtomicReference<>();
        for (int t = 0; t < threads; t++) {
            final int worker = t;
            new Thread(() -> {
                try {
                    Log.i(TAG, label + " worker=" + worker + " tid=" + Process.myTid());
                    ready.countDown();
                    start.await();
                    for (int i = worker; i < count && failure.get() == null; i += threads) {
                        File file = new File(root, "img" + ("same".equals(action) ? 0 : i));
                        String name = label + "_" + i;
                        long before = System.nanoTime();
                        perform(action, root, file, name);
                        samples[i] = System.nanoTime() - before;
                    }
                } catch (Exception e) {
                    failure.compareAndSet(null, e);
                } finally {
                    end.countDown();
                }
            }, "mc-fuse-" + worker).start();
        }
        ready.await();
        Thread.sleep(delay);
        Log.i(TAG, label + " begin action=" + action + " depth=" + depth + " threads=" + threads +
                " pid=" + Process.myPid() + " boot_ns=" + SystemClock.elapsedRealtimeNanos());
        long before = System.nanoTime();
        start.countDown();
        end.await();
        long elapsed = System.nanoTime() - before;
        if (failure.get() != null) throw failure.get();
        long finish = SystemClock.elapsedRealtimeNanos();
        Arrays.sort(samples);
        Log.i(TAG, label + " files=" + count + " ok=" + count + " p50_ns=" + samples[count / 2] +
                " p95_ns=" + samples[count * 95 / 100] + " p99_ns=" + samples[count * 99 / 100] +
                " max_ns=" + samples[count - 1] + " elapsed_ns=" + elapsed + " end_boot_ns=" + finish);
    }

    private static void perform(String action, File root, File file, String name) throws Exception {
        switch (action) {
            case "seed":
                if (!file.exists() || file.length() == 0) writeByte(file);
                require(file.isFile() && file.length() == 1);
                break;
            case "clean":
                if (file.exists()) require(file.delete());
                break;
            case "same":
            case "stat":
                require(file.isFile());
                break;
            case "missing":
                try {
                    Os.stat(new File(root, "absent_" + name).getPath());
                    throw new IOException("unexpected file");
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.ENOENT) throw e;
                }
                break;
            case "attr":
                require(Os.stat(file.getPath()).st_size == 1);
                break;
            case "read":
                readByte(file);
                break;
            case "create":
            case "directory":
            case "rename":
            case "write":
                File from = new File(root, "a" + name);
                File to = new File(root, "b" + name);
                if ("directory".equals(action)) {
                    require(from.mkdir() && from.renameTo(to) && to.delete());
                } else {
                    require(from.createNewFile());
                    if ("write".equals(action)) {
                        writeByte(from);
                        readByte(from);
                    }
                    if ("create".equals(action)) require(from.delete());
                    else require(from.renameTo(to) && to.delete());
                }
                break;
            default: throw new IllegalArgumentException("action");
        }
    }

    private static void writeByte(File file) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(42); }
    }

    private static void readByte(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) { require(in.read() == 42); }
    }

    private static void require(boolean success) throws IOException {
        if (!success) throw new IOException("unexpected filesystem result");
    }
}
