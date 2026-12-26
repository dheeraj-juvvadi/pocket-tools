package dev.dheeraj.pocket.sync

/** SQLiteOpenHelper implements AutoCloseable starting with API 29. Older
 * devices still expose close(), so exercise the same database on every API. */
internal inline fun <T> ShotLedger.useLedger(block: (ShotLedger) -> T): T = try {
    block(this)
} finally {
    close()
}
