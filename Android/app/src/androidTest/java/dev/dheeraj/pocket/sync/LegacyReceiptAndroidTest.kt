package dev.dheeraj.pocket.sync

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyReceiptAndroidTest {
    @Test fun reviewOnlyIncludesReceivedFilesFromThisPairAndExcludesSavedOriginals() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "legacy-review-" + UUID.randomUUID() + ".db"
        try {
            ShotLedger(app, name).useLedger { ledger ->
                fun add(id: Int, direction: Int, pin: String = "current"): Uri {
                    val (hash, size) = Shot.hash("copy $id".byteInputStream())
                    val uri = Uri.parse("content://media/external/images/media/$id")
                    ledger.note(pin, Shot(id.toLong(), hash, size, 1234, "png"), direction, uri)
                    return uri
                }
                val automatic = add(1, 1)
                add(2, -1)
                add(3, 0)
                add(4, 1, "previous")
                val explicit = add(5, 1)
                ledger.hide(add(6, 1))
                ledger.writableDatabase.execSQL("""INSERT INTO media_remote(slot,id,seq,name,kind,size,stamp,gone,saved)
                    VALUES('another','original',1,'saved.png','photo',1,1234,0,?)""", arrayOf(explicit.toString()))
                assertEquals(listOf(automatic.toString()), ledger.legacyCopies("current").map { it.uri })
                assertTrue(ledger.legacyCopies("unrelated").isEmpty())
                ledger.clearHistory()
                assertTrue(ledger.legacyCopies("current").isEmpty())
            }
        } finally { app.deleteDatabase(name) }
    }
}
