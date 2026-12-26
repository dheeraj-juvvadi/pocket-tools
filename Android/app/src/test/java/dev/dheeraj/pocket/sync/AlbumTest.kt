package dev.dheeraj.pocket.sync

import org.junit.Assert.*
import org.junit.Test

class AlbumTest {
    @Test fun tagsBindCiphertextAndLocation() {
        val key = token()
        val plain = "small rendered image".toByteArray()
        val first = RelayPacket.seal(plain,token(),"album/1/0")
        val last = RelayPacket.seal(plain,key,"album/1/"+first.size)
        val bytes = first+last
        val raw = "a1."+AlbumRef.digestOf(bytes)+"."+key+"."+first.size+"."+last.size
        val ref = requireNotNull(AlbumRef.parse(raw))
        assertArrayEquals(plain,ref.open(bytes))
        assertThrows(IllegalArgumentException::class.java) { ref.open(first) }
        assertThrows(IllegalArgumentException::class.java) { ref.open(bytes.copyOf().also { it[0]++ }) }
        val changed = requireNotNull(AlbumRef.parse(raw.replace(key,token())))
        assertThrows(Exception::class.java) { changed.open(bytes) }
        assertFalse(ref.toString().contains(key))
    }

    @Test fun badAddressesAreRejectedBeforeNetworkOrDecode() {
        val parts = "a1."+token()+"."+token()+"."
        for (bad in listOf(parts,parts+"01.45",parts+"0.0",parts+"1.28",parts+"-1.90",parts+"524269.31",
            parts+"1234567.31",parts+"0.31.",parts+"0.999999",parts+"../30.61","https://example.com")) {
            assertNull(AlbumRef.parse(bad))
        }
        assertNotNull(AlbumRef.parse(parts+"0.29"))
        assertNotNull(AlbumRef.parse(parts+"409572.114716"))
        assertNotNull(AlbumRef.parse(parts+"32740.491548"))
        assertNull(AlbumRef.parse(parts+"32741.491548"))
        assertNull(AlbumRef.parse(parts+"0.491549"))
    }

    @Test fun aLargePreviewHasIndependentAuthentication() {
        val key=token()
        val image=ByteArray(487_000) { (it%239).toByte() }
        val sealed=RelayPacket.seal(image,key,"album/1/0")
        val row=requireNotNull(AlbumRef.parse("a1."+AlbumRef.digestOf(sealed)+"."+key+".0."+sealed.size))
        assertArrayEquals(image,row.open(sealed))
        assertThrows(Exception::class.java) { row.open(sealed.dropLast(1).toByteArray()) }
    }

    @Test fun clipRequiresACompleteFastStartContainer() {
        fun box(name:String,n:Int)=java.nio.ByteBuffer.allocate(n).putInt(n).put(name.toByteArray()).array()
        val f=box("ftyp",32)
        val m=box("moov",240)
        val d=box("mdat",388)
        assertTrue(AlbumRef.motion(f+m+d))
        assertFalse(AlbumRef.motion(f+d+m))
        assertFalse(AlbumRef.motion((f+m+d).dropLast(1).toByteArray()))
        assertFalse(AlbumRef.motion(f+m+d+byteArrayOf(0)))
        assertFalse(AlbumRef.motion(f+m+box("mdat",487_000)))
        assertFalse(AlbumRef.motion(ByteArray(512)))
    }
}
