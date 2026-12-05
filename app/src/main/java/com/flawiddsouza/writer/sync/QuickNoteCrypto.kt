package com.flawiddsouza.writer.sync

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Quick Note's end-to-end encryption, byte for byte the same as its Web-UI/src/crypto.js, so
// either app can read what the other wrote. The password never leaves the device: it is
// stretched into a master key (PBKDF2), and two keys are derived from that (HKDF). The auth key
// is what the server gets as the password. The wrapping key encrypts the data key, a random key
// that encrypts every note title, note content and category name with AES-GCM. The recovery
// phrase is a second password with its own master key and its own wrapping of the data key.
//
// Keys are passed around as hex strings; wrapped keys and encrypted fields are base64 with the
// random 12-byte nonce in front of the ciphertext and its tag.
object QuickNoteCrypto {
    private const val ITERATIONS = 600_000
    private val random = SecureRandom()

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    fun fromHex(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    fun toBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun fromBase64(text: String): ByteArray = Base64.getDecoder().decode(text)

    fun randomBytes(length: Int) = ByteArray(length).also { random.nextBytes(it) }
    fun randomSalt(): String = toBase64(randomBytes(16))
    fun generateDataKey(): String = toHex(randomBytes(32))

    // The slow step, once per password on a device. PBKDF2-HMAC-SHA256 over the UTF-8 bytes of
    // the secret, written out by hand so the password is encoded exactly as WebCrypto does it.
    fun deriveMasterKey(secret: String, salt: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        // SecretKeySpec refuses an empty key. HMAC pads its key with zeros, so one zero byte is
        // the same key as none.
        val secretBytes = secret.toByteArray(Charsets.UTF_8)
        mac.init(SecretKeySpec(if (secretBytes.isEmpty()) ByteArray(1) else secretBytes, "HmacSHA256"))
        mac.update(fromBase64(salt))
        mac.update(byteArrayOf(0, 0, 0, 1))
        val u = mac.doFinal()
        val result = u.copyOf()
        repeat(ITERATIONS - 1) {
            mac.update(u)
            mac.doFinal(u, 0)
            for (index in result.indices) {
                result[index] = (result[index].toInt() xor u[index].toInt()).toByte()
            }
        }
        return toHex(result)
    }

    // HKDF-SHA256 with an empty salt, one 32-byte block
    private fun subKey(masterKey: String, info: String): ByteArray {
        val extract = Mac.getInstance("HmacSHA256")
        extract.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = extract.doFinal(fromHex(masterKey))
        val expand = Mac.getInstance("HmacSHA256")
        expand.init(SecretKeySpec(prk, "HmacSHA256"))
        expand.update(info.toByteArray(Charsets.UTF_8))
        expand.update(1)
        return expand.doFinal()
    }

    // sent to the server as the password
    fun authKey(masterKey: String): String = toHex(subKey(masterKey, "auth"))

    private fun seal(key: ByteArray, plaintext: ByteArray, additionalData: String): String {
        val nonce = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(additionalData.toByteArray(Charsets.UTF_8))
        return toBase64(nonce + cipher.doFinal(plaintext))
    }

    private fun open(key: ByteArray, sealed: String, additionalData: String): ByteArray {
        val bytes = fromBase64(sealed)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(additionalData.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    fun wrapKey(dataKey: String, masterKey: String): String = seal(subKey(masterKey, "wrap"), fromHex(dataKey), "key")

    fun unwrapKey(wrappedKey: String, masterKey: String): String = toHex(open(subKey(masterKey, "wrap"), wrappedKey, "key"))

    // `label` names the field the text belongs to, so a value cannot be moved to another field or row
    fun encryptText(dataKey: String, text: String, label: String): String =
        seal(fromHex(dataKey), text.toByteArray(Charsets.UTF_8), label)

    fun decryptText(dataKey: String, sealed: String, label: String): String =
        String(open(fromHex(dataKey), sealed, label), Charsets.UTF_8)

    // twelve words from the BIP39 English list, written down and typed back by hand
    fun generatePhrase(wordlist: List<String>): String {
        val bytes = randomBytes(24)
        return (0 until 12).joinToString(" ") { index ->
            val value = ((bytes[index * 2].toInt() and 0xff) shl 8) or (bytes[index * 2 + 1].toInt() and 0xff)
            wordlist[value % wordlist.size]
        }
    }

    fun normalizePhrase(phrase: String): String = phrase.trim().lowercase().split(Regex("\\s+")).joinToString(" ")

    class Wrapped(val salt: String, val masterKey: String, val authKey: String, val wrappedKey: String)

    // everything the server stores for a secret: the salt it was stretched with and the data key wrapped under it
    fun wrapUnder(secret: String, dataKey: String): Wrapped {
        val salt = randomSalt()
        val masterKey = deriveMasterKey(secret, salt)
        return Wrapped(salt, masterKey, authKey(masterKey), wrapKey(dataKey, masterKey))
    }
}
