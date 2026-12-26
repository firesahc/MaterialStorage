package me.gm.cleaner.runtime.server;

import android.os.SystemClock;
import android.util.Log;

/** 仅在服务启动主线程记录相邻阶段耗时，包含主线程挂起等待时间。 */
final class StartupTrace {
    private static final long start = SystemClock.elapsedRealtime();
    private static long previous = start;

    private StartupTrace() {}

    static void mark(String stage) {
        long now = SystemClock.elapsedRealtime();
        Log.i("MC/Startup", "stage=" + stage + " durationMs=" + (now - previous)
                + " elapsedMs=" + (now - start));
        previous = now;
    }
}
