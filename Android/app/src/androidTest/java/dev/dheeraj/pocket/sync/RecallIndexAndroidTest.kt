package dev.dheeraj.pocket.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.net.Uri
import dev.dheeraj.pocket.intelligence.ScreenshotVerb
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecallIndexAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "recall-test-" + UUID.randomUUID() + ".db"
    private val hash = Base64.getEncoder().encodeToString(digest("receipt"))
    private val video = Base64.getEncoder().encodeToString(digest("video"))

    private fun item(id: String, title: String, body: String, topic: String, kind: String = "screenshot") =
        JSONObject().put("hash",id).put("title",title).put("body",body).put("topic",topic).put("kind",kind)
            .put("revision",10L).put("date",System.currentTimeMillis()).put("colour","orange")
            .put("terms",JSONArray(listOf("paid","bill"))).put("starred",true).put("clips",JSONArray())

    @Test fun offlineUpgradeRepairsOnlyScreensAndAcceptsTheNextMacRevision() {
        val photo = Base64.getEncoder().encodeToString(digest("photo"))
        val body = "Now playing\nA distant light\n0:30\n-3:14"
        val stale = item(hash,"Portrait",body,"People").put("terms",JSONArray(listOf("people portrait","personalisation")))
        for (version in listOf(9,10)) try {
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                val rows = JSONArray().put(stale).put(item(photo,"Portrait","Family","People","photo"))
                    .put(item(video,"Portrait","Reunion","People","video"))
                RecallIndex.ingest(db,"mac",rows)
                // Reproduce the old persisted annotations independently of the new ingestion guard.
                db.execSQL("UPDATE capture_index SET topic='People' WHERE kind='screenshot'")
                db.execSQL("""UPDATE capture_words SET title='Portrait',topic='People',
                    terms='people portrait FACE personalisation screenshot' WHERE docid IN
                    (SELECT id FROM capture_index WHERE kind='screenshot')""")
                db.execSQL("DROP INDEX live_origin_uri")
                db.execSQL("DROP TRIGGER retire_origin_stamp")
                db.version = version
            }
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                val result = RecallIndex.find(db,"mac","")
                assertEquals(3,result.count)
                assertEquals(mapOf("People" to 2,"Screenshots" to 1),result.shelves.associate { it.name to it.count })
                val screen = result.items.single { it.hash==hash }
                assertEquals("Screenshots",screen.title)
                assertTrue(screen.starred)
                assertEquals(body,RecallIndex.details(db,"mac",screen).body)
                assertEquals(setOf(photo,video),RecallIndex.find(db,"mac","","People").items.map { it.hash }.toSet())
                for (word in listOf("people","portrait")) {
                    assertEquals(setOf(photo,video),RecallIndex.find(db,"mac",word).items.map { it.hash }.toSet())
                }
                assertEquals(hash,RecallIndex.find(db,"mac","personalisation").items.single().hash)
                assertEquals(0,RecallIndex.ingest(db,"mac",JSONArray().put(stale)))
                val revised = item(hash,"A distant light",body,"Music").put("revision",11)
                assertEquals(1,RecallIndex.ingest(db,"mac",JSONArray().put(revised)))
                assertEquals(0,RecallIndex.ingest(db,"mac",JSONArray().put(stale)))
                assertEquals("Music",RecallIndex.find(db,"mac","music").items.single().topic)
                assertTrue(RecallIndex.find(db,"mac","","Screenshots").items.isEmpty())

                // An older second Mac can still send that same hash for the first time.
                assertEquals(1,RecallIndex.ingest(db,"other",JSONArray().put(stale)))
                assertTrue(RecallIndex.find(db,"other","people").items.isEmpty())
                assertEquals("Screenshots",RecallIndex.find(db,"other","distant").items.single().topic)
                assertEquals("Music",RecallIndex.find(db,"mac","distant").items.single().topic)
            }
        } finally { app.deleteDatabase(name) }
    }

    private fun origin(n: Int, filename: String = "IMG_$n.png") = MediaOrigin(
        MediaEntry(token(digest("local-$n")),filename,"photo",200L,1000L*n),Uri.parse("content://fixture/$n"))

    private fun ShotLedger.link(origin: MediaOrigin,digest: String,bytes: Int = 200) {
        // A provider's modification date is independent of the gallery's capture date.
        stamp(LocalShot(origin.uri,bytes.toLong(),9000L,"png"),Shot(0,digest,bytes,9000L,"png"))
    }

    @Test fun staleVisualTagsCannotPutScreensBackInPeopleButExplicitOcrStillWorks() {
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                val catalog = MediaCatalog(db,"slot","mac")
                val screen = origin(1)
                val photo = origin(2,"People at lunch.png")
                val clip = origin(3,"Screenshot People.mov").let { it.copy(item=it.item.copy(kind="video")) }
                val all = listOf(screen,photo,clip)
                catalog.reconcile { emit -> all.forEach(emit) }
                ledger.link(screen,hash)
                val body = "Find people by name\nMusician profile"
                RecallIndex.ingest(db,"mac",JSONArray().put(item(hash,"People",body,"People")))
                for (origin in all) db.execSQL("INSERT INTO media_terms VALUES('',?,'people portrait')",arrayOf(origin.item.id))
                catalog.ingest(all.mapIndexed { i,entry ->
                    entry.item.copy(seq=i+1L,words="people portrait",name=if (i==0) "Screen Shot.png" else entry.item.name)
                })
                fun best(text: String,mac: Boolean = false,video: Boolean? = null) =
                    catalog.ranked(text,mac,video,10,0,PhotoHints(emptyMap()),PhotoAnswer())
                for (mac in listOf(false,true)) {
                    for (result in listOf(best("people",mac),catalog.shelf(mac,"people",null,10))) {
                        assertEquals(listOf(clip.item.id,photo.item.id),result.items.map { it.item.id })
                    }
                }
                assertEquals(screen.uri,best("people screenshots",video=false).items.single().local)
                assertEquals(screen.uri,best("musician").items.single().local)
                assertEquals(0,best("music").count)
                assertEquals(body,RecallIndex.details(db,"mac",RecallIndex.find(db,"mac","").items.single()).body)
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun rankedPhoneSearchCombinesTopicTitleOcrAndMetadataWithoutDuplicatingOrigins() {
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                val catalog = MediaCatalog(db,"slot","mac")
                val topic = origin(1)
                val title = origin(2)
                val ocr = origin(3)
                val filename = origin(4,"Music festival.png")
                val items = listOf(topic,title,ocr,filename)
                catalog.reconcile { emit -> items.forEach(emit) }
                val titleHash = Base64.getEncoder().encodeToString(digest("heading"))
                val ocrHash = Base64.getEncoder().encodeToString(digest("transcript"))
                ledger.link(topic,hash)
                ledger.link(title,titleHash)
                ledger.link(ocr,ocrHash)
                val rows = JSONArray().put(item(hash,"Blue room","My nocturne","Music"))
                    .put(item(titleHash,"Music","Favourite picks","Social"))
                    .put(item(ocrHash,"Live show","Café music on the terrace","Events","photo"))
                RecallIndex.ingest(db,"mac",rows)
                fun ranked(q: String,limit: Int = 10,offset: Int = 0,video: Boolean? = null) =
                    catalog.ranked(q,false,video,limit,offset,PhotoHints(emptyMap()),PhotoAnswer())
                assertEquals(listOf(topic.uri,title.uri,filename.uri,ocr.uri),ranked("music").items.map { it.local })
                val page = ranked("music",2,1)
                assertEquals(4,page.count)
                assertEquals(listOf(title.uri,filename.uri),page.items.map { it.local })
                assertEquals(listOf(topic.uri,title.uri),ranked("music screenshots").items.map { it.local })
                assertEquals(0,ranked("music",video=true).count)
                assertEquals(ocr.uri,ranked("cafe music").items.first().local)
                assertEquals(topic.uri,ranked("nocturne").items.single().local)
                assertEquals(title.uri,ranked("social").items.single().local)
                assertEquals(filename.uri,ranked("festival").items.single().local)
                assertEquals(ocr.uri,catalog.shelf(false,"cafe terrace",null,10).items.single().local)
                val replacement = item(hash,"Blue room","New comments","Social").put("revision",11)
                RecallIndex.ingest(db,"mac",JSONArray().put(replacement))
                assertEquals(0,RecallIndex.ingest(db,"mac",rows))
                assertEquals(0,ranked("nocturne").count)
                assertEquals(3,ranked("music").count)
                assertEquals(2,ranked("social").count)
                assertEquals(topic.uri,ranked("comments").items.single().local)
                ledger.clearIndex("mac")
                assertEquals(filename.uri,ranked("music").items.single().local)
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun phoneSearchNeedsTheCurrentPairAndLiveExactStampEvenWhenAUriIsReused() {
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                val current = MediaCatalog(db,"slot","mac")
                val other = MediaCatalog(db,"other","otherMac")
                val detached = MediaCatalog(db,"slot")
                val live = origin(1)
                val wrongSize = origin(2)
                val wrongHash = origin(3)
                val missing = origin(4)
                val entries = listOf(live,wrongSize,wrongHash,missing)
                current.reconcile { emit -> entries.forEach(emit) }
                ledger.link(live,hash)
                ledger.link(wrongSize,hash,201)
                ledger.link(wrongHash,video)
                ledger.link(origin(5),hash)
                RecallIndex.ingest(db,"mac",JSONArray().put(item(hash,"Nocturne","Lantern","Music")))
                RecallIndex.ingest(db,"otherMac",JSONArray().put(item(hash,"Meadow","Fireflies","Social")))
                fun checkBoth(catalog: MediaCatalog,word: String,vararg expected: Uri) {
                    val best = catalog.ranked(word,false,null,20,0,PhotoHints(emptyMap()),PhotoAnswer())
                    val recent = catalog.shelf(false,word,null,20)
                    for (result in listOf(best,recent)) {
                        assertEquals(word,expected.size,result.count)
                        assertEquals(word,expected.toList(),result.items.map { it.local })
                    }
                }
                checkBoth(current,"lantern",live.uri)
                checkBoth(other,"fireflies",live.uri)
                checkBoth(current,"fireflies")
                checkBoth(other,"nocturne")
                checkBoth(detached,"music")
                checkBoth(detached,"lantern")
                assertEquals(0,current.ranked("lantern",true,null,20,0,PhotoHints(emptyMap()),PhotoAnswer()).count)
                ledger.link(live,video)
                checkBoth(current,"lantern")
                ledger.link(live,hash)
                current.reconcile { emit -> entries.drop(1).forEach(emit) }
                checkBoth(current,"lantern")
                val reused = origin(6).copy(uri=live.uri)
                current.reconcile { it(reused) }
                checkBoth(current,"lantern")
                ledger.link(reused,hash)
                checkBoth(current,"lantern",reused.uri)
                ledger.retainSources(emptyList())
                checkBoth(current,"lantern")
                checkBoth(other,"fireflies")
                assertEquals(1,RecallIndex.find(db,"mac","lantern").items.size)
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun offlineSearchCanFindDatesAmountsPartialWordsTyposAndMomentsAfterReopening() {
        val first = item(hash,"Mango Café","Dinner on the balcony\nTotal ₹1,290.00\nPaid through UPI","Receipts")
        val second = item(video,"Workshop","Compressing the PDF to a smaller size","Study","video")
            .put("clips",JSONArray().put(JSONObject().put("time",3).put("text","intro"))
                .put(JSONObject().put("time",16).put("text","compressing the pdf")))
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                val rows = JSONArray().put(first).put(second)
                assertEquals(2,RecallIndex.ingest(db,"test",rows))
                assertEquals(0,RecallIndex.ingest(db,"test",rows))
                ledger.note("test",Shot(0,hash,100,10,"png"),1,Uri.parse("content://test/receipt"))
                assertEquals(0,RecallIndex.count(db,"other"))
            }
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                fun query(text: String) = RecallIndex.find(db,"test",text)
                assertEquals(2,query("today").items.size)
                assertEquals(1,query("orange screenshots").items.size)
                assertEquals(2,query("").shelves.size)
                for (q in listOf("receipt","₹1290","1290","dinn","cafe","UPI","receipt today","how much did I spend at mango")) {
                    val hit = query(q).items.firstOrNull()
                    assertEquals(q,hash,hit?.hash)
                    assertEquals("content://test/receipt",hit?.uri.toString())
                }
                assertEquals("Total · ₹1,290.00",query("how much did I spend at mango").items.single().preview)
                assertEquals("2,100",ReceiptValue.find("Total paid\n2,100\nThank you"))
                assertNull(ReceiptValue.find("Receipt #2100, 12 Jan"))
                assertTrue(RecallActions.from("Total paid\n2,100").any { it.verb==ScreenshotVerb.Amount && it.value=="2,100" })
                assertTrue(query("balcny").close)
                assertTrue(query("yesterday").items.isEmpty())
                assertEquals(16,query("video compress").items.first().time)
                assertTrue(query("blahblahblah").items.isEmpty())
                assertTrue(query("foo\") OR broken* (").items.isEmpty())
                assertEquals(1,RecallIndex.find(db,"test","","Study").items.size)
                assertEquals(1,RecallIndex.ingest(db,"test",JSONArray().put(first.put("revision",11).put("title","Revised café"))))
                assertEquals(hash,query("revised").items.single().hash)
                assertTrue(query("mango").items.isEmpty())
                val copy = RecallActions.from("PNR: VX326P\nTotal ₹250")
                assertTrue(copy.any { it.verb==ScreenshotVerb.Reference && it.value=="VX326P" })
                assertTrue(copy.any { it.verb==ScreenshotVerb.Amount && it.value=="₹250" })
                ledger.clearIndex("test")
                assertTrue(query("cafe").items.isEmpty())
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun switchingToPhotoAccessRetiresOldFolderLinksAndKeepsFullSearchText() {
        val old = Uri.parse("content://documents/tree/old/Screenshot.png")
        val now = Uri.parse("content://media/external/images/media/42")
        val shot = Shot(0,hash,200,1000,"png")
        val original = "6:40 LEI\nPocket\nAll your tools, tucked away."
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                ledger.note("mac",shot,-1)
                ledger.stamp(LocalShot(old,200,1000,"png"),shot)
                RecallIndex.ingest(db,"mac",JSONArray().put(item(hash,"Pocket",original,"Screenshots")))
                val current = LocalShot(now,200,1000,"png")
                ledger.stamp(current,shot)
                fun find() = RecallIndex.find(db,"mac","")
                assertEquals(now,find().items.single().uri)
                ledger.retainSources(listOf(current))
                val result = find()
                val row = result.items.single()
                assertEquals(now,row.uri)
                assertEquals(listOf(now),result.shelves.single().covers)
                assertEquals("All your tools, tucked away.",row.preview)
                assertEquals(original,RecallIndex.details(db,"mac",row).body)
                assertEquals("",RecallIndex.excerpt("street","** FJlll"))
                assertEquals("import Foundation",RecallIndex.excerpt("Sort.swift","Sort. swif t\nimport Foundation"))
                ledger.retainSources(listOf(current.copy(date=1001)))
                assertNull(find().items.single().uri)
                assertTrue(find().shelves.single().covers.isEmpty())
                assertEquals(1,find().count)
                assertEquals(setOf(hash),ledger.known("mac",listOf(hash)))
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun failedTransactionAndForgedPageNeverBecomeResults() {
        try {
            ShotLedger(app,name).useLedger { ledger ->
                val db = ledger.writableDatabase
                val row = item(hash,"Test","Order on my phone","Shopping")
                val bad = row.toString().let(::JSONObject).put("hash","invalid")
                assertThrows(Exception::class.java) { RecallIndex.ingest(db,"test",JSONArray().put(row).put(bad)) }
                assertEquals(0,RecallIndex.count(db,"test"))
                val reader = token("sv=2023-11-03&sp=r&spr=https&sr=c&sig=fictional".toByteArray())
                val qr = "pocket-sift:2:" + token() + ":" + token() + ":34567::examplemac:pk-00112233445566:" + reader
                val link = requireNotNull(Invitation.read(qr).link.relay)
                val bytes = JSONObject().put("version",1).put("documents",JSONArray().put(row)).toString().toByteArray()
                val entry = "i/" + RelayPacket(link).id(Shot.hash(bytes.inputStream()).first)
                val packet = RelayPacket.seal(bytes,link.content,link.slot + "/" + entry)
                assertEquals(1,RecallIndex.decode(packet,entry,link).second.length())
                packet[packet.lastIndex] = (packet.last().toInt() xor 1).toByte()
                assertThrows(Exception::class.java) { RecallIndex.decode(packet,entry,link) }
            }
        } finally { app.deleteDatabase(name) }
    }
}
