package dev.dheeraj.pocket.sync

import java.io.InputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SiftLinkTest {
    private val code = "pocket-sift:1:" + "a".repeat(43) + ":" + "b".repeat(43) + ":52345:192.168.1.23,100.68.10.9"

    @Test fun freshClientCredentialsAndNoInvitationInSettings() {
        val pair = Invitation.read(code)
        assertNotEquals(pair.link.access, Invitation.read(code).link.access)
        assertFalse(pair.link.encode().contains(pair.secret))
        val link = requireNotNull(SiftLink.decode(pair.link.encode()))
        assertEquals(pair.link.pin,link.pin)
        assertEquals(pair.link.access,link.access)
        assertEquals(2,link.addresses.size)
        val newAddress = SiftAddress("172.23.44.7",55123)
        assertEquals(newAddress,link.updated(newAddress).addresses.first())
        assertFalse(pair.toString().contains(pair.secret))
        assertFalse(link.toString().contains(link.access))
        assertNull(SiftLink.decode("bad data"))
    }

    @Test fun rejectsPublicOrAmbiguousAddressesAndMalformedCodes() {
        listOf("127.0.0.1","169.253.0.1","100.63.127.1","100.128.1.1","172.15.1.1","172.32.1.1",
            "192.168.0.300","256.1.2.3","10.2.3.4.here","10.0.01.1","localhost","10.1..0",
            "10.1.0.0@remote.invalid","0.0.0.0","10.0.0.1/","192.168.0.-1","8.8.8.8").forEach {
            assertFalse(it,localAddress(it))
            assertThrows(SyncFailure::class.java) { Invitation.read(code.replace("192.168.1.23",it)) }
        }
        listOf("10.0.2.2","192.168.254.1","172.16.1.1","172.31.1.1","100.64.0.1","100.127.0.7").forEach {
            assertTrue(it,localAddress(it))
        }
        listOf(code.substring(4),code.replace("52345","80"),code.replace("52345","65536"),
            code.replace("52345","port"),code.replace("aaa","a"),code.replace(":1:",":2:"),
            code.repeat(10),code + ":ignored").forEach {
            assertThrows(SyncFailure::class.java) { Invitation.read(it) }
        }
    }

    @Test fun photoFramesHaveBoundedSizeAndNoSenderControlledNames() {
        val data = "original bytes".byteInputStream().use { Shot.hash(it) }
        val shot = Shot(1,data.first,data.second,1_754_321_234_567L,"png")
        assertEquals(shot,Shot.from(JSONObject(shot.json().toString())))
        assertEquals("image/png",shot.mime)
        assertTrue(shot.name.startsWith("Screenshot Sift "))
        assertFalse(shot.name.contains('/'))
        assertFalse(shot.json().has("path"))
        assertThrows(IllegalArgumentException::class.java) { Shot.from(shot.json().put("bytes",0x100000001L)) }
        assertThrows(IllegalArgumentException::class.java) { shot.copy(format="../jpg") }
        assertThrows(IllegalArgumentException::class.java) { shot.copy(hash="hidden") }
        assertThrows(SyncFailure::class.java) { Shot.hash(byteArrayOf().inputStream()) }
        val huge = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray,off: Int,len: Int) = len
        }
        assertThrows(SyncFailure::class.java) { Shot.hash(huge) }
    }
}
