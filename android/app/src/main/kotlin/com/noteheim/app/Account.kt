package com.noteheim.app

import android.os.Build
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/* Signing in and everything else that needs the account's key. The same as web/src/lib/account.ts. */

private val device = "${Build.MANUFACTURER.replaceFirstChar(Char::uppercase)} ${Build.MODEL}"

suspend fun status(): Status {
    val s = Repo.api.call<Status>("GET", "/api/status")
    if (s.app != "noteheim") throw ApiException(0, "There is no Noteheim server at this address.")
    if (s.id == null) throw ApiException(0, "This server is too old for this app. Update the server first.")
    if (s.cloud != Repo.api.session.cloud) Repo.api.session = Repo.api.session.copy(cloud = s.cloud)
    if (Repo.local && !s.dates) throw ApiException(0, "This server is too old to keep the dates of your notes. Update the server first.")
    return s
}

private suspend fun passwordKeys(name: String, password: String) = fromPassword(status().id!!, name, password)

/** [code] is from the e-mail, [replace] is a device to sign out because there are too many, [empty] erases notes that no device can read anymore, [human] is from the check for robots. */
suspend fun signIn(name: String, password: String, setup: Boolean, code: String? = null, replace: Long? = null, empty: Boolean = false, human: String? = null) {
    val keys = passwordKeys(name, password)
    val path = if (setup) "/api/setup" else "/api/login"
    suspend fun login(legacy: String?) =
        Repo.api.call<Login>("POST", path, obj("name" to name.trim(), "auth" to keys.auth, "legacy" to legacy, "device" to device, "native" to true, "code" to code, "replace" to replace, "human" to human))
    var login = login(null)
    if (login.legacy != null) login = login(legacyHash(password, login.legacy))
    accept(login) { mine ->
        if (empty) Repo.api.call<Unit>("POST", "/api/empty", obj("auth" to keys.auth))
        accountKey(if (empty) login.copy(key = null) else login, keys.wrap, mine)
    }
}

suspend fun claim(pairCode: String, replace: Long? = null) {
    val secret = pairCode.substringAfter('.', "")
    if (!Regex("[0-9a-f]{64}").matches(secret)) throw ApiException(0, "This code is not complete. Create a new one in Settings.")
    status() // says whether it's the cloud
    val login = Repo.api.call<Login>("POST", "/api/pair/claim", obj("code" to pairCode.substringBefore('.'), "device" to device, "native" to true, "replace" to replace))
    accept(login) { unwrapKey(secret.hexToByteArray(), login.key!!) ?: throw ApiException(0, "This code doesn't work. Create a new one in Settings.") }
}

/** [key] gets the key that this phone already has for the same account, or an empty string. */
private suspend fun accept(login: Login, key: suspend (String) -> String) {
    val api = Repo.api
    val same = Repo.me.value?.id == login.user!!.id
    api.trial = login.token
    val session = try {
        Session(api.session.url, login.token, key(if (same) api.session.key else ""), login.user, api.session.cloud)
    } catch (e: Exception) {
        // Without the key this phone must not stay signed in.
        withContext(NonCancellable) { runCatching { api.call<Unit>("POST", "/api/logout") } }
        throw e
    } finally {
        api.trial = ""
    }
    Repo.signedIn(session)
}

private suspend fun accountKey(login: Login, wrap: ByteArray, mine: String): String {
    login.key?.let { unwrapKey(wrap, it) }?.let { return it }
    // There is no key yet, or the password was reset on the server, which can't do anything about the key.
    if (login.key != null && (mine.isEmpty() || !fits(mine))) {
        throw ApiException(0, "The password was reset on the server, but your notes are still locked with the old one. Sign in first on a device where you used Noteheim before, then here.", Refusal(locked = true))
    }
    val key = if (login.key != null) mine else newKey() // never one from an account on another server
    Repo.api.call<Unit>(
        "PUT", "/api/key",
        obj("key" to wrapKey(wrap, key), "replaces" to login.key, "old_notes_key" to if (login.key == null) oldNotesKey(key) else null),
    )
    return key
}

/** Whether the notes on the server can be read with this key. */
private suspend fun fits(key: String): Boolean {
    val first = Repo.api.call<Page>("GET", "/api/messages").messages.firstOrNull { it.data != null } ?: return true
    return Notes(key).open(first.id, first.data!!) != null
}

/** What the QR code says after the #. The server never sees the second half, which decrypts the key. */
suspend fun createPairCode(): String {
    val secret = newKey()
    val code = Repo.api.call<PairCode>("POST", "/api/pair", obj("key" to wrapKey(secret.hexToByteArray(), Repo.api.session.key))).code
    return "$code.$secret"
}

suspend fun changePassword(old: String, fresh: String) {
    val name = Repo.me.value!!.name
    val before = passwordKeys(name, old)
    val after = passwordKeys(name, fresh)
    Repo.api.call<Unit>("POST", "/api/password", obj("old" to before.auth, "new" to after.auth, "key" to wrapKey(after.wrap, Repo.api.session.key)))
}

/* Only in the cloud. */

enum class CodeKind { signup, reset }

/** The answer is the same whether or not the address has an account. The e-mail says it. */
suspend fun sendCode(kind: CodeKind, email: String, human: String) = Repo.api.call<Unit>("POST", "/api/$kind", obj("email" to email.trim(), "human" to human))

suspend fun tryCode(kind: CodeKind, email: String, code: String) = Repo.api.call<Unit>("POST", "/api/code", obj("kind" to kind, "email" to email.trim(), "code" to code))

suspend fun resetPassword(email: String, code: String, password: String) =
    Repo.api.call<Unit>("POST", "/api/reset", obj("email" to email.trim(), "code" to code, "auth" to passwordKeys(email, password).auth))

suspend fun deleteAccount(password: String) = Repo.api.call<Unit>("DELETE", "/api/account", obj("auth" to passwordKeys(Repo.me.value!!.name, password).auth))

/** The person's first device creates their key, so the admin never has it. */
suspend fun addPerson(name: String, password: String) =
    Repo.api.call<Unit>("POST", "/api/users", obj("name" to name, "auth" to passwordKeys(name, password).auth))
