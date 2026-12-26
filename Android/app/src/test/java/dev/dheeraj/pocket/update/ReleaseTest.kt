package dev.dheeraj.pocket.update

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class ReleaseTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val encoder = Base64.getEncoder()
    private val publicKey = encoder.encodeToString(keys.public.encoded)
    private val full = "dev.dheeraj.pocket"
    private val payload = "test package".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

    private fun record() = JSONObject().put("schema",1).put("app",full).put("code",4L)
        .put("version","1.2").put("bytes",payload.size).put("notes","Sync from anywhere.")
        .put("sha256",hash).put("abi","arm64-v8a").put("minApi",26)

    private fun sign(value: JSONObject): JSONObject {
        val bytes = value.toString().toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(bytes) }.sign()
        return JSONObject().put("payload",encoder.encodeToString(bytes)).put("signature",encoder.encodeToString(signature))
    }

    @Test fun signedIndexChecksEditionDeviceVersionAndActualPackageBytes() {
        val r = Release.read(sign(record()).toString(),publicKey,full)
        assertEquals("full-4-" + hash.take(16) + ".apk",r.fileName)
        assertTrue(r.supported(26,listOf("arm64-v8a")))
        assertFalse(r.supported(25,listOf("arm64-v8a")))
        assertFalse(r.supported(35,listOf("x86_64")))
        val lite = Release.read(sign(record().put("app",full + ".lite").put("abi","universal")).toString(),publicKey,full+".lite")
        assertTrue(lite.fileName.startsWith("lite-"))
        assertTrue(lite.supported(35,listOf("x86_64")))
        val temp = File.createTempFile("verified-test",".apk")
        try {
            temp.writeBytes(payload)
            assertTrue(r.verify(temp))
            temp.writeBytes(payload.clone().apply { this[1] = 0 })
            assertFalse(r.verify(temp))
            temp.writeBytes(payload.copyOfRange(0,5))
            assertFalse(r.verify(temp))
        } finally { temp.delete() }
    }

    @Test fun rejectsWrongEditionInvalidSignaturesAndSignedInvalidMetadata() {
        val ok = sign(record())
        assertThrows(IllegalArgumentException::class.java) { Release.read(ok.toString(),publicKey,full+".lite") }
        val forgery = record().put("version","8.0")
        val tampered = ok.put("payload",encoder.encodeToString(forgery.toString().toByteArray())).toString()
        assertThrows(Exception::class.java) { Release.read(tampered,publicKey,full) }
        for (item in listOf(record().put("schema",2),record().put("bytes",0),record().put("bytes",500_000_000),
            record().put("code",0),record().put("sha256",".."),record().put("version","../other"),
            record().put("abi","untrusted"))) {
            assertThrows(Exception::class.java) { Release.read(sign(item).toString(),publicKey,full) }
        }
    }
}
