/*
 * Parts of the effect are derived from DustDissolve (repgem-catalog,
 * packages/android/dust-dissolve-android); the rest is BeamOver's own.
 *
 * MIT License
 *
 * Copyright (c) 2026 ismnoiet
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package dev.hansholz.beamover.ui.dust

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.launch

private const val TAG = "BeamOverDust"

@Composable
internal fun <T> DustState.departing(
    items: List<T>,
    key: (T) -> String,
    arriving: ((T) -> DustArrival?)? = null,
    describe: (T) -> DustDeparture,
): List<T> {
    val memory = remember { DepartureMemory<T>() }
    val now = items.mapTo(HashSet(), key)
    val before = if (memory.started && arriving != null) memory.last.mapTo(HashSet(), key) else null
    val arrivals = if (before == null) emptyList() else items.filter { key(it) !in before }
    val gone = memory.last.filter { key(it).let { k -> k !in now && k !in memory.held && k !in memory.done } }
    val held = if (gone.isEmpty()) memory.held else memory.held + gone.associateBy(key)
    val shown = mergeHeld(memory.last, items, held, key)
    SideEffect {
        // Before the new cards' first draw, which happens later in this frame (lazy items are composed while the list
        // measures).
        if (arriving != null) arrivals.forEach { item -> arriving(item)?.let(::arrive) }
        memory.started = true
        if (gone.isNotEmpty()) {
            gone.forEach { memory.held[key(it)] = it }
            val keys = gone.map(key)
            // In the screen's scope: a new list arriving meanwhile must not cancel the snapshot.
            launchCapture(gone.map(describe)) {
                memory.done += keys
                keys.forEach { memory.held.remove(it) }
            }
        }
        memory.last = shown
        if (memory.done.isNotEmpty()) memory.done.retainAll(shown.mapTo(HashSet(), key))
    }
    return shown
}

private class DepartureMemory<T> {
    var started = false
    var last: List<T> = emptyList()
    val held = mutableStateMapOf<String, T>()
    val done = HashSet<String>()
}

private fun DustState.launchCapture(departures: List<DustDeparture>, then: () -> Unit) = scope.launch {
    try { capture(departures) } catch (e: Throwable) { Log.w(TAG, "dust failed", e) } finally { then() }
}
