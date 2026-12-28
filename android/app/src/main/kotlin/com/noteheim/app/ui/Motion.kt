package com.noteheim.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/* How things come, go and change places. Compose leaves all of it out when animations are turned off in the phone's settings. */

/** One thing in the place of another. */
fun swap() = ContentTransform(fadeIn(tween(150)), fadeOut(tween(120)), sizeTransform = null)

/** The next page of several. It comes from a [side]: -1 is the left, 1 the right one. */
fun turn(side: Int) = ContentTransform(fadeIn(tween(180)) + slideInHorizontally(tween(180)) { side * it / 16 }, fadeOut(tween(90)), sizeTransform = null)

/** What is here for the first time fades in. With [still] it's just there. */
@Composable
fun arriving(still: Boolean = false): Modifier {
    val here = remember { Animatable(if (still) 1f else 0f) }
    LaunchedEffect(Unit) { here.animateTo(1f, tween(180)) }
    return Modifier.graphicsLayer { alpha = here.value }
}

/** What is under it glides when the height of this changes. */
fun Modifier.smooth() = animateContentSize(tween(180))

/** A part that folds up when there is null, with the last of what was in it. */
@Composable
fun <T : Any> Coming(what: T?, content: @Composable (T) -> Unit) {
    var last by remember { mutableStateOf(what) }
    if (what != null) last = what
    AnimatedVisibility(what != null, enter = expandVertically(tween(180)) + fadeIn(tween(150)), exit = shrinkVertically(tween(150)) + fadeOut(tween(120))) {
        last?.let { content(it) }
    }
}

/** The rows of a list. One that is gone folds up, so that it's clear which one it was. */
@Composable
fun <T : Any> Rows(all: List<T>, id: (T) -> Any, row: @Composable (T) -> Unit) {
    val before = remember { arrayOf(all) }
    val shown = remember(all) { withGone(before[0], all, id).also { before[0] = it } }
    val here = remember(all) { all.mapTo(HashSet(), id) }
    Column(arriving()) {
        for (x in shown) key(id(x)) { Coming(x.takeIf { id(it) in here }) { Box(Modifier.padding(bottom = 10.dp)) { row(it) } } }
    }
}

/** [now], and what only was there [before], in its old place. */
fun <T> withGone(before: List<T>, now: List<T>, id: (T) -> Any): List<T> {
    val here = now.mapTo(HashSet(), id)
    val all = now.toMutableList()
    before.forEachIndexed { i, x -> if (id(x) !in here) all.add(minOf(i, all.size), x) }
    return all
}
