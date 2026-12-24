package app.nearbox.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class VectorsTest {
    private fun vectors(name: String): List<Map<String, Any?>> {
        val dir = System.getProperty("nearbox.vectors") ?: "../../protocol/test-vectors"
        @Suppress("UNCHECKED_CAST")
        return Json.parse(File(dir, name).readText()) as List<Map<String, Any?>>
    }

    @Test fun paths() {
        val cases = vectors("paths.json")
        assertTrue(cases.size > 40)
        for (c in cases) assertEquals(c["out"] as String?, SafePaths.sanitize(c["in"] as String), "input ${c["in"]}")
    }

    @Test fun names() {
        for (c in vectors("names.json")) {
            @Suppress("UNCHECKED_CAST") val existing = (c["existing"] as List<String>).toSet()
            assertEquals(c["out"], SafePaths.uniqueName(c["name"] as String) { it in existing })
        }
    }

    @Test fun sas() {
        for (c in vectors("sas.json")) {
            assertEquals(c["code"], Crypto.sas(c["idS"] as String, c["idR"] as String, c["nA"] as String, c["nB"] as String))
        }
    }

    @Test fun identity() {
        for (c in vectors("identity.json")) {
            assertEquals(c["deviceId"], Der.deviceIdFromCert(Crypto.unhex(c["certDer"] as String)!!))
        }
        val a = Identity.generate()
        val b = Identity.generate()
        assertNotEquals(a.deviceId, b.deviceId)
        // Our own certificate parses with the JDK and the device ID is the hash of its public key.
        assertEquals(Crypto.sha256Hex(a.cert.publicKey.encoded), a.deviceId)
        val dir = kotlin.io.path.createTempDirectory().toFile()
        assertEquals(Identity.loadOrCreate(dir).deviceId, Identity.loadOrCreate(dir).deviceId)
    }

    @Test fun json() {
        val s = """{"t":"offer","id":"ab","files":[{"p":"Trip/é \"x\".jpg","s":12345678901,"m":0}],"q":true,"n":null}"""
        val m = Json.parseObject(s)
        assertEquals("offer", m.str("t"))
        @Suppress("UNCHECKED_CAST") val f = (m["files"] as List<Map<String, Any?>>)[0]
        assertEquals("Trip/é \"x\".jpg", f["p"])
        assertEquals(12345678901L, f["s"])
        assertEquals(m, Json.parseObject(Json.write(m)))
    }
}
