package dev.dheeraj.pocket.storage

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpaceBudgetTest {
    @get:Rule val temporary = TemporaryFolder()
    private val cache by lazy { temporary.newFolder("cache") }
    private val data by lazy { temporary.newFolder("no_backup") }
    private val files by lazy { temporary.newFolder("files") }
    private val index by lazy { temporary.newFolder("databases") }
    private val now = System.currentTimeMillis()
    private val start = now - 1_000
    private val day = 86_400_000L
    private val active = mutableSetOf<String>()

    private fun budget(target: Long = 1_000, ceiling: Long = 1_500, reserve: Long = 0) =
        SpaceBudget(cache, data, listOf(files), index, start, active::contains,
            target, ceiling, reserve, buffer = 0)

    private fun file(root: File, path: String, length: Int, time: Long = now) = File(root, path).apply {
        parentFile!!.mkdirs()
        writeBytes(ByteArray(length))
        assertTrue(setLastModified(time))
    }

    @Test fun removesOnlyEnoughReplaceableFilesOldestFirst() {
        val old = file(cache, "sift-packs/test/a", 150, now - day)
        val recent = file(cache, "sift-packs/test/b", 300, now)
        val edit = file(cache, "scan-work/session/ready.pdf", 650, now - 30 * day)
        val result = budget().collect()
        assertEquals(950L, result.managed)
        assertFalse(old.exists())
        assertTrue(recent.exists())
        assertTrue(edit.exists())
    }

    @Test fun staleWorkFromAnotherProcessExpiresWithoutEvictingAnEditOrAnActiveJob() {
        val expired = now - 10 * day
        val old = file(cache, "video-work/video45.mp4", 32, expired)
        val pending = file(cache, "ready-input/input-234.pdf", 32, expired)
        val other = file(cache, "photo-export/unsaved", 32, expired)
        val unknown = file(cache, "video-work/video-draft.mp4", 32, expired)
        val current = file(cache, "video-work/video90.mp4", 32, expired)
        val scan = file(cache, "scan-camera/session.jpg", 32, expired)
        val extra = file(cache, "extras/out/item/image.png", 32, expired)
        val space = budget()
        space.open(current).use { space.collect() }
        assertFalse(old.exists())
        assertFalse(pending.exists())
        listOf(other, unknown, current, scan, extra).forEach { assertTrue(it.exists()) }
    }

    @Test fun skipsQueuedAndRunningDownloadsAndPreservesHistory() {
        val queued = UUID.randomUUID().toString()
        active += queued
        val running = UUID.randomUUID().toString()
        val idle = UUID.randomUUID().toString()
        val history = file(data, "downloads.json", 100)
        val partial = file(data, "downloads/$idle/file", 400)
        val next = file(data, "downloads/$queued/file", 350)
        val inflight = file(data, "downloads/$running/file", 350)
        val space = budget()
        space.open(inflight.parentFile!!).use {
            space.collect()
            assertFalse(partial.exists())
            assertTrue(history.exists())
            assertTrue(next.exists())
            assertTrue(inflight.exists())
        }
    }

    @Test fun searchReservationIsAFloorAndPrivateFilesCountTowardTheHardLimit() {
        file(index, "sift-receipts.db", 80)
        file(cache, "extras/in/pending", 400)
        val space = budget(reserve = 200)
        assertEquals(400L, space.collect().available)
        file(index, "sift-receipts.db-wal", 200)
        assertEquals(320L, space.collect().available)
        val original = file(files, "kept", 800)
        assertEquals(20L, space.collect().available)
        space.open(File(cache, "new")).use { writer ->
            assertThrows(SpaceFull::class.java) { writer.prepare(21) }
            assertTrue(original.exists())
        }
    }

    @Test fun parallelWritersCannotSpendTheSameReservationOrOverflowALong() {
        val space = budget(target = 100_000_000, ceiling = 120_000_000)
        space.open(File(cache, "a")).use { a ->
            a.prepare(60_000_000)
            space.open(File(cache, "b")).use { b ->
                assertThrows(SpaceFull::class.java) { b.prepare(40_000_001) }
                b.prepare(40_000_000)
                a.beforeWrite(60_000_000)
                assertThrows(SpaceFull::class.java) { a.beforeWrite(1) }
                assertThrows(SpaceFull::class.java) { a.beforeWrite(Long.MAX_VALUE) }
            }
            a.beforeWrite(1)
        }
        assertEquals(100_000_000L, space.collect().available)
    }

    @Test fun resumesWithoutChargingExistingBytesTwiceAndRefusesOversizedUnknownStreams() {
        val folder = "downloads/" + UUID.randomUUID()
        val part = file(data, "$folder/file", 700)
        val space = budget()
        space.open(part.parentFile!!).use { job ->
            job.prepare(900)
            job.beforeWrite(300)
            assertThrows(SpaceFull::class.java) { job.beforeWrite(1) }
            assertTrue(part.exists())
        }
    }

    @Test fun neverFollowsCacheLinks() {
        val kept = file(files, "original", 501)
        val folder = File(cache, "sift-packs/test").apply { mkdirs() }
        Files.createSymbolicLink(File(folder, "link").toPath(), kept.toPath())
        budget(target = 1, ceiling = 1).collect()
        assertEquals(501L, kept.length())
    }
}
