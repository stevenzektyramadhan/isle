package io.github.stevenzektyramadhan.isle.domain

import io.github.stevenzektyramadhan.isle.model.RepeatMode
import io.github.stevenzektyramadhan.isle.model.TrackItem
import kotlin.random.Random

/** Synchronous queue/session state. The caller owns playback, lookup and stale-result cancellation. */
class QueueManager {
    sealed interface Origin {
        data object Manual : Origin
        data class Automatic(val radioMixLoaded: Boolean = false) : Origin
    }

    sealed interface Advance {
        data class Play(val track: TrackItem, val origin: Origin) : Advance
        data class Fetch(val anchor: TrackItem) : Advance
        data object Stopped : Advance
        data object LookupFailed : Advance
        data object RepeatedErrors : Advance
    }

    sealed interface Related {
        data class Tracks(val tracks: List<TrackItem>) : Related
        data object NoResults : Related
        data object Failure : Related
    }

    private val upcoming = ArrayDeque<TrackItem>()
    private val past = ArrayDeque<TrackItem>()
    private val ids = mutableSetOf<String>()
    private val titles = mutableSetOf<String>()
    private val fetchedAnchors = mutableSetOf<String>()
    private var pendingFetchAnchor: TrackItem? = null

    val queue: List<TrackItem> get() = upcoming.toList()
    val history: List<TrackItem> get() = past.toList()
    val attemptedIds: Set<String> get() = ids.toSet()
    val attemptedTitles: Set<String> get() = titles.toSet()
    var current: TrackItem? = null
        private set
    var anchor: TrackItem? = null
        private set
    var autoplayFetched: Boolean = false
        private set
    var autoplayExhausted: Boolean = false
        private set
    var consecutiveErrors: Int = 0
        private set

    /** Call after successful input resolution; an empty result leaves the session unchanged. */
    fun acceptInput(tracks: List<TrackItem>): TrackItem? {
        val first = tracks.firstOrNull() ?: return null
        consecutiveErrors = 0
        anchor = first
        ids.clear()
        titles.clear()
        fetchedAnchors.clear()
        pendingFetchAnchor = null
        autoplayFetched = false
        autoplayExhausted = false
        current?.let(::pushHistory)
        upcoming.clear()
        upcoming.addAll(tracks.drop(1))
        return activate(first)
    }

    /** Call on manual submission even when resolution later fails. */
    fun resetErrors() { consecutiveErrors = 0 }

    fun clearQueue() { upcoming.clear() }

    fun playNext(track: TrackItem) { autoplayExhausted = false; upcoming.addFirst(track) }
    fun enqueue(track: TrackItem) { autoplayExhausted = false; upcoming.addLast(track) }

    fun playAt(index: Int): TrackItem? {
        if (index !in upcoming.indices) return null
        resetErrors()
        current?.let(::pushHistory)
        val selected = upcoming.removeAt(index)
        return activate(selected)
    }

    fun shuffleQueue(random: Random = Random.Default): Boolean {
        if (upcoming.size < 2) return false
        val shuffled = upcoming.toMutableList().apply { shuffle(random) }
        upcoming.clear()
        upcoming.addAll(shuffled)
        return true
    }

    fun remove(index: Int): Boolean = if (index in upcoming.indices) { upcoming.removeAt(index); true } else false
    fun move(from: Int, to: Int): Boolean {
        if (from !in upcoming.indices || to !in upcoming.indices || from == to) return false
        upcoming.add(to, upcoming.removeAt(from))
        return true
    }
    fun restore(track: TrackItem?, tracks: List<TrackItem>) {
        upcoming.clear(); upcoming.addAll(tracks); past.clear(); ids.clear(); titles.clear()
        fetchedAnchors.clear(); pendingFetchAnchor = null
        current = null; anchor = track; autoplayFetched = false; autoplayExhausted = false; consecutiveErrors = 0
        track?.let(::activate)
    }

    /** Stop playback without resetting the queue, history or autoplay session. */
    fun stop() { current = null }

    fun nextAutoplayAnchor(lastTrack: TrackItem? = current): TrackItem? {
        if (autoplayExhausted) return null
        val candidate = if (!autoplayFetched) anchor else (lastTrack ?: anchor)
        return candidate?.takeIf { it.id !in fetchedAnchors }
    }

    fun previous(): TrackItem? {
        resetErrors()
        val previous = past.removeLastOrNull() ?: return null
        current?.let(upcoming::addFirst)
        return activate(previous)
    }

    fun advance(origin: Origin, autoplayEnabled: Boolean, repeatMode: RepeatMode = RepeatMode.OFF): Advance {
        when (origin) {
            Origin.Manual -> resetErrors()
            is Origin.Automatic -> {
                if (consecutiveErrors >= 3) return Advance.RepeatedErrors
                val active = current
                if (repeatMode == RepeatMode.ONE && active != null) {
                    return Advance.Play(active, origin)
                }
            }
        }
        val previousCurrent = current
        previousCurrent?.let(::pushHistory)
        current = null
        val next = upcoming.removeFirstOrNull()
        if (next != null) return Advance.Play(activate(next), origin)
        if (repeatMode == RepeatMode.ALL && past.isNotEmpty()) {
            upcoming.addAll(past)
            past.clear()
            val restarted = upcoming.removeFirstOrNull()
            if (restarted != null) return Advance.Play(activate(restarted), origin)
        }
        val mixLoaded = origin is Origin.Automatic && origin.radioMixLoaded
        val fetchAnchor = nextAutoplayAnchor(previousCurrent)
        return if (!mixLoaded && autoplayEnabled && fetchAnchor != null) {
            pendingFetchAnchor = fetchAnchor
            Advance.Fetch(fetchAnchor)
        } else Advance.Stopped
    }

    /** Complete a requested fetch only if it still belongs to the current session/advance. */
    fun completeAutoplay(result: Related, origin: Origin): Advance {
        val fetched = pendingFetchAnchor ?: anchor
        pendingFetchAnchor = null
        return when (result) {
            Related.Failure -> Advance.LookupFailed
            Related.NoResults -> {
                autoplayFetched = true
                autoplayExhausted = true
                fetched?.id?.let(fetchedAnchors::add)
                Advance.Stopped
            }
            is Related.Tracks -> {
                autoplayFetched = true
                fetched?.id?.let(fetchedAnchors::add)
                upcoming.addAll(result.tracks.filter { it.id !in ids && canonicalTitle(it.title) !in titles })
                val next = upcoming.removeFirstOrNull()
                if (next == null) {
                    autoplayExhausted = true
                    Advance.Stopped
                } else {
                    if (fetched != null) anchor = fetched
                    val nextOrigin = when (origin) {
                        Origin.Manual -> Origin.Manual
                        is Origin.Automatic -> Origin.Automatic(radioMixLoaded = true)
                    }
                    Advance.Play(activate(next), nextOrigin)
                }
            }
        }
    }

    /** Record the result of the most recent non-stale playback activation. */
    fun activationSucceeded() { resetErrors() }
    fun activationFailed() { if (consecutiveErrors < Int.MAX_VALUE) consecutiveErrors++ }

    private fun activate(track: TrackItem): TrackItem {
        current = track
        ids.add(track.id)
        titles.add(canonicalTitle(track.title))
        return track
    }

    private fun pushHistory(track: TrackItem) {
        past.addLast(track)
        if (past.size > 200) past.removeFirst()
    }
}
