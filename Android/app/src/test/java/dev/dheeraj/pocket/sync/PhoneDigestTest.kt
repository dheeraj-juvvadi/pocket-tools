package dev.dheeraj.pocket.sync

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PhoneDigestTest {
    private val slot = "a".repeat(32)
    private val key = token()
    private val job = token()
    private val first = token()
    private val second = token()

    @Test fun fullBatchFitsAndContainsOnlyOpaqueIdsAndBase64() {
        // Worst-case slash expansion for Android's JSON writer.
        val bytes = ByteArray(16_384) { 0xff.toByte() }.also { it[1] = 0xd8.toByte() }
        val previews = (1..24).associate { token() to bytes }
        val packet = VisionPacket.query(slot,key,job,1000L,previews)
        assertTrue(packet.size <= 600_000)
        val body = JSONObject(String(RelayPacket.open(packet,key,"vision/1/query/" + slot),Charsets.UTF_8))
        assertEquals(setOf("id","when","items"),body.keys().asSequence().toSet())
        assertEquals(job,body.getString("id"))
        assertEquals(1000L,body.getLong("when"))
        val rows = body.getJSONArray("items")
        assertEquals(24,rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.getJSONArray(i)
            assertEquals(2,row.length())
            assertTrue(row.getString(0) in previews)
            assertArrayEquals(bytes,Base64.getDecoder().decode(row.getString(1)))
        }
        assertTrue(runCatching { VisionPacket.query(slot,key,job,1000L,previews + (first to bytes)) }.isFailure)
        assertTrue(runCatching { VisionPacket.query(slot,key,job,1000L,mapOf(first to bytes.copyOf(16_385))) }.isFailure)
        assertTrue(runCatching { VisionPacket.query(slot,key,job,1000L,emptyMap()) }.isFailure)
    }

    private fun row(id: String, shape: String = "wide", score: Any = 2, tags: String = "red umbrella") =
        JSONArray().put(id).put(shape).put(score).put(tags)

    private fun seal(vararg rows: JSONArray): ByteArray {
        val list = JSONArray()
        for (row in rows) list.put(row)
        return RelayPacket.seal(JSONObject().put("id",job).put("results",list).toString().toByteArray(),
            key,"vision/1/answer/" + slot)
    }

    @Test fun oldManifestsStillWorkAndInvalidCoverHintsAreRejected() {
        val old = MediaEntry(first,"market.jpg","photo",25,80,1)
        assertEquals(old,MediaEntry.read(old.json()))
        val rated = old.copy(cover=3,shape="wide")
        assertEquals(rated,MediaEntry.read(rated.json()))
        for (invalid in listOf(old.copy(cover=4,shape="tall"), old.copy(cover=2),
            old.copy(shape="tall"),old.copy(cover=1,shape="unknown"))) assertFalse(invalid.valid())
        assertTrue(runCatching { MediaEntry.read(rated.json().put("cover","3")) }.isFailure)
    }

    @Test fun answersAreBoundToThePairKeyJobAndExactMembership() {
        val packet = seal(row(second,"tall",0,"yellow taxi"),row(first,"square",3))
        val ids = setOf(first,second)
        assertEquals(mapOf(first to PhoneCaption("red umbrella",3,"square"),second to PhoneCaption("yellow taxi",0,"tall")),
            VisionPacket.answer(packet,slot,key,job,ids))
        assertTrue(runCatching { VisionPacket.answer(packet,"b".repeat(32),key,job,ids) }.isFailure)
        assertTrue(runCatching { VisionPacket.answer(packet,slot,token(),job,ids) }.isFailure)
        assertTrue(runCatching { VisionPacket.answer(packet,slot,key,token(),ids) }.isFailure)
        for (bad in listOf(seal(row(first)),seal(row(first),row(first)),seal(row(first),row(token())),
            seal(row(first),row(second,"unknown")),seal(row(first),row(second,score=4)),
            seal(row(first),row(second,score="2")),seal(row(first),row(second,tags="é".repeat(141))),
            seal(row(first),row(second,tags="<tag>")),seal(row(first),row(second,tags="")))) {
            assertTrue(runCatching { VisionPacket.answer(bad,slot,key,job,ids) }.isFailure)
        }
    }
}
