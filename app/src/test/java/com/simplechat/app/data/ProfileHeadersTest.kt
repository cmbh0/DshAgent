package com.simplechat.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM 没有 Android Keystore，用每个测试自己的替身检查传给加密层和写进 JSON 的内容。 */
class ProfileHeadersTest {
    private val values = linkedMapOf("X-Title" to "DSHA", "X-Private" to "local-test-value")
    private val profile = ModelProfile("one", "A", "CUSTOM", "https://relay.example/v1")

    @Test
    fun allFieldsEncryptedTogetherAndRestored() {
        var packed = ""
        val headers = requireNotNull(ProfileHeaders.seal(values) { packed = it; "opaque" })
        val encoded = ProfileList.encode(listOf(profile.copy(headers = headers)))
        assertTrue(encoded.contains("\"headersEnc\":\"opaque\""))
        assertFalse(encoded.contains("X-Private"))
        assertFalse(encoded.contains("local-test-value"))
        assertFalse(headers.toString().contains("local-test-value"))
        val restored = ProfileHeaders.restore("opaque") { packed }
        assertEquals(values, restored.values)
        assertFalse(restored.unreadable)
    }

    @Test
    fun failedEncryptionCannotCommitPlaintextAndClearingNeedsNoKeystore() {
        assertNull(ProfileHeaders.seal(values) { null })
        assertNull(ProfileHeaders.seal(values) { "" })
        val cleared = ProfileHeaders.seal(emptyMap()) { error("should not encrypt") }
        assertEquals(ProfileHeaders.Empty, cleared)
        assertFalse(ProfileList.encode(listOf(profile)).contains("headersEnc"))
    }

    @Test
    fun unreadableFieldsAreNotSentOrDestroyedDuringAnUnrelatedEdit() {
        val old = """[{"id":"one","provider":"OPENAI","key":"oldCipher","model":"m","models":"m"},
            {"id":"two","provider":"CUSTOM","key":"otherCipher","headersEnc":"locked"}]"""
        val decoded = ProfileList.decode(old)
        assertEquals(listOf("one", "two"), decoded.map { it.id })
        assertEquals("m", decoded[0].modelId)
        assertEquals(listOf("m"), decoded[0].modelIds)
        assertEquals(ProfileHeaders.Empty, decoded[0].headers)
        assertTrue(decoded[1].headers.unreadable)
        assertTrue(decoded[1].headers.values.isEmpty())
        val updated = ProfileList.decode(ProfileList.encode(decoded.map { it.copy(name = "renamed") }))
        assertEquals(listOf("oldCipher", "otherCipher"), updated.map { it.keyCipher })
        assertEquals("locked", updated[1].headers.cipher)
    }

    @Test
    fun corruptedOrReservedHeadersNeverBecomeLive() {
        listOf("unparseable", """{"aUtHoRiZaTiOn":"bad"}""", """{"x-id":"1","X-Id":"2"}""").forEach { data ->
            val restored = ProfileHeaders.restore("encrypted") { data }
            assertTrue(restored.unreadable)
            assertTrue(restored.values.isEmpty())
        }
        assertNull(ProfileHeaders.seal(mapOf("Cookie" to "bad")) { error("should not encrypt") })
    }

    @Test
    fun onlySelectedProfileContributesHeadersAndChangingThemInvalidatesProbe() {
        val withHeaders = profile.copy(headers = requireNotNull(ProfileHeaders.seal(values) { "one" }))
        val other = profile.copy(id = "two")
        val stored = StoredSettings(profiles = listOf(withHeaders, other), activeProfileId = "one")
        assertEquals(values, stored.extraHeaders)
        assertTrue(stored.copy(activeProfileId = "two").extraHeaders.isEmpty())
        assertFalse(stored.sameEndpoint(stored.copy(profiles = listOf(profile, other))))
        assertTrue(stored.sameEndpoint(stored.copy(modelId = "still-same-provider")))
    }
}
