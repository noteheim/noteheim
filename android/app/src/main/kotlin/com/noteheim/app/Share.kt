package com.noteheim.app

import kotlinx.serialization.Serializable

/* Public links to files, locations, checklists, snippets and polls. The same as web/src/lib/share.ts, which explains them. */

/** [file_id] is empty when the link leads to a note, which is a location, a checklist or a snippet with a [list], or a [poll]. */
@Serializable data class Share(val token: String, val file_id: String = "", val message_id: String = "", val created_at: Long, val list: LinkKind? = null, val poll: LinkKind? = null)

@Serializable data class ShareToken(val token: String)

sealed interface Shareable

private fun path(file: String, note: String) = if (file.isNotEmpty()) "/api/files/$file/share" else "/api/messages/$note/share"
private fun path(x: Shareable) = when (x) {
    is FileInfo -> path(x.id, "")
    is Message -> path("", x.id)
}

private fun keyFor(x: Shareable) = when (x) {
    is FileInfo -> x.key
    is Message -> shareKey(Repo.api.session.key, x.id)
}

suspend fun listShares() = Repo.api.call<List<Share>>("GET", "/api/shares")
suspend fun findShare(x: Shareable) = listShares().find { if (x is Message) it.file_id.isEmpty() && it.message_id == x.id else it.file_id == (x as FileInfo).id }

suspend fun revokeShare(x: Shareable) = Repo.api.call<Unit>("DELETE", path(x))
suspend fun revokeShare(s: Share) = Repo.api.call<Unit>("DELETE", if (s.poll != null) "/api/messages/${s.message_id}/poll/${s.poll}" else path(s.file_id, s.message_id))

suspend fun createShare(x: Shareable): String {
    val content = if (x is FileInfo) Content(files = listOf(x)) else Content((x as Message).body)
    val until = (x as? Message)?.let { parsePlace(it.body)?.live }
    val data = "data" to Notes(keyFor(x)).seal("share", content)
    try {
        return Repo.api.call<ShareToken>("PUT", path(x), if (until == null) obj(data) else obj(data, "until" to until)).token
    } catch (e: ApiException) {
        if (x is Message && e.status == 405) throw ApiException(405, "Your server is too old for links to locations. Update it first.")
        throw e
    }
}

fun shareLink(x: Shareable, token: String) = Repo.api.url("/s/$token#${keyFor(x)}")
