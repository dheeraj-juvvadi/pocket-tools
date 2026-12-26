package dev.dheeraj.pocket.sync

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaPagingAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val name = "paging-" + UUID.randomUUID() + ".db"
    private val slot = "synthetic"

    @After fun removeFixture() { app.deleteDatabase(name) }

    private fun entry(i: Int): MediaEntry {
        val movie = i % 3 == 0
        val label = if (i % 2 == 0) "Screenshot_" else "Camera_"
        return MediaEntry(i.toString().padStart(43,'0'),label+i+if (movie) ".mov" else ".jpg",
            if (movie) "video" else "photo",if (i % 7 == 0) -1L else i*100L,
            (i%11)*3_000_000_000L,i.toLong())
    }

    @Test fun pagesKeepTheGlobalScreenshotCapBeforeFilteringAndBreakTiesById() {
        ShotLedger(app,name).useLedger { ledger ->
            val db = ledger.writableDatabase
            val all = (1..260).map(::entry)
            val catalog = MediaCatalog(db,slot)
            catalog.ingest(all.reversed())
            MediaCatalog(db,"other").ingest(all.take(8))
            for (i in 1..2) catalog.finished(entry(i).id,Uri.parse("content://synthetic/"+i))
            catalog.ingest((1..4).map { entry(it).copy(seq=500L,gone=true) })
            catalog.request(entry(6).id)
            val order = compareByDescending<MediaEntry> { it.date }.thenBy { it.id }
            // A saved, withdrawn regular item stays visible. A withdrawn screenshot loses its slot.
            val regular = all.filter { it.seq%2 == 1L && it.seq != 3L }
            val screens = all.filter { it.seq%2 == 0L && it.seq > 4L }.sortedWith(order)
            assertEquals(MediaCounts(mac=258,saved=2,pending=1),catalog.counts())
            for (cap in listOf(0,10,25,50,100,200)) {
                val limited = MediaCatalog(db,slot,screenLimit=cap)
                for (video in listOf(null,false,true)) {
                    val visible = (regular+screens.take(minOf(cap,100))).sortedWith(order)
                        .filter { video == null || (it.kind == "video") == video }
                    assertEquals(visible.groupBy { it.date }.map { it.key to it.value.size },limited.days(true,video))
                    for (offset in listOf(-1,1,19,101,visible.size-5,visible.size,Int.MAX_VALUE)) {
                        val page = limited.shelf(true,"  ",video,17,offset)
                        assertEquals(visible.size,page.count)
                        assertEquals(visible.count { it.kind == "video" },page.videos)
                        assertEquals(visible.sumOf { maxOf(0L,it.size) },page.bytes)
                        assertEquals(1,page.pending)
                        assertEquals(2,page.saved)
                        assertEquals(visible.drop(maxOf(0,offset)).take(17).map { it.id },page.items.map { it.item.id })
                    }
                }
            }
            catalog.progress(entry(7).id,0,3333)
            assertEquals(regular.sumOf { maxOf(0L,it.size) }+3333L,MediaCatalog(db,slot,screenLimit=0)
                .shelf(true,"",null,1).bytes)
            catalog.clear()
            assertEquals(MediaCounts(),catalog.counts())
            assertEquals(8,MediaCatalog(db,"other").counts().mac)
        }
    }

    @Test fun deepPageOfAnUndatedImportAndScreenshotOnlyPage() {
        ShotLedger(app,name).useLedger { ledger ->
            val db = ledger.writableDatabase
            val catalog = MediaCatalog(db,slot,screenLimit=10)
            val screens = (1..30).map { entry(it*2).copy(date=0) }
            catalog.ingest(screens.reversed())
            assertEquals(screens.take(10).drop(5).map { it.id },
                catalog.shelf(true,"",null,144,5).items.map { it.item.id })
            val regular = (1..300).map { entry(it*2-1).copy(date=0) }
            catalog.ingest(regular.reversed())
            val ordered = (regular+screens.take(10)).sortedBy { it.id }
            assertEquals(ordered.takeLast(17).map { it.id },
                catalog.shelf(true,"",null,144,ordered.size-17).items.map { it.item.id })
        }
    }

    @Test fun originReissueRemovalAndRollbackKeepExactTotals() {
        ShotLedger(app,name).useLedger { ledger ->
            val db = ledger.writableDatabase
            val catalog = MediaCatalog(db,slot)
            val rows = (1..35).map { MediaOrigin(entry(it),Uri.parse("content://synthetic/"+it)) }
            catalog.reconcile { emit -> rows.forEach(emit) }
            db.execSQL("""INSERT OR REPLACE INTO media_origins(id,uri,name,kind,size,stamp)
                SELECT id,uri,name,kind,size,stamp FROM media_origins WHERE gone=0""")
            assertEquals(rows.size,catalog.counts().local)
            db.beginTransaction()
            try {
                db.delete("media_origins",null,null)
                assertEquals(0,catalog.counts().local)
            } finally { db.endTransaction() }
            assertEquals(rows.size,catalog.counts().local)
            catalog.reconcile { emit -> rows.drop(6).forEach(emit) }
            val expected = rows.drop(6).sortedWith(compareByDescending<MediaOrigin> { it.item.date }.thenBy { it.item.id })
            val page = catalog.shelf(false,"",null,9,14)
            assertEquals(expected.size,page.count)
            assertEquals(expected.drop(14).take(9).map { it.uri },page.items.map { it.local })
            catalog.reconcile { emit -> rows.forEach(emit) }
            assertEquals(rows.count { it.item.kind=="video" },catalog.shelf(false,"",true,1).count)
        }
    }

    @Test fun upgradeFromNineBackfillsWithoutChangingRowsOrRequests() {
        app.openOrCreateDatabase(name,0,null).use { db ->
            db.execSQL("""CREATE TABLE media_origins(seq INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT NOT NULL UNIQUE,
                uri TEXT NOT NULL,name TEXT NOT NULL,kind TEXT NOT NULL,size INTEGER NOT NULL,stamp INTEGER NOT NULL,
                gone INTEGER NOT NULL DEFAULT 0)""")
            db.execSQL("""CREATE TABLE media_remote(slot TEXT NOT NULL,id TEXT NOT NULL,seq INTEGER NOT NULL,
                name TEXT NOT NULL,kind TEXT NOT NULL,size INTEGER NOT NULL,stamp INTEGER NOT NULL,gone INTEGER NOT NULL,
                image BLOB,preview INTEGER NOT NULL DEFAULT 0,wanted INTEGER NOT NULL DEFAULT 0,
                offset INTEGER NOT NULL DEFAULT 0,saved TEXT,album TEXT,detail TEXT,shot INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(slot,id))""")
            db.execSQL("CREATE TABLE media_bulk(slot TEXT PRIMARY KEY)")
            MediaCatalog.installCovers(db)
            db.execSQL("INSERT INTO media_origins VALUES(7,'local','content://synthetic/7','a.mov','video',90,55,0)")
            db.execSQL("INSERT INTO media_bulk VALUES('synthetic')")
            db.execSQL("""INSERT INTO media_remote(slot,id,seq,name,kind,size,stamp,gone,wanted,offset,saved,shot)
                VALUES('synthetic','kept',4,'a.jpg','photo',80,10,1,0,80,'content://synthetic/4',0),
                      ('synthetic','active',5,'b.mov','video',100,11,0,2,23,NULL,0),
                      ('synthetic','screen',6,'Screenshot.png','photo',40,12,0,0,0,NULL,1)""")
            db.version = 9
        }
        ShotLedger(app,name).useLedger { ledger ->
            val catalog = MediaCatalog(ledger.writableDatabase,slot,screenLimit=0)
            assertEquals(MediaCounts(1,3,1,1,true),catalog.counts())
            val page = catalog.shelf(true,"",null,10)
            assertEquals(listOf("active","kept"),page.items.map { it.item.id })
            assertEquals(180L,page.bytes)
            assertEquals(23L,page.items.first().offset)
            assertEquals(7L,catalog.shelf(false,"",null,1).items.single().item.seq)
            catalog.unavailable("active")
            assertEquals(0,catalog.counts().pending)
        }
    }

    @Test fun measureGallery() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("measureGallery") == "true")
        val records = 157_000
        ShotLedger(app,name).useLedger { ledger ->
            ledger.writableDatabase.execSQL("""INSERT INTO media_remote(slot,id,seq,name,kind,size,stamp,gone,shot)
                WITH RECURSIVE numbers(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM numbers WHERE i<$records)
                SELECT 'synthetic',printf('%043d',i),i,CASE WHEN i%13=0 THEN 'Screenshot.jpg'
                    WHEN i%5=0 THEN 'Clip.mov' ELSE 'Camera.jpg' END,
                    CASE WHEN i%13<>0 AND i%5=0 THEN 'video' ELSE 'photo' END,1000+i,
                    1780000000000-(i/4)*7200000,0,i%13=0 FROM numbers""")
        }
        val total = records-records/13+25
        ShotLedger(app,name).useLedger { ledger ->
            for (offset in listOf(0,48,total/2,total-144,total-12,0)) {
                val start = SystemClock.elapsedRealtimeNanos()
                val page = MediaCatalog(ledger.readableDatabase,slot).shelf(true,"",null,144,offset)
                val micros = (SystemClock.elapsedRealtimeNanos()-start)/1000
                assertEquals(total,page.count)
                assertEquals(minOf(144,total-offset),page.items.size)
                assertTrue(page.items.zipWithNext().all { (a,b) ->
                    a.item.date > b.item.date || a.item.date == b.item.date && a.item.id < b.item.id
                })
                val result = "records=$records count=${page.count} offset=$offset rows=${page.items.size} us=$micros"
                Log.i("MediaPaging",result)
                instrumentation.sendStatus(0,Bundle().apply { putString("stream","\n"+result+"\n") })
            }
        }
    }
}
