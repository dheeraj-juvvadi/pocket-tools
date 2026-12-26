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
