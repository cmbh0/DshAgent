package com.simplechat.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM 没有 Android Keystore，用每个测试自己的替身检查传给加密层和写进 JSON 的内容。 */
class ProfileHeadersTest {
    private val values = linkedMapOf("X-Title" to "DSHA", "X-Private" to "local-test-value")
    private val origin = "https://relay.example/"
    private val profile = ModelProfile("one", "A", "CUSTOM", "https://relay.example/v1")

    @Test
    fun allFieldsEncryptedTogetherAndRestored() {
        var packed = ""
        val headers = requireNotNull(ProfileHeaders.seal(values, origin) { packed = it; "opaque" })
        val encoded = ProfileList.encode(listOf(profile.copy(headers = headers)))
        assertTrue(encoded.contains("\"headersEnc\":\"opaque\""))
        assertFalse(encoded.contains("X-Private"))
        assertFalse(encoded.contains("local-test-value"))
        assertFalse(headers.toString().contains("local-test-value"))
        val restored = ProfileHeaders.restore("opaque") { packed }
        assertEquals(values, restored.values)
        assertEquals(origin, restored.origin)
        assertFalse(restored.unreadable)
    }

    @Test
    fun failedEncryptionCannotCommitPlaintextAndClearingNeedsNoKeystore() {
        assertNull(ProfileHeaders.seal(values, origin) { null })
        assertNull(ProfileHeaders.seal(values, origin) { "" })
        val cleared = ProfileHeaders.seal(emptyMap(), null) { error("should not encrypt") }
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
        assertNull(ProfileHeaders.seal(mapOf("Cookie" to "bad"), origin) { error("should not encrypt") })
    }

    @Test
    fun onlySelectedProfileContributesHeadersAndChangingThemInvalidatesProbe() {
        val withHeaders = profile.copy(headers = requireNotNull(ProfileHeaders.seal(values, origin) { "one" }))
        val other = profile.copy(id = "two")
        val stored = StoredSettings(
            providerId = "CUSTOM", baseUrl = profile.baseUrl, profiles = listOf(withHeaders, other), activeProfileId = "one",
        )
        assertEquals(values, stored.extraHeaders)
        assertTrue(stored.copy(activeProfileId = "two").extraHeaders.isEmpty())
        assertFalse(stored.sameEndpoint(stored.copy(profiles = listOf(profile, other))))
        assertTrue(stored.sameEndpoint(stored.copy(modelId = "still-same-provider")))
    }

    @Test
    fun originIsBoundUntilExplicitSaveButPathsAndDefaultPortDoNotMatter() {
        val sealed = requireNotNull(ProfileHeaders.seal(values, origin) { "one" })
        val saved = StoredSettings(
            providerId = "CUSTOM", baseUrl = profile.baseUrl, profiles = listOf(profile.copy(headers = sealed)),
        )
        assertEquals(values, saved.copy(baseUrl = "https://RELAY.example:443/other/v1").extraHeaders)
        assertEquals(values, saved.copy(baseUrl = "relay.example/v2").extraHeaders)
        for (newBase in listOf("https://elsewhere.example", "http://relay.example", "https://relay.example:444")) {
            val moved = saved.copy(baseUrl = newBase)
            assertTrue(moved.headersPaused)
            assertTrue(moved.extraHeaders.isEmpty())
            assertEquals(values, moved.activeProfile!!.headers.values)
            val confirmed = requireNotNull(ProfileHeaders.seal(values, moved.headerOrigin) { "new" })
            val updated = moved.copy(profiles = listOf(profile.copy(baseUrl = newBase, headers = confirmed)))
            assertEquals(values, updated.extraHeaders)
            assertTrue(updated.copy(baseUrl = profile.baseUrl).extraHeaders.isEmpty())
        }
    }

    @Test
    fun headersWithNoOriginRequireAResaveAndOriginContainsNoCredentials() {
        assertNull(providerOrigin("CUSTOM", ""))
        assertNull(providerOrigin("CUSTOM", "https://"))
        assertEquals("https://api.openai.com/", providerOrigin("OPENAI", ""))
        assertEquals(origin, providerOrigin("CUSTOM", "https://user:password@relay.example/v1?key=private"))
        val old = ProfileHeaders.restore("old") { """{"X-Private":"old-value"}""" }
        val loaded = StoredSettings(profiles = listOf(profile.copy(headers = old)))
        assertTrue(loaded.headersPaused)
        assertTrue(loaded.extraHeaders.isEmpty())
        assertEquals("old-value", loaded.activeProfile!!.headers.values["X-Private"])
    }
}
