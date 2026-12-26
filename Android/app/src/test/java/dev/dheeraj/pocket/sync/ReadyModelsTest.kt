package dev.dheeraj.pocket.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReadyModelsTest {
    private val key=token()
    private fun seal(body: JSONObject,path: String="ready/1/view") =
        RelayPacket.seal(body.toString().toByteArray(),key,path)

    private fun card(id: Char)=JSONObject().put("id",id.toString().repeat(64)).put("title","Studio")
        .put("sender","Society").put("sources",JSONArray().put("Gmail")).put("quote","Upload a PDF CV by 28 December 2026.")
        .put("deadline","28 December 2026").put("form","").put("status","none").put("found",100)
        .put("needs",JSONArray().put(JSONObject().put("kind","resume").put("formats",JSONArray().put("pdf")).put("maxBytes",0)))

    @Test fun adaptiveHintsHaveSafeFallbacksAndLegacyDefaults() {
        val first=ReadyCard.from(card('a'))
        val other=ReadyCard.from(card('b').put("layout","form").put("primary","submit").put("focus",true)
            .put("dueDate","2026-12-28"))
        assertEquals("",first.dueDate)
        assertEquals("quote",other.layout)
        assertEquals("",other.primary)
        assertEquals("2026-12-28",other.dueDate)
        assertEquals("",ReadyCard.from(card('c').put("dueDate","2026-02-30")).dueDate)
        val ready=ReadyView(items=listOf(first,other))
        assertEquals(other,ready.ordered(true).first())
        assertEquals(first,ready.ordered(false).first())
    }

    @Test fun invalidCollectionCannotBlockARequest() {
        val valid=JSONObject().put("id","c".repeat(64)).put("title","Coorg trip").put("reason","Mentioned in Gmail")
            .put("layout","pair").put("keywords",JSONArray().put("coorg"))
        val body=JSONObject().put("version",1).put("items",JSONArray().put(card('a'))).put("updated",100)
            .put("checked",100).put("connected",JSONArray().put("Gmail")).put("stale",false)
            .put("collections",JSONArray().put(JSONObject(valid.toString()).put("layout","https://example.invalid")).put(valid))
        val bundle=ReadyBundle(key,emptyList(),emptySet())
        val result=ReadyView.read(bundle,seal(body),emptySet())
        assertEquals(1,result.items.size)
        assertEquals("Coorg trip",result.collections.single().title)
        assertEquals(0,ReadyView.read(bundle,seal(body),"a".repeat(64).let { setOf(it) }).items.size)
    }

    @Test fun scheduledCheckUsesServerTimeEvenAfterManualCheckAndRollsAcrossMidnight() {
        val checked=java.time.Instant.parse("2026-12-31T21:57:00Z").epochSecond
        val next=checked+18_000L
        val bundle=ReadyBundle(key,emptyList(),emptySet())
        val body=JSONObject().put("version",1).put("items",JSONArray()).put("updated",checked)
            .put("checked",checked).put("connected",JSONArray().put("Gmail")).put("stale",false)
        fun read()=ReadyView.read(bundle,seal(body),emptySet())
        assertEquals(0L,read().nextCheck)
        assertEquals(next+90,read().observeAt(checked+100))
        body.put("nextCheck",next).put("checked",checked+2_500)
        assertEquals(next,read().nextCheck)
        assertEquals(next+90,read().observeAt(next-1))
        assertEquals(next+151,read().observeAt(next+91))
        assertEquals(next+1500,read().observeAt(next+600))
        for (bad in listOf(-1L,checked,checked+86_400,Long.MAX_VALUE)) {
            body.put("nextCheck",bad)
            assertEquals(0L,read().nextCheck)
        }
        assertEquals(checked+900,ReadyView().observeAt(checked))
    }

    @Test fun activityIsBoundedAndHasItsOwnLabelAndExpiry() {
        val phase=JSONObject().put("version",1).put("at",1000).put("phase","review")
        fun activity()=seal(phase,"ready/1/activity")
        assertEquals("Checking requests",ReadyActivity.read(activity(),key,1599)?.label)
        assertNull(ReadyActivity.read(activity(),key,1600))
        assertNull(ReadyActivity.read(seal(phase),key,1000))
        assertNull(ReadyActivity.read(ByteArray(1025),key,1000))
        phase.put("phase","upcoming")
        assertEquals(false,ReadyActivity.read(activity(),key,1000)?.running)
        phase.put("phase","invented")
        assertNull(ReadyActivity.read(activity(),key,1000))
    }
}
