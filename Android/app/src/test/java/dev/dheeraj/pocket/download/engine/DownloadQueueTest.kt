package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.download.engine.DownloadState.CANCELLED
import dev.dheeraj.pocket.download.engine.DownloadState.COMPLETED
import dev.dheeraj.pocket.download.engine.DownloadState.FAILED
import dev.dheeraj.pocket.download.engine.DownloadState.QUEUED
import dev.dheeraj.pocket.download.engine.DownloadState.RUNNING
import dev.dheeraj.pocket.download.engine.DownloadState.WAITING_FOR_NETWORK
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

class DownloadQueueTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)
    @get:Rule val folder = TemporaryFolder()
    private val server = FixtureServer()
    private val network = FakeNetwork()
    private val shelf by lazy { FakeShelf(File(folder.root, "shelf")) }
    private val root by lazy { File(folder.root, "parts") }
    private val history by lazy { File(folder.root, "history.json") }
    private val ended = CopyOnWriteArrayList<DownloadRecord>()
    private val firstEnd = CompletableDeferred<DownloadRecord>()
    private val clock = AtomicLong(1_000)
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() {
        scope.cancel()
        server.close()
    }

    private val http = Http(isOnline = { network.isOnline })
    private val native = NativeExtractor(http, MuxSupport(36))

    private fun queue(parallel: Int = 2) = DownloadQueue(
        scope, HistoryStore(history), native, Transfer(http, FileFetcher(http) {}, PieceFetcher(http, {}), null, FakeMuxer()),
        shelf, network, root, parallel, clock::incrementAndGet, pause = { yield() },
        onEnd = {
            ended += it
            firstEnd.complete(it)
        },
    )

    private suspend fun add(queue: DownloadQueue, path: String): String {
        val item = native.inspect(server.url + path).items.single()
        return queue.enqueue(item, item.qualities.single { it.kind == Quality.Kind.VIDEO })
    }

    private suspend fun DownloadQueue.await(id: String, vararg states: DownloadState): DownloadRecord =
        downloads.first { list -> list.any { it.id == id && it.state in states } }.first { it.id == id }

    private suspend fun awaitGone(id: String) {
        while (File(root, id).exists()) yield()
    }

    /** Ends this process's queue the way a crash would, then starts another on the same files. */
    private suspend fun restart(before: DownloadQueue): DownloadQueue {
        val expected = before.downloads.value.map { it.id to it.state }
        while (HistoryStore(history).load().map { it.record.id to it.record.state } != expected) yield()
        scope.coroutineContext.job.cancelAndJoin()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return queue().also { it.awaitHistory() }
    }

    @Test
    fun savesAFileAndRemembersIt() = runBlocking {
        val body = Media.mp4()
        server.file("/Holiday_film.mp4", "video/mp4", body)
        val queue = queue()
        val id = add(queue, "/Holiday_film.mp4?token=private")
        val record = queue.await(id, COMPLETED, FAILED)
        assertEquals(COMPLETED, record.state)
        assertEquals("Holiday film.mp4", record.fileName)
        assertEquals("content://test/Holiday film.mp4", record.contentUri)
        assertEquals(body.size.toLong(), record.bytes)
        assertNull(record.progress)
        assertArrayEquals(body, shelf.bytes("Holiday film.mp4"))
        assertEquals("The token isn't kept", "${server.url}/Holiday_film.mp4", record.pageUrl)
        assertEquals(record, firstEnd.await())
        assertEquals(listOf(id), ended.map { it.id })
        awaitGone(id)
        val later = restart(queue)
        assertEquals(listOf(record), later.downloads.value)
        assertFalse(history.readText().contains("private"))
    }

    @Test
    fun runsOnlyAFewAtOnceAndInOrder() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        shelf.beforeSave = { gate.await() }
        for (name in listOf("a", "b", "c")) server.file("/$name.mp4", "video/mp4", Media.mp4())
        val queue = queue(parallel = 2)
        val ids = listOf("/a.mp4", "/b.mp4", "/c.mp4").map { add(queue, it) }
        queue.await(ids[0], RUNNING)
        queue.await(ids[1], RUNNING)
        assertEquals(QUEUED, queue.downloads.value.first { it.id == ids[2] }.state)
        assertEquals("Newest first", ids.reversed(), queue.downloads.value.map { it.id })
        gate.complete(Unit)
        ids.forEach { queue.await(it, COMPLETED) }
    }

    @Test
    fun ignoresASecondTapOnTheSameDownload() = runBlocking {
        shelf.beforeSave = { awaitCancellation() }
        server.file("/a.mp4", "video/mp4", Media.mp4())
        val queue = queue()
        assertEquals(add(queue, "/a.mp4"), add(queue, "/a.mp4"))
        assertEquals(1, queue.downloads.value.size)
    }

    @Test
    fun cancelsThenStartsOverOnRetry() = runBlocking {
        val body = Media.mp4()
        server.file("/a.mp4", "video/mp4", body)
        val saving = CompletableDeferred<Unit>()
        shelf.beforeSave = { saving.complete(Unit); awaitCancellation() }
        val queue = queue()
        val id = add(queue, "/a.mp4")
        saving.await()
        queue.cancel(id)
        assertEquals("The state changes at once", CANCELLED, queue.downloads.value.single().state)
        awaitGone(id)
        assertTrue(shelf.saved.isEmpty())
        assertTrue("Cancelling isn't a result", ended.isEmpty())
        shelf.beforeSave = {}
        queue.retry(id)
        assertEquals(COMPLETED, queue.await(id, COMPLETED, FAILED).state)
        assertArrayEquals(body, shelf.bytes("a.mp4"))
    }

    @Test
    fun takesTheFileBackWhenCancelLosesTheRace() = runBlocking {
        server.file("/a.mp4", "video/mp4", Media.mp4())
        lateinit var queue: DownloadQueue
        val late = object : Shelf by shelf {
            override suspend fun save(file: File, name: String, extension: String): Shelf.Saved =
                shelf.save(file, name, extension).also { queue.interrupt() }
        }
        queue = DownloadQueue(
            scope, HistoryStore(history), native, Transfer(http, FileFetcher(http), PieceFetcher(http), null, FakeMuxer()), late, network, root,
        )
        val id = add(queue, "/a.mp4")
        assertEquals(EngineError.INTERRUPTED, queue.await(id, FAILED, COMPLETED).error)
        while (shelf.discarded.isEmpty()) yield()
        assertEquals(listOf("a.mp4"), shelf.discarded)
    }

    @Test
    fun explainsAFailureAndRecoversOnRetry() = runBlocking {
        server.file("/a.mp4", "video/mp4", Media.mp4())
        val queue = queue()
        val item = native.inspect("${server.url}/a.mp4").items.single()
        server.on("/a.mp4") { FixtureServer.Reply(404) }
        val id = queue.enqueue(item, item.qualities.single { it.kind == Quality.Kind.VIDEO })
        assertEquals(EngineError.NOT_FOUND, queue.await(id, FAILED).error)
        assertEquals(id, firstEnd.await().id)
        assertEquals(FAILED, ended.single().state)
        server.file("/a.mp4", "video/mp4", Media.mp4())
        queue.retry(id)
        val record = queue.await(id, COMPLETED)
        assertNull(record.error)
    }

    @Test
    fun looksUpAFreshLinkWhenTheOldOneExpired() = runBlocking {
        val body = Media.mp4()
        var valid = 1
        server.on("/v.mp4") { request ->
            if (request.path.endsWith("key=$valid")) FixtureServer.Reply(headers = mapOf("Content-Type" to "video/mp4"), body = body) else FixtureServer.Reply(403)
        }
        server.on("/page") { FixtureServer.Reply(headers = mapOf("Content-Type" to "text/html"), body = "<title>Clip</title><video src='v.mp4?key=$valid'></video>".toByteArray()) }
        val queue = queue()
        val item = native.inspect("${server.url}/page").items.single()
        valid = 2
        val id = queue.enqueue(item, item.qualities.single { it.kind == Quality.Kind.VIDEO })
        assertEquals(COMPLETED, queue.await(id, COMPLETED, FAILED).state)
        assertArrayEquals(body, shelf.bytes("Clip.mp4"))
    }

    @Test
    fun waitsForAConnectionAndContinuesByItself() = runBlocking {
        val body = Media.mp4(size = 300_000)
        server.file("/a.mp4", "video/mp4", body)
        val queue = queue()
        val item = native.inspect("${server.url}/a.mp4").items.single()
        network.online.value = false
        val id = queue.enqueue(item, item.qualities.single { it.kind == Quality.Kind.VIDEO })
        queue.await(id, WAITING_FOR_NETWORK)
        network.online.value = true
        queue.await(id, COMPLETED)

        server.on("/b.mp4") { request ->
            if (request.range == null && server.hits("/b.mp4") > 1) network.online.value = false
            FixtureServer.Reply(headers = mapOf("Content-Type" to "video/mp4", "ETag" to "\"b\""), body = body, cutAfter = if (network.isOnline) null else 100_000)
        }
        val second = add(queue, "/b.mp4")
        queue.await(second, WAITING_FOR_NETWORK)
        server.file("/b.mp4", "video/mp4", body, etag = "\"b\"")
        network.online.value = true
        queue.await(second, COMPLETED)
        assertEquals("It continued instead of starting over", 100_000, server.requests.last().range?.first)
        assertArrayEquals(body, shelf.bytes("b.mp4"))
    }

    @Test
    fun resumesPartialDataAfterTheAppDied() = runBlocking {
        val body = Media.mp4(size = 300_000)
        val halfway = CompletableDeferred<Unit>()
        server.file("/a.mp4", "video/mp4", body)
        val item = native.inspect("${server.url}/a.mp4").items.single()
        server.on("/a.mp4") { FixtureServer.Reply(headers = mapOf("Content-Type" to "video/mp4", "ETag" to "\"1\""), body = body, halfway = { halfway.complete(Unit); Thread.sleep(300) }) }
        val before = queue()
        val id = before.enqueue(item, item.qualities.single { it.kind == Quality.Kind.VIDEO })
        halfway.await()
        while (File(root, "$id/file").length() == 0L) yield()
        val after = restart(before)
        val record = after.downloads.value.single()
        assertEquals(listOf(FAILED, EngineError.INTERRUPTED), listOf(record.state, record.error))
        val have = File(root, "$id/file").length()
        assertTrue(have > 0)
        server.file("/a.mp4", "video/mp4", body)
        after.retry(id)
        after.await(id, COMPLETED)
        assertArrayEquals(body, shelf.bytes("a.mp4"))
        assertEquals(have.toInt(), server.requests.last().range?.first)
    }

    @Test
    fun removesRecordsAndTheirPartialData() = runBlocking {
        server.file("/a.mp4", "video/mp4", Media.mp4()).file("/b.mp4", "video/mp4", Media.mp4())
        val queue = queue()
        val done = add(queue, "/a.mp4")
        queue.await(done, COMPLETED)
        val saving = CompletableDeferred<Unit>()
        shelf.beforeSave = { saving.complete(Unit); awaitCancellation() }
        val running = add(queue, "/b.mp4")
        saving.await()
        queue.clearFinished()
        assertEquals(listOf(running), queue.downloads.value.map { it.id })
        queue.remove(running)
        assertTrue(queue.downloads.value.isEmpty())
        awaitGone(running)
        assertTrue("The saved file stays", File(folder.root, "shelf/a.mp4").exists())
    }

    @Test
    fun cleansUpLeftoversOnStart() = runBlocking {
        File(root, "unknown").apply { mkdirs() }.resolve("file").writeText("x")
        queue().awaitHistory()
        assertFalse(File(root, "unknown").exists())
    }

    @Test
    fun survivesADamagedHistory() = runBlocking {
        history.writeText("{\"version\":1,\"downloads\":[{\"id\":\"x\"},{broken")
        val queue = queue()
        queue.awaitHistory()
        assertTrue(queue.downloads.value.isEmpty())
        val store = HistoryStore(history)
        val record = DownloadRecord("1", "T", "s", "p", null, Quality.Kind.AUDIO, "Audio", "m4a", FAILED, error = EngineError.TIMEOUT, createdAt = 5, finishedAt = 6)
        val stored = StoredDownload(record, DownloadRequest("p", "i", 3, "q", Quality.Kind.AUDIO, null))
        store.save(listOf(stored))
        assertEquals(listOf(stored), store.load())
        history.writeText(history.readText().replace("TIMEOUT", "FROM_A_NEWER_VERSION").replace("\"downloads\":[", "\"downloads\":[{\"id\":7},"))
        assertEquals(EngineError.UNKNOWN, store.load().single().record.error)
    }
}
