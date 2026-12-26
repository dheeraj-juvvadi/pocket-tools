package dev.dheeraj.pocket.sync

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneDigestAndroidTest {
    @Test fun acknowledgementIsAtomicReissuesOnlyLiveRevisionsAndSurvivesOptOut() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "digest-" + UUID.randomUUID() + ".db"
        val slot = "a".repeat(32)
        val job = token()
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                val catalog = MediaCatalog(db,slot)
                val digest = PhoneDigest(app,db)
                digest.clear(null,null)
                val origins = (1..26).map { n ->
                    MediaOrigin(MediaEntry(token(),"Photo " + n + ".jpg","photo",900L,1000L + n),
                        Uri.parse("content://fixture/" + n))
                }
                catalog.reconcile { emit -> origins.forEach(emit) }
                val batch = digest.candidates(1000L,10)
                assertEquals(24,batch.size)
                val live = batch[0].item
                val gone = batch[1].item
                val replaced = batch[2].item
                val outside = origins.first().item
                val revisions = JSONObject().put(live.id,live.seq).put(gone.id,gone.seq).put(replaced.id,replaced.seq)
                db.execSQL("INSERT INTO phone_digest(slot,job,created,revisions,key_id,cap) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(slot,job,1000L,revisions.toString(),token(),10))
                catalog.sent("page",catalog.manifest().map { it.item })
                catalog.reconcile { emit -> origins.filter { it.item.id !in setOf(gone.id,replaced.id) }.forEach(emit) }
                catalog.reconcile { emit -> origins.filter { it.item.id != gone.id }.forEach(emit) }
                val results = mapOf(live.id to "blue umbrella",gone.id to "withdrawn",
                    replaced.id to "replaced",outside.id to "unrequested").mapValues { PhoneCaption(it.value,3,"tall") }
                fun terms() = db.rawQuery("SELECT id FROM media_terms WHERE slot=''",null).use { rows ->
                    buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
                }
                digest.accept(slot,token(),results) {}
                digest.accept("b".repeat(32),job,results) {}
                assertTrue(terms().isEmpty())
                assertTrue(runCatching { digest.accept(slot,job,results) { error("Cancelled") } }.isFailure)
                assertTrue(terms().isEmpty())
                digest.accept(slot,job,results) {}
                assertEquals(setOf(live.id),terms())
                val sent = catalog.manifest().single { it.item.id == live.id }.item
                assertTrue(sent.seq > live.seq)
                assertEquals("blue umbrella",sent.words)
                assertEquals(3,sent.cover)
                assertEquals("tall",sent.shape)
                digest.accept(slot,job,results) {}
                assertEquals(sent.seq,catalog.manifest().single { it.item.id == live.id }.item.seq)
                digest.clear(null,null)
                assertEquals(setOf(live.id),terms())
                assertFalse(digest.candidates(1001L,10).any { it.item.id == live.id || it.item.id == gone.id })
                val found = catalog.ranked("umbrella",false,null,10,0,PhotoHints(emptyMap()),PhotoAnswer())
                assertEquals(live.id,found.items.single().item.id)
                assertEquals(3,found.items.single().item.cover)
                assertEquals("tall",found.items.single().item.shape)
                val paired = MediaCatalog(db, "b".repeat(32))
                paired.ingest(MediaCatalog.decode(MediaCatalog.encode(listOf(sent))))
                paired.ingest(listOf(sent.copy(seq=sent.seq-1,cover=0,shape="wide")))
                val received = paired.tile(live.id)!!.item
                assertEquals(3,received.cover)
                assertEquals("tall",received.shape)
                assertEquals(3,paired.ranked("umbrella",true,null,10,0,PhotoHints(emptyMap()),PhotoAnswer())
                    .items.single().item.cover)
            }
        } finally { app.deleteDatabase(name) }
    }
}
