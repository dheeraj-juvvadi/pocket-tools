package dev.dheeraj.pocket.sync

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dheeraj.pocket.extras.QrMatrix
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotSyncAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = UUID.randomUUID().toString()
    private val dbName = "sync-test-" + id + ".db"
    private val resolver get() = app.contentResolver
    private val folder = ScreenshotFolder(app,Uri.parse("content://com.android.externalstorage.documents/tree/primary%3APictures%2FScreenshots"))

    private fun picture(): File {
        val dir = File(app.cacheDir,"scan-camera").apply { mkdirs() }
        val file = File(dir,"Screenshot-" + id + ".png")
        val image = Bitmap.createBitmap(740,1320,Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.rgb(19,20,23))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 78f }
        canvas.drawText("Pocket to Sift",60f,190f,paint)
        paint.textSize = 36f
        paint.color = Color.rgb(255,132,66)
        canvas.drawText("Screenshot 324",60f,266f,paint)
        file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,it)) }
        image.recycle()
        return file
    }

    private fun local(file: File) = LocalShot(FileProvider.getUriForFile(app,app.packageName + ".fileprovider",file),
        file.length(),file.lastModified(),"png")

    @Test fun aSavedPairingImageCanBeReadFromAndroidFiles() {
        val text = "pocket-sift:1:" + "a".repeat(43) + ":" + "b".repeat(43) + ":51822:192.168.1.6"
        val (pixels, side) = requireNotNull(QrMatrix.of(text)).toPixels(2000)
        val code = Bitmap.createBitmap(pixels,side,side,Bitmap.Config.ARGB_8888)
        val file = File(File(app.cacheDir,"scan-camera").apply { mkdirs() },"Pair-" + id + ".png")
        try {
            file.outputStream().use { assertTrue(code.compress(Bitmap.CompressFormat.PNG,100,it)) }
            val decoded = readPairingImage(app,local(file).uri)
            assertEquals(text,decoded)
            assertEquals(51822,Invitation.read(requireNotNull(decoded)).link.addresses.single().port)
        } finally { code.recycle(); file.delete() }
    }

    @Test fun macSyncCanRunAsAnUnmeteredJobAndBeTurnedOff() {
        val jobs = app.getSystemService(android.app.job.JobScheduler::class.java)
        try {
            assertTrue(ScreenshotSyncJob.schedule(app,true,folder.children))
            val spec = requireNotNull(jobs.getPendingJob(ScreenshotSyncJob.PERIODIC))
            assertTrue(spec.isPeriodic)
            assertTrue(spec.isPersisted)
            assertEquals("dev.dheeraj.pocket.sync.ScreenshotSyncJob",spec.service.className)
            assertTrue(requireNotNull(jobs.getPendingJob(ScreenshotSyncJob.CHANGED)).triggerContentUris!!.isNotEmpty())
        } finally { ScreenshotSyncJob.schedule(app,false,null) }
        assertNull(jobs.getPendingJob(ScreenshotSyncJob.PERIODIC))
        assertNull(jobs.getPendingJob(ScreenshotSyncJob.CHANGED))
    }

    @Test fun selectsScreenNamesButNotCameraPhotosInMixedFolders() {
        for (name in listOf("Screenshots","Screenshot_2026-12-09.png","Screen Shot.jpg","Screenshot-9.png","截屏 1.png"))
            assertTrue(ScreenshotFolder.isCaptureName(name))
        for (name in listOf("IMG_20260901.jpeg","Pictures","DSC023.jpg",".hidden.png","Trip.jpg"))
            assertFalse(ScreenshotFolder.isCaptureName(name))
    }

    @Test fun receiptsAndGallerySurviveRestartsWithoutDuplicatingBytes() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val file = picture()
        val phone = local(file)
        val shot = Shot(1,file.inputStream().use { Shot.hash(it).first },file.length().toInt(),phone.date,"png")
        var saved: Uri? = null
        try {
            val uri = folder.publish(shot,file) {}
            saved = uri
            assertEquals(shot.hash,resolver.openInputStream(uri)!!.use { Shot.hash(it).first })
            assertEquals(uri,folder.existing(shot) {})
            ShotLedger(app,dbName).useLedger { db ->
                db.stamp(phone,shot)
                db.note("Mac A",shot,1,uri)
                db.note("Mac A",shot,1,uri)
            }
            ShotLedger(app,dbName).useLedger { db ->
                assertEquals(shot.hash, db.cachedBatch(listOf(phone))[phone.uri.toString()])
                assertTrue(db.cachedBatch(listOf(phone.copy(date=phone.date+1))).isEmpty())
                assertEquals(setOf(shot.hash),db.known("Mac A",listOf(shot.hash)))
                assertTrue(db.known("Mac B",listOf(shot.hash)).isEmpty())
                assertEquals(0 to 1,db.totals("Mac A"))
                assertEquals(uri,db.recent("Mac A").single().uri)
                db.hide(uri)
                assertTrue(db.recent("Mac A").isEmpty())
                assertEquals(setOf(shot.hash),db.known("Mac A",listOf(shot.hash)))
            }
        } finally {
            saved?.let { resolver.delete(it,null,null) }
            app.deleteDatabase(dbName)
            file.delete()
        }
    }

    @Test fun rejectedAndInterruptedCopiesNeverAppearInPhotos() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val file = picture()
        val shot = Shot(1,file.inputStream().use { Shot.hash(it).first },file.length().toInt(),file.lastModified(),"png")
        try {
            val wrong = runCatching { folder.publish(shot.copy(format="jpg"),file) {} }
            assertEquals(SyncIssue.Invalid,(wrong.exceptionOrNull() as SyncFailure).issue)
            val stopped = runCatching { folder.publish(shot,file) { throw IOException("Cancelled") } }
            assertTrue(stopped.isFailure)
            assertNull(folder.existing(shot) {})
        } finally { file.delete() }
    }

    /** Optional real-device interoperability test. Use the disposable Sift test host on the Mac. */
    @Test fun roundTripWithNativeSift() {
        val raw = InstrumentationRegistry.getArguments().getString("siftTestCode").orEmpty()
        assumeTrue("Run with a disposable Sift host on the emulator’s Mac",raw.isNotEmpty())
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val code = Invitation.read(raw)
        val link = code.link
        require(link.addresses.single().host == "10.0.2.2")
        val badPin = SiftLink("A".repeat(43),link.access,link.addresses)
        val error = runCatching { SiftWire.open(badPin).close() }.exceptionOrNull()
        assertEquals(SyncIssue.Identity,(error as SyncFailure).issue)
        val file = picture()
        val phone = local(file)
        val listing = FolderListing(listOf(phone,phone))
        val shot = Shot(0,file.inputStream().use { Shot.hash(it).first },file.length().toInt(),file.lastModified(),"png")
        val db = ShotLedger(app,dbName)
        try {
            SiftWire.open(link).use { wire ->
                wire.authenticate(link,code.secret,"Pocket review")
                assertEquals(setOf(shot.hash),wire.missing(listOf(shot.hash)))
                assertTrue(runCatching { wire.put(shot,ByteArrayInputStream(byteArrayOf(42))) }.isFailure)
            }
            val again = runCatching {
                SiftWire.open(link).use { it.authenticate(link,code.secret) }
            }.exceptionOrNull()
            assertEquals(SyncIssue.Denied,(again as SyncFailure).issue)
            val transfer = CopyScreenshots(app,folder,db,link.pin,{}, {})
            SiftWire.open(link).use { wire ->
                wire.authenticate(link)
                assertEquals(setOf(shot.hash),wire.missing(listOf(shot.hash)))
                val mac = wire.list(0).first.single()
                assertEquals(CopyStats(1,1,0),transfer.exchange(wire,listing,pull=true))
                val saved = db.recent(link.pin).single()
                assertEquals(mac.hash,resolver.openInputStream(saved.uri)!!.use { Shot.hash(it).first })
            }
            // The Mac test host restarts the listener after indexing the incoming screenshot.
            val end = System.currentTimeMillis() + 18_000L
            var repeated = false
            do {
                try {
                    SiftWire.open(link).use { wire ->
                        wire.authenticate(link)
                        if (wire.list(0).first.size != 2) throw IOException("Waiting for Sift to relaunch")
                        assertTrue(wire.missing(listOf(shot.hash)).isEmpty())
                        assertEquals(CopyStats(),transfer.exchange(wire,listing,pull=true))
                    }
                    repeated = true
                } catch (e: IOException) {
                    if (System.currentTimeMillis() >= end) throw e
                    Thread.sleep(400)
                }
            } while (!repeated)
            assertEquals(1 to 1,db.totals(link.pin))
            SiftWire.open(link).use { wire ->
                wire.authenticate(link)
                assertTrue(wire.changedSince(requireNotNull(wire.version)))
            }
            SiftWire.open(link).use { wire -> wire.authenticate(link); wire.forget() }
        } finally {
            db.recent(link.pin).forEach { resolver.delete(it.uri,null,null) }
            db.close()
            app.deleteDatabase(dbName)
            file.delete()
        }
    }
}
