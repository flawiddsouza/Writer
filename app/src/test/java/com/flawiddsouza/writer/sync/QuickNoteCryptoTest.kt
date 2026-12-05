package com.flawiddsouza.writer.sync

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Quick Note's Web-UI/test/crypto.test.js, plus keys and text that Quick Note's own crypto.js
// made (crypto-vectors.json, see generate-quicknote-fixtures.mjs), which Writer must derive and
// read exactly, or the two apps could not share an encrypted account.
class QuickNoteCryptoTest {
    private val vectors = JSONObject(javaClass.getResource("/quicknote/crypto-vectors.json")!!.readText())

    private fun fails(block: () -> Unit) {
        val failed = try {
            block()
            false
        } catch (e: Exception) {
            true
        }
        assertTrue("expected a failure", failed)
    }

    @Test
    fun derivesTheSameKeysAsQuickNote() {
        val keys = vectors.getJSONArray("keys")
        for (index in 0 until keys.length()) {
            val key = keys.getJSONObject(index)
            val masterKey = QuickNoteCrypto.deriveMasterKey(key.getString("password"), key.getString("salt"))
            assertEquals("master key for \"${key.getString("password")}\"", key.getString("masterKey"), masterKey)
            assertEquals(key.getString("authKey"), QuickNoteCrypto.authKey(masterKey))
            assertEquals(key.getString("dataKey"), QuickNoteCrypto.unwrapKey(key.getString("wrappedKey"), masterKey))
        }
    }

    @Test
    fun readsTextQuickNoteEncrypted() {
        val dataKey = vectors.getString("dataKey")
        val texts = vectors.getJSONArray("texts")
        for (index in 0 until texts.length()) {
            val text = texts.getJSONObject(index)
            assertEquals(text.getString("plain"), QuickNoteCrypto.decryptText(dataKey, text.getString("sealed"), text.getString("label")))
            fails { QuickNoteCrypto.decryptText(dataKey, text.getString("sealed"), "other:field") }
        }
    }

    @Test
    fun stretchesAPasswordTheSameWayForOneSaltAndDifferentlyPerSalt() {
        val salt = QuickNoteCrypto.randomSalt()
        val a = QuickNoteCrypto.deriveMasterKey("password", salt)
        assertEquals(a, QuickNoteCrypto.deriveMasterKey("password", salt))
        assertEquals(64, a.length)
        assertNotEquals(a, QuickNoteCrypto.deriveMasterKey("password", QuickNoteCrypto.randomSalt()))
        assertNotEquals(a, QuickNoteCrypto.deriveMasterKey("Password", salt))
    }

    @Test
    fun theAuthKeyCannotUnwrapTheDataKey() {
        val masterKey = QuickNoteCrypto.deriveMasterKey("password", QuickNoteCrypto.randomSalt())
        val dataKey = QuickNoteCrypto.generateDataKey()
        val auth = QuickNoteCrypto.authKey(masterKey)
        val wrapped = QuickNoteCrypto.wrapKey(dataKey, masterKey)

        assertNotEquals(masterKey, auth)
        assertEquals(dataKey, QuickNoteCrypto.unwrapKey(wrapped, masterKey))
        fails { QuickNoteCrypto.unwrapKey(wrapped, auth) }
    }

    @Test
    fun wrapsUnderASecretWithEverythingTheServerStores() {
        val dataKey = QuickNoteCrypto.generateDataKey()
        val wrapped = QuickNoteCrypto.wrapUnder("password", dataKey)
        assertEquals(wrapped.masterKey, QuickNoteCrypto.deriveMasterKey("password", wrapped.salt))
        assertEquals(wrapped.authKey, QuickNoteCrypto.authKey(wrapped.masterKey))
        assertEquals(dataKey, QuickNoteCrypto.unwrapKey(wrapped.wrappedKey, wrapped.masterKey))
    }

    @Test
    fun encryptsDifferentlyEveryTimeAndRefusesAnotherKeyFieldOrByte() {
        val dataKey = QuickNoteCrypto.generateDataKey()
        val a = QuickNoteCrypto.encryptText(dataKey, "hello", "n1:title")
        val b = QuickNoteCrypto.encryptText(dataKey, "hello", "n1:title")
        assertNotEquals(a, b)
        assertEquals("hello", QuickNoteCrypto.decryptText(dataKey, a, "n1:title"))
        assertEquals("hello", QuickNoteCrypto.decryptText(dataKey, b, "n1:title"))

        fails { QuickNoteCrypto.decryptText(QuickNoteCrypto.generateDataKey(), a, "n1:title") }
        fails { QuickNoteCrypto.decryptText(dataKey, a, "n2:title") }
        val bytes = QuickNoteCrypto.fromBase64(a)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        fails { QuickNoteCrypto.decryptText(dataKey, QuickNoteCrypto.toBase64(bytes), "n1:title") }

        for (text in listOf("", "ünïcödé 日本語 🎉\n\ttabs", "word ".repeat(20_000))) {
            assertEquals(text, QuickNoteCrypto.decryptText(dataKey, QuickNoteCrypto.encryptText(dataKey, text, "x:content"), "x:content"))
        }
    }

    @Test
    fun aRecoveryPhraseIsTwelveListWordsReadBackHoweverTyped() {
        val wordlist = File("src/main/assets/bip39-english.txt").readLines().filter { it.isNotEmpty() }
        assertEquals(2048, wordlist.size)
        val phrase = QuickNoteCrypto.generatePhrase(wordlist)
        assertEquals(12, phrase.split(" ").size)
        assertTrue(phrase.matches(Regex("^[a-z]+( [a-z]+){11}$")))
        assertTrue(phrase.split(" ").all { it in wordlist })
        assertNotEquals(phrase, QuickNoteCrypto.generatePhrase(wordlist))
        assertEquals(phrase, QuickNoteCrypto.normalizePhrase("  " + phrase.uppercase().replace(" ", "   ") + "\n"))
    }

    @Test
    fun roundTripsBytesThroughHexAndBase64() {
        val bytes = ByteArray(100_000) { ((it * 7919) % 256).toByte() }
        assertArrayEquals(bytes, QuickNoteCrypto.fromHex(QuickNoteCrypto.toHex(bytes)))
        assertArrayEquals(bytes, QuickNoteCrypto.fromBase64(QuickNoteCrypto.toBase64(bytes)))
        assertEquals("", QuickNoteCrypto.toBase64(ByteArray(0)))
    }
}
