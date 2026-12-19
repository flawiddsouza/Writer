package com.flawiddsouza.writer.sync

import org.json.JSONObject

// The account calls, as Quick Note's Web-UI/src/account.js makes them: login, registration,
// passwords and the recovery phrase. For an encrypted account (every new one) the password is
// stretched on the device and the server only gets a key derived from it, see QuickNoteCrypto.
// `KeyCache` is that stretched key with the salt it came from, kept in settings so the slow step
// runs once per password on a device.
object Account {
    class KeyCache(val salt: String, val masterKey: String)

    // `attachmentsEnabled`: whether the server's operator switched attachments on for the account
    class Login(val token: String, val encrypted: Boolean, val dataKey: String?, val keyCache: KeyCache?, val attachmentsEnabled: Boolean = false)

    class Encryption(val salt: String, val wrappedKey: String, val recoverySalt: String, val recoveryWrappedKey: String, val recoveryPassword: String) {
        fun toJson(): JSONObject = JSONObject()
            .put("salt", salt).put("wrappedKey", wrappedKey)
            .put("recoverySalt", recoverySalt).put("recoveryWrappedKey", recoveryWrappedKey).put("recoveryPassword", recoveryPassword)
    }

    // everything an account needs to start encrypting: the server's part, the key, and the phrase to show once
    class Keys(val phrase: String, val authKey: String, val keyCache: KeyCache, val encryption: Encryption, val dataKey: String)

    lateinit var wordlist: List<String>

    private fun post(path: String, body: JSONObject, token: String? = null) = QuickNoteApi.post(path, body, token)

    fun login(email: String, password: String, keyCache: KeyCache? = null): Login {
        val salt = post("/salt", JSONObject().put("email", email)) as JSONObject
        if (!salt.getBoolean("encrypted")) {
            val result = post("/login", JSONObject().put("email", email).put("password", password)) as JSONObject
            return Login(result.getString("token"), false, null, null, result.optBoolean("attachmentsEnabled"))
        }

        val saltValue = salt.getString("salt")
        val masterKey = if (keyCache?.salt == saltValue) keyCache.masterKey else QuickNoteCrypto.deriveMasterKey(password, saltValue)
        val result = post("/login", JSONObject().put("email", email).put("password", QuickNoteCrypto.authKey(masterKey))) as JSONObject
        val dataKey = QuickNoteCrypto.unwrapKey(result.getString("wrappedKey"), masterKey)
        return Login(result.getString("token"), true, dataKey, KeyCache(saltValue, masterKey), result.optBoolean("attachmentsEnabled"))
    }

    // the account's keys under a password and a recovery phrase, as the server stores them
    private fun keysFor(password: String, dataKey: String): Keys {
        val phrase = QuickNoteCrypto.generatePhrase(wordlist)
        val account = QuickNoteCrypto.wrapUnder(password, dataKey)
        val recovery = QuickNoteCrypto.wrapUnder(QuickNoteCrypto.normalizePhrase(phrase), dataKey)
        return Keys(
            phrase, account.authKey, KeyCache(account.salt, account.masterKey),
            Encryption(account.salt, account.wrappedKey, recovery.salt, recovery.wrappedKey, recovery.authKey),
            dataKey,
        )
    }

    // new accounts are encrypted; the recovery phrase is shown once and never stored
    fun register(email: String, password: String): Pair<Login, String> {
        val keys = keysFor(password, QuickNoteCrypto.generateDataKey())
        val result = post("/register", JSONObject().put("email", email).put("password", keys.authKey).put("encryption", keys.encryption.toJson())) as JSONObject
        return Login(result.getString("token"), true, keys.dataKey, keys.keyCache, result.optBoolean("attachmentsEnabled")) to keys.phrase
    }

    // what an existing account needs to turn encryption on, see SyncEngine.encryptAccount
    fun encryptionFor(password: String): Keys = keysFor(password, QuickNoteCrypto.generateDataKey())

    // The typed current password is checked by the server, as the derived key it maps to.
    // Returns the new key cache, null for an account without encryption.
    fun changePassword(token: String, encrypted: Boolean, keyCache: KeyCache?, dataKey: String?, currentPassword: String, newPassword: String): KeyCache? {
        if (!encrypted) {
            post("/change-password", JSONObject().put("currentPassword", currentPassword).put("newPassword", newPassword), token)
            return null
        }

        val currentMasterKey = QuickNoteCrypto.deriveMasterKey(currentPassword, keyCache!!.salt)
        val next = QuickNoteCrypto.wrapUnder(newPassword, dataKey!!)
        post("/change-password", JSONObject()
            .put("currentPassword", QuickNoteCrypto.authKey(currentMasterKey))
            .put("newPassword", next.authKey)
            .put("encryption", JSONObject().put("salt", next.salt).put("wrappedKey", next.wrappedKey)), token)
        return KeyCache(next.salt, next.masterKey)
    }

    // a forgotten password: the phrase unlocks the data key here, and proves the account to the server
    fun resetPassword(email: String, phrase: String, newPassword: String) {
        val recovery = post("/recovery", JSONObject().put("email", email)) as JSONObject
        val recoveryMasterKey = QuickNoteCrypto.deriveMasterKey(QuickNoteCrypto.normalizePhrase(phrase), recovery.getString("recoverySalt"))

        val dataKey = try {
            QuickNoteCrypto.unwrapKey(recovery.getString("recoveryWrappedKey"), recoveryMasterKey)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid recovery phrase")
        }

        val next = QuickNoteCrypto.wrapUnder(newPassword, dataKey)
        post("/reset-password", JSONObject()
            .put("email", email)
            .put("recoveryPassword", QuickNoteCrypto.authKey(recoveryMasterKey))
            .put("password", next.authKey)
            .put("encryption", JSONObject().put("salt", next.salt).put("wrappedKey", next.wrappedKey)))
    }

    fun newRecoveryPhrase(token: String, dataKey: String): String {
        val phrase = QuickNoteCrypto.generatePhrase(wordlist)
        val recovery = QuickNoteCrypto.wrapUnder(QuickNoteCrypto.normalizePhrase(phrase), dataKey)
        post("/recovery-phrase", JSONObject()
            .put("recoverySalt", recovery.salt).put("recoveryWrappedKey", recovery.wrappedKey).put("recoveryPassword", recovery.authKey), token)
        return phrase
    }
}
