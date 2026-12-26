package dev.dheeraj.pocket.sync

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class RelayPacketTest {
    private val reader = token("sv=2023-11-03&sp=r&spr=https&sr=c&sig=fictional".toByteArray())
    private val qr = "pocket-sift:2:" + token() + ":" + token() + ":34567::examplemac:pk-00112233445566:" + reader

    @Test fun credentialsAreUniqueOpaqueAndRecoverableWithoutTheOriginalCode() {
        val invite = Invitation.read(qr)
        assertTrue(invite.link.addresses.isEmpty())
        val restored = requireNotNull(SiftLink.decode(invite.link.encode()))
        val relay = requireNotNull(restored.relay)
        assertFalse(restored.encode().contains(invite.secret))
        assertEquals(32,relay.slot.length)
        assertEquals(invite.link.relay!!.content,relay.content)
        assertEquals(invite.link.relay.index,relay.index)
        assertNotEquals(relay.content,Invitation.read(qr).link.relay!!.content)
        assertFalse(restored.toString().contains(relay.ticket))
        assertFalse(relay.toString().contains(relay.content))
        for (bad in listOf(qr.replace("examplemac","example.invalid"),qr.replace("examplemac","evil@site"),
            qr.replace("examplemac","127.0.0.1"),qr.replace("pk-","../"),qr + ":",qr.replace(reader,token("sp=rcwd".toByteArray())))) {
            assertThrows(SyncFailure::class.java) { Invitation.read(bad) }
        }
    }

    @Test fun boundedAuthenticatedRecordsInteroperateWithStreamingReads() {
        val cipher = RelayPacket(requireNotNull(Invitation.read(qr).link.relay))
        for (size in listOf(1,262143,262144,262145,1731337)) {
            val source = ByteArray(size) { (it % 119).toByte() }
            val digest = Shot.hash(source.inputStream()).first
            val name = "p/" + cipher.id(digest)
            val shot = Shot(0,digest,size,0,"png")
            fun packet(): ByteArray {
                val wire = ByteArrayOutputStream()
                cipher.upload(shot,name,source.inputStream(),{}) { length,write ->
                    write(wire)
                    assertEquals(length,wire.size())
                }
                return wire.toByteArray()
            }
            val sealed = packet()
            assertFalse(sealed.contentEquals(packet()))
            val sink = ByteArrayOutputStream()
            assertEquals(shot,cipher.receive(sealed.inputStream(),name,sealed.size,sink) {})
            assertArrayEquals(source,sink.toByteArray())
            val receipt = cipher.receipt(digest,"a" + name)
            assertEquals(digest,cipher.confirm(receipt,"a" + name))
            assertThrows(Exception::class.java) { cipher.confirm(receipt,"am/" + cipher.id(digest)) }
            assertThrows(Exception::class.java) { cipher.receive(sealed.inputStream(),name,sealed.size-1,sink) {} }
            assertThrows(Exception::class.java) { cipher.receive(sealed.inputStream(),"m/" + cipher.id(digest),sealed.size,sink) {} }
            sealed[sealed.lastIndex] = (sealed.last().toInt() xor 1).toByte()
            assertThrows(Exception::class.java) { cipher.receive(sealed.inputStream(),name,sealed.size,sink) {} }
        }
    }
}
