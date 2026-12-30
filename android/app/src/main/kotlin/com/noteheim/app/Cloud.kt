package com.noteheim.app

import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/* The hosted service: plans, space and fair use. The same as web/src/lib/cloud.ts and limits.ts. */

const val CLOUD = BuildConfig.CLOUD

/** The website, where the scripts of others run: the check for robots and the payments. */
const val SITE = BuildConfig.SITE

/**
 * The app from Google Play. It shows no prices and nothing in it leads to a payment, also not over a page of the website.
 * The build checks that the code for payments isn't in it, so conditions have to use this directly.
 */
const val PLAY = BuildConfig.PLAY

@Serializable
data class Account(
    val plan: String,
    val used: Long,
    val space: Long,
    /** What happens to a file that doesn't fit: ask or always. */
    val full: String,
    /** Paid until then. */
    val until: Long? = null,
    val renews: Boolean = false,
    /** Paid by the year, when it could be by the month too. */
    val yearly: Boolean = false,
    val paid: Boolean = false,
    /** The plan has ended and there is more than fits. The oldest files will be deleted then. */
    val grace: Long? = null,
)

suspend fun getAccount() = Repo.api.call<Account>("GET", "/api/account")
suspend fun setFull(full: String) = Repo.api.call<Unit>("PATCH", "/api/account", obj("full" to full))

/**
 * Everything people read about the plans comes from here, so prices and texts change without a new version of the app.
 * [soon] is shown instead of the buttons while plans can't be bought.
 */
@Serializable
data class Plans(val plans: List<Plan>, val rows: List<Row>, val notes: List<Note>, val small: String, val links: String, val live: String = "", val lists: String = "", val soon: String = "") {
    @Serializable data class Plan(val id: String, val name: String, val price: String, val space: String, val note: String, val button: String, val year: Year? = null)
    @Serializable data class Year(val price: String, val button: String)
    @Serializable data class Row(val name: String, val values: List<String>)
    @Serializable data class Note(val title: String, val text: String)

    fun find(plan: String?) = plans.find { it.id == plan }
    /** None after the biggest one, or after one that isn't in the list. */
    fun after(plan: String?) = plans.zipWithNext().find { it.first.id == plan }?.second
}

private var plans: Plans? = null
suspend fun getPlans() = plans ?: Repo.api.call<Plans>("GET", "/plans.json").also { plans = it }

@Serializable data class WebPage(val url: String? = null, val confirm: Confirm? = null)
/** The saved card pays for another plan, so this is where people see how much. */
@Serializable data class Confirm(val text: String, val yes: String)

/** The page to pay on, or a question that needs a yes first. Neither when the plan has changed. */
suspend fun buy(plan: String, agreed: Boolean = false, yearly: Boolean = false) = Repo.api.call<WebPage>("POST", "/api/checkout", obj("plan" to plan, "agreed" to agreed, "yearly" to yearly))
suspend fun manage() = Repo.api.call<WebPage>("POST", "/api/portal").url

@Serializable data class Space(val files: Int, val bytes: Long, val from: Long = 0, val to: Long = 0)

suspend fun oldestFiles(need: Long) = Repo.api.call<Space>("GET", "/api/space?need=$need")

/** Only what the person has seen and agreed to, otherwise the server refuses it. */
suspend fun makeSpace(need: Long, s: Space) = Repo.api.call<Unit>("POST", "/api/space", obj("need" to need, "files" to s.files, "bytes" to s.bytes))

/** The files that are waiting for space, from the one in each note that didn't fit. */
fun waitingFiles(outbox: List<Op>) = outbox.filter { it.need > 0 }
    .flatMap { op -> op.files.drop(maxOf(0, op.files.indexOfFirst { sealedSize(it.size) == op.need })) }

/** Nothing is left when [left] is 0. [month]: it goes on next month and not tomorrow. */
fun limitText(kind: String, left: Long, then: String, month: Boolean, waiting: Int): String {
    val today = if (month) "this month" else "today"
    val period = if (month) "month" else "day"
    return when (kind) {
        "changes" ->
            if (left > 0) "You're on a roll $today! About $left more notes will sync, the rest after $then."
            else "That's a lot of notes for one $period. New ones are safe on this device and sync by themselves after $then."
        "uploads" ->
            if (left > 0) "You've added a lot of files $today. About $left more will upload, the rest after $then."
            else "Enough uploads for one $period. ${if (waiting > 1) "The remaining $waiting files go out by themselves" else "The rest goes out by itself"} after $then."
        "opens" ->
            if (left > 0) "You've been through a lot of files $today. About $left more will open, the rest after $then."
            else "No more new files until $then. Your notes and the pictures already on this device still work."
        "service" -> "Noteheim is having a busy day, and it's not you. Your notes are safe on this device and sync by themselves after $then."
        else -> "That's a lot for one $period. Your notes are safe on this device and sync by themselves after $then."
    }
}

/** "March 2025", "March to May 2025" or "November 2024 to May 2025" */
fun months(from: Long, to: Long): String {
    val name = SimpleDateFormat("MMMM yyyy", Locale.ENGLISH)
    val (a, b) = name.format(Date(from)) to name.format(Date(to))
    return if (a == b) a else "${if (a.takeLast(4) == b.takeLast(4)) a.dropLast(5) else a} to $b"
}
