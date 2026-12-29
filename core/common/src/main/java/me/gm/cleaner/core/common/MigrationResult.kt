package me.gm.cleaner.core.common

/** Wire values shared with Migration.cpp and ICleanerService transaction 39. */
object MigrationResult {
    const val FAILED = 0
    const val MOVED = 1
    const val MOVED_ALTERNATE = 2
    const val COPIED = 3
    const val RETAINED = 4
    const val PARTIAL = 5
    const val CONFLICT = 6
    const val UNKNOWN = 7
}
