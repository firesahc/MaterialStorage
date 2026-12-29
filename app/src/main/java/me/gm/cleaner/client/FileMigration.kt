package me.gm.cleaner.client

import android.content.Context
import android.media.MediaScannerConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.gm.cleaner.R
import me.gm.cleaner.core.common.MigrationResult
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal object FileMigration {
    data class Entry(
        val from: String, val to: String, val alternate: String? = null, val copy: Boolean = false,
    )

    data class Report(
        val completed: Int, val conflicts: Int, val failed: Int, val retained: Int,
        val partial: Int, val unknown: Boolean, val scanUnconfirmed: Boolean,
    ) {
        fun message(context: Context): String {
            val lines = buildList {
                add(context.getString(R.string.migration_saved))
                if (completed > 0) add(context.getString(R.string.migration_completed, completed))
                if (conflicts > 0) add(context.getString(R.string.migration_conflict, conflicts))
                if (failed > 0) add(context.getString(R.string.migration_failed, failed))
                if (retained > 0) add(context.getString(R.string.migration_retained, retained))
                if (partial > 0) add(context.getString(R.string.migration_partial, partial))
                if (unknown) add(context.getString(R.string.migration_unknown))
                if (scanUnconfirmed) add(context.getString(R.string.migration_scan_unknown))
            }
            return lines.joinToString("\n")
        }
    }

    suspend fun run(context: Context, entries: List<Entry>): Report = withContext(Dispatchers.IO) {
        val service = CleanerClient.service
        execute(entries, { entry ->
            service?.migrate(entry.from, entry.alternate, entry.to, entry.copy)
        }, { changed, destinations -> scan(context.applicationContext, changed, destinations) })
    }

    // A lost Binder reply may mean the operation already completed. Never replay it.
    internal suspend fun execute(
        entries: List<Entry>, migrate: (Entry) -> Int?,
        refresh: suspend (Set<String>, Set<String>) -> Boolean,
    ): Report {
        val changed = linkedSetOf<String>()
        val destinations = linkedSetOf<String>()
        var completed = 0
        var failed = 0
        var conflicts = 0
        var retained = 0
        var partial = 0
        var unknown = false
        val requests = entries.distinct()
        val blocked = conflictingEntries(requests)
        for (entry in requests) {
            currentCoroutineContext().ensureActive()
            if (entry in blocked) {
                conflicts++
                continue
            }
            val result = try {
                migrate(entry)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            when (result) {
                MigrationResult.MOVED -> { changed += entry.from; completed++ }
                MigrationResult.MOVED_ALTERNATE -> {
                    if (entry.alternate == null) { unknown = true; break }
                    changed += entry.alternate
                    completed++
                }
                MigrationResult.COPIED -> completed++
                MigrationResult.RETAINED -> retained++
                MigrationResult.PARTIAL -> partial++
                MigrationResult.FAILED -> { failed++; continue }
                MigrationResult.CONFLICT -> { conflicts++; continue }
                else -> { unknown = true; break }
            }
            changed += entry.to
            destinations += entry.to
        }
        val scanned = changed.isEmpty() || try {
            refresh(changed, destinations)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        return Report(completed, conflicts, failed, retained, partial, unknown, !scanned)
    }

    // Do not let one move supply, remove or nest another selected path in the same batch.
    private fun conflictingEntries(entries: List<Entry>): Set<Entry> {
        val owners = mutableMapOf<String, MutableSet<Entry>>()
        val blocked = mutableSetOf<Entry>()
        for (entry in entries) {
            val from = listOfNotNull(entry.from, entry.alternate).map { it.lowercase() }.toSet()
            val to = entry.to.lowercase()
            if (to in from) blocked += entry
            for (path in from + to) owners.getOrPut(path) { mutableSetOf() } += entry
        }
        for ((path, group) in owners) {
            if (group.size > 1) blocked += group
            var end = path.lastIndexOf('/')
            while (end > 0) {
                val parents = owners[path.substring(0, end)]
                if (parents != null) {
                    blocked += group
                    blocked += parents
                }
                end = path.lastIndexOf('/', end - 1)
            }
        }
        return blocked
    }

    private suspend fun scan(context: Context, paths: Set<String>, destinations: Set<String>): Boolean {
        val done = CompletableDeferred<Boolean>()
        val remaining = AtomicInteger(paths.size)
        val confirmed = AtomicBoolean(true)
        MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { path, uri ->
            // A removed source normally has no MediaStore URI.
            if (path in destinations && uri == null) confirmed.set(false)
            if (remaining.decrementAndGet() == 0) done.complete(confirmed.get())
        }
        return withTimeoutOrNull(5000) { done.await() } == true
    }
}
