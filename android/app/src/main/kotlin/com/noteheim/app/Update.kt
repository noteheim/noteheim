package com.noteheim.app

import android.content.Context
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.UUID

@Serializable
data class Release(val version: String, val url: String)

/** New versions of the app. Android installs them only when they are signed with the same key as this one. */
object Updates {
    /** What this phone can be updated to. */
    val found = MutableStateFlow<Release?>(null)
    val busy = MutableStateFlow(false)

    /** Not the one of [Api], which adds the sign-in token to everything for its server. */
    private val http by lazy { OkHttpClient() }
    private var checked: Long? = null

    private fun prefs(context: Context) = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    /** Apps from Google Play are updated by Google Play. */
    fun byStore(context: Context): Boolean {
        if (PLAY) return true // whoever has installed it
        val packages = context.packageManager
        @Suppress("DEPRECATION")
        val store = if (Build.VERSION.SDK_INT >= 30) packages.getInstallSourceInfo(context.packageName).installingPackageName else packages.getInstallerPackageName(context.packageName)
        return store == "com.android.vending"
    }

    /** A debug build checks only with an address for development. */
    fun possible(context: Context) = !byStore(context) && !(BuildConfig.DEBUG && BuildConfig.CLOUD.startsWith("https://"))

    fun on(context: Context) = prefs(context).getBoolean("on", true)

    suspend fun switch(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("on", on).apply()
        checked = null
        found.value = null
        check(context)
    }

    /** A random number that says nothing about the phone or the account. */
    private fun id(context: Context) = prefs(context).run {
        getString("id", null) ?: UUID.randomUUID().toString().also { edit().putString("id", it).apply() }
    }

    /** Asks when the app starts, and then once a day. */
    suspend fun check(context: Context) {
        val now = SystemClock.elapsedRealtime()
        if (!on(context) || !possible(context) || checked.let { it != null && now - it < 24 * 3600_000 }) return
        try {
            val release = ask(context)
            checked = now
            if (on(context)) found.value = release
        } catch (_: IOException) {
            // Again the next time the app is opened.
        }
    }

    /** Asks right now, also when the app doesn't do it by itself. Throws when nobody could tell. */
    suspend fun checkNow(context: Context) {
        found.value = ask(context)
        checked = SystemClock.elapsedRealtime()
    }

    /** Null when this is the newest version. */
    private suspend fun ask(context: Context): Release? {
        val release = http.newCall(request(id(context))).run {
            try {
                when (it.code) {
                    200 -> json.decodeFromString<Release>(it.body.string())
                    204 -> null
                    else -> throw IOException("The check answered with ${it.code}")
                }
            } catch (e: IllegalArgumentException) {
                throw IOException(e) // Not an answer from us, like the sign-in page of a hotel's Wi-Fi.
            }
        }
        if (release == null) folder(context).deleteRecursively()
        return release
    }

    private fun request(id: String) =
        Request.Builder().url("${BuildConfig.CLOUD}/api/update/android/${BuildConfig.VERSION_NAME}").header("X-Device", id).build()

    private fun folder(context: Context) = File(context.cacheDir, "opened/update")

    /** Downloads the new version and hands it to the system installer. */
    suspend fun install(context: Context) {
        val release = found.value ?: return
        if (!busy.compareAndSet(false, true)) return
        try {
            val file = File(folder(context), "Noteheim-${release.version.filter { it.isDigit() || it == '.' }}.apk")
            if (!file.exists()) {
                folder(context).run { deleteRecursively(); mkdirs() }
                val partial = File(folder(context), ".partial")
                http.newCall(Request.Builder().url(release.url).build()).run { r ->
                    if (!r.isSuccessful) throw IOException("The download answered with ${r.code}")
                    partial.outputStream().use { r.body.byteStream().copyTo(it) }
                }
                if (!partial.renameTo(file)) throw IOException("rename failed")
            }
            if (!view(context, file, "application/vnd.android.package-archive")) throw IOException("There is no installer")
        } finally {
            busy.value = false
        }
    }
}
