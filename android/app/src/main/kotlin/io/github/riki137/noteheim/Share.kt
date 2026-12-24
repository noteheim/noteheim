package io.github.riki137.noteheim

import kotlinx.serialization.Serializable

/* Public links to files. The same as web/src/lib/share.ts, which explains them. */

@Serializable data class Share(val token: String, val file_id: String, val message_id: String, val created_at: Long)

@Serializable data class ShareToken(val token: String)

suspend fun listShares() = Repo.api.call<List<Share>>("GET", "/api/shares")

suspend fun revokeShare(fileId: String) = Repo.api.call<Unit>("DELETE", "/api/files/$fileId/share")

suspend fun createShare(f: FileInfo) =
    Repo.api.call<ShareToken>("PUT", "/api/files/${f.id}/share", obj("data" to Notes(f.key).seal("share", Content(files = listOf(f))))).token

fun shareLink(f: FileInfo, token: String) = Repo.api.url("/s/$token#${f.key}")
