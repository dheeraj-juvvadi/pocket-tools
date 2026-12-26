package dev.dheeraj.pocket.sync

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaCatalogAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "media-test-" + UUID.randomUUID() + ".db"
    private val slot = "test"
    private fun make(i: Int): MediaOrigin {
        val movie = i % 2 == 0
        val data = MediaEntry(token(digest("object" + i)),if (movie) "Trip " + i + ".mov" else "Photo " + i + ".heic",
            if (movie) "video" else "photo",i * 4096L,System.currentTimeMillis() - i * 1000L)
        return MediaOrigin(data,Uri.parse("content://test/" + i))
    }

    @Test fun previewUpgradeAddsBothOptionalAddressesWithoutLosingExistingRows() {
        for (version in listOf(5,6,7)) {
            try {
                app.openOrCreateDatabase(name,0,null).use { db ->
                    // Install the historical schema including the columns used by the search backfill.
                    db.execSQL("""CREATE TABLE media_remote(slot TEXT NOT NULL,id TEXT NOT NULL,seq INTEGER NOT NULL,
                        name TEXT NOT NULL,kind TEXT NOT NULL,size INTEGER NOT NULL,stamp INTEGER NOT NULL,gone INTEGER NOT NULL,
                        image BLOB,preview INTEGER NOT NULL DEFAULT 0,wanted INTEGER NOT NULL DEFAULT 0,
                        offset INTEGER NOT NULL DEFAULT 0,saved TEXT,PRIMARY KEY(slot,id))""")
                    db.execSQL("""CREATE TABLE media_origins(seq INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT NOT NULL UNIQUE,
                        uri TEXT NOT NULL,name TEXT NOT NULL,kind TEXT NOT NULL,size INTEGER NOT NULL,
                        stamp INTEGER NOT NULL,gone INTEGER NOT NULL DEFAULT 0)""")
                    db.execSQL("CREATE TABLE media_terms(slot TEXT NOT NULL,id TEXT NOT NULL,words TEXT NOT NULL,PRIMARY KEY(slot,id))")
                    db.execSQL("CREATE TABLE media_bulk(slot TEXT PRIMARY KEY)")
                    if (version>=6) db.execSQL("ALTER TABLE media_remote ADD COLUMN album TEXT")
                    if (version>=7) db.execSQL("ALTER TABLE media_remote ADD COLUMN detail TEXT")
                    db.execSQL("INSERT INTO media_bulk VALUES('test')")
                    db.execSQL("""INSERT INTO media_remote(slot,id,seq,name,kind,size,stamp,gone,saved)
                        VALUES('test','old',3,'Screenshot Barcelona.png','photo',4806,1781111000000,0,'content://test/kept')""")
                    db.execSQL("INSERT INTO media_terms VALUES('test','old','orange ceramics')")
                    db.version=version
                }
                ShotLedger(app,name).useLedger { store ->
                    val migrated=MediaCatalog(store.readableDatabase,slot,screenLimit=0)
                    assertFalse(migrated.counts().bulk)
                    assertTrue(migrated.shelf(true,"",null,5).items.isEmpty())
                    assertEquals(1,migrated.ranked("ceramic",true,null,5,0,PhotoHints(emptyMap()),PhotoAnswer()).count)
                    store.readableDatabase.rawQuery("SELECT saved,album,detail FROM media_remote",null).use {
                        assertTrue(it.moveToFirst())
                        assertEquals("content://test/kept",it.getString(0))
                        assertTrue(it.isNull(1) && it.isNull(2))
                    }
                }
            } finally { app.deleteDatabase(name) }
        }
    }

    @Test fun automaticShelfKeepsItsCapAcrossImportsAndNeverRequestsOriginals() {
        try {
            ShotLedger(app,name).useLedger { store ->
                val db=store.writableDatabase
                val all=(1..50).map { i ->
                    MediaEntry(token(digest("Screenshot"+i)),(if(i%2==1) "Screen Shot " else "Screenshot_")+i+".png",
                        "photo",306,1780100000000L+i*1000,i.toLong(),image=byteArrayOf(3,4))
                }+make(700).item.copy(seq=51L)
                val catalog=MediaCatalog(db,slot)
                catalog.ingest(all)
                val regular=catalog.shelf(true,"",null,100)
                assertEquals(26,regular.count)
                assertEquals(26,catalog.days(true,null).sumOf { it.second })
                assertEquals(25,regular.items.count { it.item.image!=null })
                assertEquals(0,catalog.requests().size)
                assertEquals(0,catalog.counts().saved)
                assertEquals(50,catalog.shelf(true,"screenshots",null,100).count)
                for (limit in listOf(100,50,25,10,0)) {
                    val limited=MediaCatalog(db,slot,screenLimit=limit)
                    limited.trimPreviews()
                    assertEquals(minOf(50,limit)+1,limited.shelf(true,"",null,100).count)
                    assertEquals(1,limited.shelf(true,"",true,50).count)
                    assertEquals(minOf(50,limit),limited.days(true,false).sumOf { it.second })
                    assertTrue(limited.requests().isEmpty())
                }
                assertEquals(0,catalog.shelf(true,"screenshots",null,100).items.count { it.item.image!=null })
                assertEquals(51,catalog.counts().mac)
                assertNotNull(catalog.tile(all.first().id))
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun searchMaintainsRankScopeAndWithdrawals() {
        try {
            ShotLedger(app,name).useLedger { store ->
                val db=store.writableDatabase
                val catalog=MediaCatalog(db,slot)
                val hints=PhotoHints(mapOf("sea" to listOf("beach","ocean")))
                val rows=listOf(make(1).item.copy(seq=1,words="garden red flower"),
                    make(3).item.copy(seq=2,words="red umbrella beach mountain"),
                    make(5).item.copy(seq=3,words="blue ocean beach"))
                catalog.ingest(rows)
                MediaCatalog(db,"other").ingest(listOf(make(7).item.copy(seq=4,words="red beach")))
                fun search(q:String,mac:Boolean=true,answer:PhotoAnswer=PhotoAnswer()) =
                    catalog.ranked(q,mac,null,20,0,hints,answer)
                assertEquals(rows[1].id,search("red beach").items.first().item.id)
                assertEquals(2,search("sea").count)
                assertEquals(2,search("beach").count)
                assertEquals(0,search("red beach",false).count)
                assertEquals(0,search("unknown").count)
                assertEquals(rows[2].id,search("unknown",answer=PhotoAnswer(listOf(rows[2].id))).items.single().item.id)
                catalog.ingest(listOf(rows[1].copy(seq=6,gone=true,words=null)))
                catalog.ingest(listOf(rows[1]))
                assertEquals(1,search("beach").count)
                assertEquals(0,search("umbrella").count)
                catalog.reconcile { it(make(2).copy(item=make(2).item.copy(name="Moonlight walk.mov"))) }
                assertEquals(1,search("moonlight",false).count)
                catalog.reconcile { }
                assertEquals(0,search("moonlight",false).count)
                catalog.clear()
                assertEquals(0,search("red").count)
                assertEquals(1,MediaCatalog(db,"other").ranked("red",true,null,4,0,hints,PhotoAnswer()).count)
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun fullScreenDimensionsAndClipRangeReadsAreBounded() {
        val bitmap=Bitmap.createBitmap(2080,970,Bitmap.Config.ARGB_8888)
        val output=ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG,88,output)
        bitmap.recycle()
        val bytes=output.toByteArray()
        assertFalse(AlbumRef.picture(bytes))
        assertTrue(AlbumRef.picture(bytes,fullScreen=true))
        val image=checkNotNull(decodePreview(bytes,2560))
        assertEquals(2080,image.width)
        assertTrue(checkNotNull(decodePreview(bytes,460)).width<=460)
        ClipSource(bytes).use { src ->
            val buffer=ByteArray(64)
            assertEquals(23,src.readAt(bytes.size-23L,buffer,4,60))
            assertTrue(buffer.copyOfRange(4,27).contentEquals(bytes.copyOfRange(bytes.size-23,bytes.size)))
            assertEquals(-1,src.readAt(bytes.size.toLong(),buffer,0,64))
        }
    }

    @Test fun firstViewIsCoalescedThenCachedAsCiphertextAndRevocable() = runBlocking {
        val dir=File(app.cacheDir,"album-test-"+UUID.randomUUID())
        val reader=token("sv=2023-11-03&sp=r&spr=https&sr=c&sig=fictional".toByteArray())
        val qr="pocket-sift:2:"+token()+":"+token()+":34567::examplemac:pk-00112233445566:"+reader
        val link=requireNotNull(Invitation.read(qr).link.relay)
        val key=token()
        val plain="photo bytes".toByteArray()
        val blob=RelayPacket.seal(plain,key,"album/1/0")
        val raw="a1."+AlbumRef.digestOf(blob)+"."+key+".0."+blob.size
        val ref=requireNotNull(AlbumRef.parse(raw))
        val reads=AtomicInteger()
        val live=AlbumCache(dir,this,{link},{true}) { _,_,_ -> reads.incrementAndGet();delay(40);blob }
        try {
            val all=List(12) { async { live.read(link,ref) } }.awaitAll()
            assertTrue(all.all { it!=null && it.contentEquals(plain) })
            assertEquals(1,reads.get())
            assertArrayEquals(blob,File(dir,link.slot+"/"+ref.pack).readBytes())
            val offline=AlbumCache(dir,this,{link},{false}) { _,_,_ -> error("No network") }
            assertArrayEquals(plain,offline.read(link,ref))
            offline.clear()
            assertFalse(dir.exists())
            assertNull(offline.read(link,ref))
            ShotLedger(app,name).useLedger { store ->
                val media=MediaCatalog(store.writableDatabase,link.slot)
                val base=make(1).item.copy(seq=4L)
                media.ingest(listOf(base))
                val detail="a1."+token()+"."+token()+".0.390822"
                val fresh=base.copy(seq=5L,album=raw,detail=detail)
                assertFalse(fresh.copy(album=null).valid())
                assertFalse(fresh.copy(detail=detail+"#").valid())
                media.ingest(MediaCatalog.decode(MediaCatalog.encode(listOf(fresh))))
                media.ingest(listOf(base))
                assertEquals(raw,media.shelf(true,"",null,2).items.single().item.album)
                assertEquals(detail,media.shelf(true,"",null,2).items.single().item.detail)
                media.ingest(listOf(fresh.copy(seq=6L,gone=true,album=null,detail=null)))
                assertEquals(0,media.shelf(true,"",null,2).count)
            }
        } finally { live.clear();app.deleteDatabase(name) }
        Unit
    }

    @Test fun saveAllReusesOnlyScreenshotsReceivedFromThisMac() {
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val pin = "paired"
                val catalog = MediaCatalog(ledger.writableDatabase,slot,pin)
                val existing = Uri.parse("content://test/screenshot")
                val (hash,bytes) = Shot.hash(ByteArray(4096) { 13 }.inputStream())
                val shot = Shot(1,hash,bytes,System.currentTimeMillis(),"png")
                ledger.note(pin,shot,1,existing)
                val first = make(1)
                ledger.stamp(LocalShot(first.uri,first.item.size,first.item.date,"png"),shot)
                catalog.reconcile { emit -> emit(first) }
                val page = MediaCatalog.decode(MediaCatalog.encode(catalog.manifest().map { it.item }))
                assertEquals(hash,page.single().fingerprint)
                assertFalse(page.single().copy(fingerprint="/".repeat(43) + "%").valid())
                catalog.requestAll(true)
                catalog.ingest(page)
                assertEquals(existing,catalog.shelf(true,"",null,2).items.single().saved)
                assertEquals(0,catalog.counts().pending)
                val other = MediaCatalog(ledger.writableDatabase,"other","different")
                other.requestAll(true)
                other.ingest(page)
                assertEquals(1,other.counts().pending)
                catalog.sent("",page)
                catalog.reconcile { emit -> emit(make(2)) }
                assertTrue(catalog.hasWithdrawals())
                val removed = catalog.manifest(share=false).single().item
                assertTrue(removed.gone)
                assertEquals(first.item.id,removed.id)
                catalog.sent("",listOf(removed))
                assertFalse(catalog.hasWithdrawals())
                assertTrue(catalog.manifest(share=false).isEmpty())
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun stagedManifestsRecoverAcrossRestartsAndNeverDeletePeerCopies() {
        try {
            val origins = (1..600).map { make(it) }
            ShotLedger(app,name).useLedger { ledger ->
                val catalog = MediaCatalog(ledger.writableDatabase,slot)
                assertEquals(0,catalog.counts().local)
                catalog.reconcile { emit -> origins.forEach(emit) }
                assertEquals(600,catalog.counts().local)
                assertEquals(300,catalog.shelf(false,"today",true,120).count)
                val page = catalog.manifest().map { it.item }
                assertEquals(512,page.size)
                val first = page.first()
                assertNull(catalog.origin(first.id))
                val raw = MediaCatalog.encode(page)
                assertFalse(String(raw).contains("content://test"))
                catalog.ingest(MediaCatalog.decode(raw))
                assertEquals(512,catalog.counts().mac)
                assertEquals(256,catalog.shelf(true,"trip video",null,36).count)
                catalog.sent("cp/one",page)
                assertNotNull(catalog.origin(first.id))
                catalog.repair(setOf("acp/one"))
                assertEquals(88,catalog.manifest().size)
                catalog.repair(emptySet())
                assertEquals(512,catalog.manifest().size)
                catalog.sent("cp/one",page)
                catalog.confirm("cp/one")
                catalog.reconcile { emit -> origins.forEach(emit) }
                assertEquals(88,catalog.manifest().size)
                catalog.requestAll(true)
                assertEquals(512,catalog.counts().pending)
                catalog.request(first.id)
                catalog.requestAll(false)
                assertEquals(1,catalog.counts().pending)
                catalog.progress(first.id,2048,first.size)
            }
            ShotLedger(app,name).useLedger { ledger ->
                val catalog = MediaCatalog(ledger.writableDatabase,slot)
                val wanted = catalog.requests().single()
                assertEquals(2048L,wanted.offset)
                catalog.finished(wanted.item.id,Uri.parse("content://test/inbox"))
                catalog.reconcile { emit -> origins.drop(1).forEach(emit) }
                val withdrawn = catalog.manifest().map { it.item }.filter { it.gone }.single()
                assertEquals(wanted.item.id,withdrawn.id)
                assertNull(catalog.origin(withdrawn.id))
                catalog.ingest(listOf(withdrawn))
                catalog.ingest(listOf(wanted.item))
                assertEquals(1,catalog.counts().saved)
                assertEquals(0,MediaCatalog(ledger.readableDatabase,"other").counts().mac)
                catalog.clear()
                assertEquals(MediaCounts(),catalog.counts())
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun originalResumesInTheSameHiddenMediaStoreRowAndAppearsOnlyWhenComplete() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 29)
        val image = Bitmap.createBitmap(20,20,Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLUE)
        val stream = ByteArrayOutputStream()
        image.compress(Bitmap.CompressFormat.JPEG,92,stream)
        image.recycle()
        val original = stream.toByteArray().copyOf((MediaRange.LENGTH*2 + 1439).toInt())
        for (i in stream.size() until original.size) original[i] = (i % 251).toByte()
        val item = MediaEntry(token(),"Pocket test resume.jpg","photo",original.size.toLong(),System.currentTimeMillis(),3)
        val partial = app.getSharedPreferences("sift-partial",0)
        val saved = slot + "/" + item.id
        var uri: Uri? = null
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val catalog = MediaCatalog(ledger.writableDatabase,slot)
                catalog.ingest(listOf(item))
                catalog.request(item.id)
                val receiver = MediaReceiver(app,catalog)
                val query = MediaRange(item.id,0L)
                val data = MediaRange.encode(item.size,original.copyOfRange(0,MediaRange.LENGTH.toInt()))
                assertThrows(IllegalArgumentException::class.java) { receiver.accept(data.copyOf(data.size-1),query,item) }
                assertEquals(0L,catalog.requests().single().offset)
                assertEquals(MediaRange.LENGTH,receiver.accept(data,query,item))
                uri = Uri.parse(requireNotNull(partial.getString(saved,null)))
                app.contentResolver.query(requireNotNull(uri),arrayOf("is_pending"),null,null,null)!!.use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1,it.getInt(0))
                }
            }
            ShotLedger(app,name).useLedger { ledger ->
                val catalog = MediaCatalog(ledger.writableDatabase,slot)
                val receiver = MediaReceiver(app,catalog)
                val pending = catalog.requests().single()
                assertEquals(MediaRange.LENGTH,receiver.recover(pending))
                val offset = pending.offset.toInt()
                val data = MediaRange.encode(item.size,original.copyOfRange(offset,offset*2))
                assertEquals(2*MediaRange.LENGTH,receiver.accept(data,MediaRange(item.id,offset.toLong()),item))
                val last = MediaRange.encode(item.size,original.copyOfRange(offset*2,original.size))
                assertNull(receiver.accept(last,MediaRange(item.id,2*offset.toLong()),item))
                assertEquals(uri,catalog.shelf(true,"",null,5).items.single().saved)
                assertNull(partial.getString(saved,null))
                assertArrayEquals(original,app.contentResolver.openInputStream(requireNotNull(uri))!!.use { it.readBytes() })
                app.contentResolver.query(requireNotNull(uri),arrayOf("is_pending"),null,null,null)!!.use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0,it.getInt(0))
                }
                assertTrue(catalog.requests().isEmpty())
            }
        } finally {
            val target = uri ?: partial.getString(saved,null)?.let(Uri::parse)
            target?.let { app.contentResolver.delete(it,null,null) }
            partial.edit().remove(saved).commit()
            app.deleteDatabase(name)
        }
    }

    @Test fun legacyGalleryPublishesOnlyCompletedMedia() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT == 28)
        val test = InstrumentationRegistry.getInstrumentation()
        test.uiAutomation.grantRuntimePermission(app.packageName,android.Manifest.permission.READ_EXTERNAL_STORAGE)
        test.uiAutomation.grantRuntimePermission(app.packageName,android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val image = Bitmap.createBitmap(30,40,Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        image.eraseColor(Color.RED)
        image.compress(Bitmap.CompressFormat.JPEG,87,output)
        image.recycle()
        val raw = output.toByteArray()
        val entry = MediaEntry(token(),"Pocket test.jpg","photo",raw.size.toLong(),System.currentTimeMillis(),1)
        var result: Uri? = null
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val media = MediaCatalog(ledger.writableDatabase,slot)
                val receiver = MediaReceiver(app,media)
                media.ingest(listOf(entry))
                media.request(entry.id)
                val packet = MediaRange.encode(entry.size,raw)
                assertNull(receiver.accept(packet,MediaRange(entry.id,0),entry))
                result = requireNotNull(media.shelf(true,"",null,10).items.single().saved)
                assertArrayEquals(raw,app.contentResolver.openInputStream(requireNotNull(result))!!.use { it.readBytes() })
                assertTrue(media.requests().isEmpty())
            }
        } finally {
            result?.let { app.contentResolver.delete(it,null,null) }
            app.deleteDatabase(name)
        }
    }

    @Test fun malformedAndStaleFilesCannotChangeTheIndex() {
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val catalog = MediaCatalog(ledger.writableDatabase,slot)
                val video = make(2).item.copy(seq=1L)
                val invalid = video.copy(name="../../a.mp4")
                assertThrows(IllegalArgumentException::class.java) { catalog.ingest(listOf(video,invalid)) }
                assertEquals(0,catalog.counts().mac)
                catalog.ingest(listOf(video.copy(seq=3L,gone=true)))
                catalog.ingest(listOf(video))
                assertEquals(0,catalog.counts().mac)
                catalog.ingest(listOf(video.copy(seq=4L,words="red building beach boat sea")))
                assertEquals(1,catalog.shelf(true,"red boat",null,6).count)
                assertEquals(0,catalog.shelf(true,"green boat",null,6).count)
                assertEquals(1,catalog.counts().mac)
                assertFalse(video.copy(name="File.apk").valid())
                assertFalse(video.copy(name="File.jpg").valid())
                assertFalse(video.copy(size=Long.MAX_VALUE).valid())
                assertFalse(video.copy(id="../escape").valid())
            }
        } finally { app.deleteDatabase(name) }
    }
}
