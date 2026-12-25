package me.gm.cleaner.client.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.IOException

/** 每次查询独占一个实例。分页、回调和定时刷新均运行在同一个串行调度器上。 */
internal class RecordListBuffer<T>(
    private val scope: CoroutineScope,
    private val waitForWindow: suspend () -> Unit = { delay(100L) },
    private val publish: (List<T>) -> Unit,
) {
    private val rows = ArrayList<T>()
    private val pending = ArrayList<T>()
    private var timer: Job? = null
    var historySize = 0
        private set

    fun appendHistory(page: List<T>) {
        rows.addAll(page)
        historySize += page.size
    }

    fun onEvent(row: T) {
        scope.ensureActive()
        pending.add(row)
        if (pending.size >= 100) {
            publishSnapshot()
        } else if (timer == null) {
            // 固定首条事件的截止时间，持续流量不会推迟刷新。
            timer = scope.launch {
                waitForWindow()
                timer = null
                publishSnapshot()
            }
        }
    }

    /** 分页完成也带上窗口内的实时事件，避免随后再次复制同一列表。 */
    fun publishSnapshot() {
        scope.ensureActive()
        timer?.cancel()
        timer = null
        if (pending.isNotEmpty()) {
            pending.reverse()
            rows.addAll(0, pending)
            pending.clear()
        }
        publish(rows.toList())
    }
}

/** 一次查询的历史记录游标，实时事件不参与计数。仅在查询的串行调度器内访问。 */
internal class RecordHistory<T>(
    count: Int,
    private val load: (Int) -> List<T>,
    private val release: () -> Unit,
) {
    var remaining = count
        private set
    private var closed = false

    fun read(scope: CoroutineScope, size: Int): List<T> {
        val requested = minOf(size, remaining)
        val page = ArrayList<T>(requested)
        while (page.size < requested) {
            scope.ensureActive()
            val batch = load(requested - page.size)
            scope.ensureActive()
            if (batch.isEmpty()) throw IOException("Record cursor returned an incomplete page")
            page.addAll(batch)
            remaining -= batch.size
        }
        if (remaining == 0) close()
        return page
    }

    fun close() {
        if (closed) return
        closed = true
        remaining = 0
        release()
    }
}
