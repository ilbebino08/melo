/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import `in`.melo.data.Music
import `in`.melo.data.MusicKind
import `in`.melo.data.youtube.YTM_TRACK_PREFIX
import `in`.melo.playback.isQueued
import `in`.melo.playback.NormalizingAudioSink
import `in`.melo.playback.StableSessionPlayer
import `in`.melo.playback.WaitingSongs
import `in`.melo.playback.musicOf
import `in`.melo.playback.playableItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Keeps this device's player and its room in step. Lives in the playback service, so a room
 * survives the app going to the background and the screen going off, which is most of what
 * listening together looks like.
 *
 * **On the host** the player is the truth. Its changes (track, queue, play, pause, seek) are
 * published, each pinned to the server instant it happened at, and a slow check re-anchors the room
 * when the host's own playback stalled. What a listener changes in the room (its queue, its song, play,
 * pause, seek) is made in the host's player too, see [planQueueEdits].
 *
 * **On a listener** the room is the truth. Its state is written straight to the deck underneath the
 * session player, so nothing this class does comes back to it as a command, while the listener's own
 * seeks and queue changes are refused at the session ([StableSessionPlayer.gate]). Pausing stays the
 * listener's own: it mutes this device, and playing again catches up with the room.
 *
 * Following converges on [Together.roomPositionMs], the room's position read on this device's
 * clock. A seek is audible, so drift is corrected only past [DRIFT_LIMIT_MS] on a few readings in a
 * row, then left to settle; a correction also learns how long this device takes to start again
 * after a seek ([seekLeadMs]) and aims that far ahead next time.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class TogetherSync(
    private val context: Context,
    private val scope: CoroutineScope,
    /** Read fresh every time: the service may rebuild its players. */
    private val session: () -> StableSessionPlayer?,
) {
    private var stateJob: Job? = null
    private var tickJob: Job? = null
    private var listening: StableSessionPlayer? = null

    // Host side: what was last sent, so nothing is sent twice before its echo lands.
    private var sentIds: List<String>? = null
    /** The room's queue as the server last had it; null until this host has published. */
    private var roomIds: List<String>? = null
    /** The room may hold another queue than this player: compare again even when nothing changed here. */
    private var queueDirty = false
    /** Sent a second time because the room answered with something else, so not a third. */
    private var resentIds: List<String>? = null
    private var sentTrackId: String? = null
    private var sentPlaying: Boolean? = null
    private var trackDirty = true
    private var seekDirty = false
    private var publishJob: Job? = null
    private val hostDrift = ArrayList<Long>(DRIFT_READINGS)

    // Listener side.
    private var loadingId: String? = null
    private var alignedSeq = -1L
    private var lastAnchor: Triple<Long, Long, Boolean>? = null
    private var driftStrikes = 0
    private var driftCooldownUntilMs = 0L
    /** The listener paused this device; the room plays on without it until they play again. */
    @Volatile private var locallyPaused = false
    private var seekLeadMs = 0L
    private var correctedAtMs = 0L
    private val settledDrift = ArrayList<Long>(SETTLE_READINGS)

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_MEDIA_METADATA_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED))
                NearbyRooms.onPlayback(player.currentMediaItem?.takeIf { player.playWhenReady && (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING) }?.let(::musicOf)?.let { it.title to it.subtitle })
            if (!Together.state.value.isHost) return
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) trackDirty = true
            if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_POSITION_DISCONTINUITY)) schedulePublish()
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK && oldPosition.mediaItemIndex == newPosition.mediaItemIndex) seekDirty = true
        }
    }

    fun start() {
        val player = session() ?: return
        listening = player
        player.addListener(listener)
        player.gate = StableSessionPlayer.CommandGate(::allows)
        stateJob = scope.launch {
            Together.state.map { Role(it.code, it.isHost, it.connection == Together.Connection.LIVE, it.isHost || it.listenHere) }
                .distinctUntilChanged()
                .collect { onRole(it) }
        }
        scope.launch {
            Together.state.map { it.queue to it.playback.seq }.distinctUntilChanged().collect { reconcile() }
        }
        scope.launch { Together.changes.collect { onHostChange(it) } }
    }

    fun stop() {
        stateJob?.cancel(); tickJob?.cancel(); publishJob?.cancel()
        listening?.removeListener(listener)
        listening?.gate = null
        listening = null
    }

    private data class Role(val code: String?, val host: Boolean, val live: Boolean, val listening: Boolean)

    private fun onRole(role: Role) {
        tickJob?.cancel()
        resetHost(); resetListener()
        hush(role)
        if (role.code == null) {
            locallyPaused = false
            return
        }
        if (!role.host) deck()?.repeatMode = Player.REPEAT_MODE_OFF
        tickJob = scope.launch {
            while (isActive) {
                if (Together.state.value.isHost) hostTick() else reconcile()
                delay(TICK_MS)
            }
        }
        if (role.host && role.live) schedulePublish()
    }

    private var unhushJob: Job? = null

    /**
     * A phone that only controls the room plays along without a sound. When it stops being one because
     * it left, or because the room fell to it, it pauses first: music must not start on its own there.
     */
    private fun hush(role: Role) {
        unhushJob?.cancel()
        if (role.code != null && !role.listening) { NormalizingAudioSink.silenced = true; return }
        if (!NormalizingAudioSink.silenced) return
        if (role.code != null && !role.host) { NormalizingAudioSink.silenced = false; return }
        deck()?.pause()
        if (role.host) Together.setListenHere(true)
        unhushJob = scope.launch { delay(UNHUSH_AFTER_MS); NormalizingAudioSink.silenced = false }
    }

    private fun deck(): Player? = session()?.current

    /**
     * The session's answer to a controller. A listener the host lets move the music does it with the
     * usual controls: the command goes to the room, and comes back to this player with its new state.
     * Any other listener may pause and play here, and nothing else that moves the music.
     */
    private fun allows(command: Int, playWhenReady: Boolean, positionMs: Long): Boolean {
        val room = Together.state.value
        if (!room.following) return true
        if (room.canControl && sentToRoom(room, command, playWhenReady, positionMs)) return false
        return when (command) {
            Player.COMMAND_PLAY_PAUSE -> {
                locallyPaused = !playWhenReady
                if (playWhenReady) {
                    // Coming back is a catch-up with the room, not a control sent to it.
                    alignedSeq = -1
                    scope.launch { reconcile() }
                    false
                } else true
            }
            else -> {
                if (command in SKIP_AND_SEEK) explainRefusal()
                false
            }
        }
    }

    private fun sentToRoom(room: Together.State, command: Int, playWhenReady: Boolean, positionMs: Long): Boolean {
        val at = Together.roomPositionMs() ?: room.playback.positionMs
        val row = roomQueueIndexOf(room.queue, room.playback, room.playback.track?.videoId)
        when (command) {
            Player.COMMAND_PLAY_PAUSE -> when {
                !playWhenReady -> Together.pause(at)
                // The room plays already: only this phone was silent, and catches up by itself.
                room.playback.isPlaying -> return false
                else -> { locallyPaused = false; Together.play(at, null) }
            }
            // With no place in the queue for a moment, the server's next song would be the oldest one played.
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> if (row >= 0) Together.next()
            // As on any player: back to the start of a song well under way, else to the one before.
            Player.COMMAND_SEEK_TO_PREVIOUS -> if (row > 0 && at <= PREVIOUS_WITHIN_MS) Together.previous() else Together.seek(0, null)
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> if (row > 0) Together.previous() else Together.seek(0, null)
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD -> Together.seek(positionMs.coerceAtLeast(0), null)
            else -> return false
        }
        return true
    }

    private var explainedAtMs = 0L

    /** A skip or a seek that does nothing would look broken: say once in a while who has the controls. */
    private fun explainRefusal() {
        val now = SystemClock.elapsedRealtime()
        if (now - explainedAtMs < EXPLAIN_EVERY_MS) return
        explainedAtMs = now
        Together.notice(`in`.melo.R.string.together_host_controls)
    }

    // ------------------------------------------------------------------------------------ host --

    private fun resetHost() {
        sentIds = null; roomIds = null; resentIds = null; queueDirty = false
        sentTrackId = null; sentPlaying = null
        trackDirty = true; seekDirty = false
        hostDrift.clear()
    }

    private fun schedulePublish() {
        publishJob?.cancel()
        publishJob = scope.launch { delay(PUBLISH_DEBOUNCE_MS); publish() }
    }

    private fun publish() {
        val room = Together.state.value
        if (!room.isHost || room.connection != Together.Connection.LIVE) return
        val player = session() ?: return
        val current = player.currentMediaItem
        val position = player.currentPosition.coerceAtLeast(0)
        val playing = player.playWhenReady
        if (current == null || !shareable(current)) {
            // Off the catalogue (a file on this phone): nobody else can play it, so the room waits.
            if (sentPlaying != false) { Together.pause(Together.roomPositionMs() ?: 0); sentPlaying = false }
            if (roomIds == null) roomIds = room.queue.items.map(RoomTrack::videoId)
            return
        }
        val (queue, at) = window(player)
        val ids = queue.map(RoomTrack::videoId)
        val held = roomIds ?: room.queue.items.map(RoomTrack::videoId)
        val anchor = Together.serverNowMs()
        val newTrack = trackDirty || sentTrackId != current.mediaId
        // The server fits a queue around the song the room is on. So the song goes first when the room's
        // queue has it, which it does when the queue moves on; for a new list the queue must go first.
        val inRoom = roomQueueIndexOf(room.queue, room.playback, current.mediaId)
        if (newTrack && inRoom >= 0) Together.setTrack(roomTrack(current), position, playing, inRoom, anchor)
        if ((queueDirty || ids != sentIds) && ids != held) Together.setQueue(queue, at)
        roomIds = held
        sentIds = ids
        queueDirty = false
        if (newTrack) {
            if (inRoom < 0) Together.setTrack(roomTrack(current), position, playing, at, anchor)
            sentTrackId = current.mediaId; sentPlaying = playing
            trackDirty = false; seekDirty = false
            return
        }
        if (sentPlaying != playing) {
            if (playing) Together.play(position, anchor) else Together.pause(position)
            sentPlaying = playing; seekDirty = false
            return
        }
        if (seekDirty) {
            Together.seek(position, anchor)
            seekDirty = false
        }
    }

    /** The part of the queue the room gets: a few songs played, the current one and those after it, and where the current one is in it. */
    private fun window(player: Player): Pair<List<RoomTrack>, Int> {
        val index = player.currentMediaItemIndex
        val played = ArrayDeque<RoomTrack>()
        for (i in index - 1 downTo 0) {
            if (played.size >= MAX_PLAYED) break
            val item = player.getMediaItemAt(i)
            if (shareable(item)) played.addFirst(roomTrack(item))
        }
        val coming = ArrayList<RoomTrack>()
        for (i in index until player.mediaItemCount) {
            if (coming.size >= MAX_QUEUE) break
            val item = player.getMediaItemAt(i)
            if (shareable(item)) coming += roomTrack(item)
        }
        return fitRoomQueue(played + coming, played.size, HOST_QUEUE_BYTES, Together::bytesOf)
    }

    /**
     * Re-anchors the room when the host's own playback stalled (buffering, a blend that ran long),
     * since the room's clock ran on meanwhile and every listener would be ahead of the host.
     */
    private fun hostTick() {
        val room = Together.state.value
        if (room.connection != Together.Connection.LIVE || !room.clockSynced) return
        if (roomIds == null) { schedulePublish(); return }
        val player = session() ?: return
        if (!player.playWhenReady || player.playbackState != Player.STATE_READY || !room.playback.isPlaying ||
            player.currentMediaItem?.mediaId != room.playback.track?.videoId) { hostDrift.clear(); return }
        val want = Together.roomPositionMs() ?: return
        val actual = player.currentPosition
        hostDrift += actual - want
        if (hostDrift.size < DRIFT_READINGS) return
        val drift = hostDrift.sorted()[DRIFT_READINGS / 2]
        hostDrift.clear()
        if (abs(drift) > if (Together.tightSync.value && room.syncMatters) HOST_DRIFT_LIMIT_MS else HOST_LOOSE_LIMIT_MS) {
            Log.i(TAG, "re-anchoring the room by ${drift}ms")
            Together.seek(actual, Together.serverNowMs())
        }
    }

    /** The room changed: what a listener did is done in this host's player, whose own events then tell the room. */
    private fun onHostChange(change: RoomChange) {
        val room = Together.state.value
        // Before the first publish the room still has another host's word, or an older one of this host.
        if (!room.isHost || roomIds == null) return
        val me = room.you?.memberId
        if (change.queue.seq != change.queueBefore.seq) {
            val byListener = change.queueBy != null && change.queueBy != me
            if (byListener) applyGuestQueue(change)
            roomIds = change.queue.items.map(RoomTrack::videoId)
            settleQueue(byListener)
        }
        val by = change.playback.updatedBy
        if (change.playback.seq != change.playbackBefore.seq && by != null && by != me) applyGuestControl(change)
    }

    /**
     * Publishes again when the room was left with another queue than this player's: the songs past the
     * window that a removal let in, or this host's own change that crossed a listener's.
     */
    private fun settleQueue(byListener: Boolean) {
        val deck = deck()?.takeIf { it.mediaItemCount > 0 } ?: return
        val ids = window(deck).first.map(RoomTrack::videoId)
        if (ids == roomIds) { resentIds = null; return }
        if (!byListener) {
            if (ids == resentIds) return
            resentIds = ids
        }
        queueDirty = true
        schedulePublish()
    }

    /** Makes a listener's change to the queue in this player, around the song playing. */
    private fun applyGuestQueue(change: RoomChange) {
        val deck = deck() ?: return
        val first = if (deck.mediaItemCount == 0) 0 else deck.currentMediaItemIndex + 1
        val after = upcomingOf(change.queue, change.playback)
        val plan = planQueueEdits(
            before = upcomingOf(change.queueBefore, change.playbackBefore).map(RoomTrack::videoId),
            rows = (first until deck.mediaItemCount).map { deck.getMediaItemAt(it).mediaId },
            after = after.map(RoomTrack::videoId),
        )
        if (plan.clear) {
            // First, or the app's player would fill the queue again from the songs it holds back.
            WaitingSongs.clear()
            if (first < deck.mediaItemCount) deck.removeMediaItems(first, deck.mediaItemCount)
            return
        }
        for (edit in plan.edits) when (edit) {
            is QueueEdit.Remove -> deck.removeMediaItem(first + edit.at)
            is QueueEdit.Move -> deck.moveMediaItem(first + edit.from, first + edit.to)
            is QueueEdit.Insert -> after[edit.item].let {
                deck.addMediaItem(first + edit.at, playableItem(context, music(it), queued = !it.fromAutoplay))
            }
        }
    }

    /** Moves the music as a listener did. The deck is written directly: the session's view of a queue just edited lags. */
    private fun applyGuestControl(change: RoomChange) {
        val deck = deck() ?: return
        val target = change.playback
        val before = change.playbackBefore
        val track = target.track ?: return
        val want = roomPositionAt(target, Together.serverNowMs()) ?: target.positionMs
        val currentId = deck.currentMediaItem?.mediaId
        val sameTrack = track.videoId == before.track?.videoId
        val steps = (target.queueIndex - before.queueIndex)
            .takeIf { target.queueSeq == before.queueSeq && target.queueIndex >= 0 && before.queueIndex >= 0 }
        // Only a listener's own change of song moves this player: a pause that crossed this host's skip still names the old one.
        val picked = !sameTrack || (steps != null && steps != 0)
        if (picked && (currentId != track.videoId || sameTrack)) {
            val ids = (0 until deck.mediaItemCount).map { deck.getMediaItemAt(it).mediaId }
            val row = hostRowOf(ids, deck.currentMediaItemIndex, track.videoId, steps.takeIf { currentId == before.track?.videoId })
                ?: (if (ids.isEmpty()) 0 else deck.currentMediaItemIndex + 1).also {
                    deck.addMediaItem(it, playableItem(context, music(track), queued = true))
                }
            deck.seekTo(row, want)
        } else if (currentId == track.videoId && abs(deck.currentPosition - want) > GUEST_SEEK_MS) deck.seekTo(want)
        if (!picked && deck.currentMediaItem?.let(::shareable) == false) {
            // A file only this phone has plays on, whatever was done to the song the room still shows: the room waits.
            sentPlaying = null
            schedulePublish()
            return
        }
        // A seek says nothing of playing: it may have crossed this host's own pause.
        if (!picked && target.isPlaying == before.isPlaying) return
        if (target.isPlaying && (deck.playerError != null || deck.playbackState == Player.STATE_IDLE)) deck.prepare()
        if (deck.playWhenReady != target.isPlaying) if (target.isPlaying) deck.play() else deck.pause()
    }

    // -------------------------------------------------------------------------------- listener --

    private fun resetListener() {
        endTrim()
        loadingId = null; alignedSeq = -1; lastAnchor = null; driftStrikes = 0
    }

    private fun reconcile() {
        val room = Together.state.value
        if (!room.following) return
        val deck = deck() ?: return
        if (!deck.isPlaying) endTrim()
        val target = room.playback
        val track = target.track ?: run { if (deck.playWhenReady) deck.pause(); return }
        if (deck.currentMediaItem?.mediaId != track.videoId) { load(room); return }
        loadingId = null
        reconcileQueue(room, deck)
        if (locallyPaused) { if (deck.playWhenReady) deck.pause(); return }
        // A chime or a call holds the audio for a moment; the playhead is frozen, not behind.
        if (deck.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) return
        if (!target.isPlaying) {
            if (deck.playWhenReady) deck.pause()
            if (abs(deck.currentPosition - target.positionMs) > PAUSED_TOLERANCE_MS) deck.seekTo(target.positionMs)
            return
        }
        // A playing room cannot be joined in time on an unmeasured clock.
        if (!room.clockSynced) return
        val want = Together.roomPositionMs() ?: return
        if (!deck.playWhenReady) {
            deck.seekTo(want + seekLeadMs)
            deck.play()
            correctedAtMs = SystemClock.elapsedRealtime()
            settledDrift.clear()
            alignedSeq = target.seq
            return
        }
        if (deck.playbackState != Player.STATE_READY) { driftStrikes = 0; return }
        val drift = deck.currentPosition - want
        val now = SystemClock.elapsedRealtime()
        // The settled readings after a correction say how late this device restarts. One reading
        // is noisy and a cold start is far slower than a seek, so average a few and move part way.
        if (correctedAtMs != 0L && now - correctedAtMs > SETTLE_MS) {
            settledDrift += drift
            if (settledDrift.size >= SETTLE_READINGS) {
                val late = settledDrift.average().toLong()
                settledDrift.clear()
                correctedAtMs = 0L
                seekLeadMs = (seekLeadMs - (late / 2).coerceIn(-MAX_LEAD_STEP_MS, MAX_LEAD_STEP_MS)).coerceIn(0, MAX_SEEK_LEAD_MS)
            }
        }
        val anchor = Triple(target.anchorMs, target.positionMs, target.isPlaying)
        if (target.seq != alignedSeq) {
            alignedSeq = target.seq
            val moved = anchor != lastAnchor
            lastAnchor = anchor
            // A control the host just made: everyone lands on it, not only those past the drift limit.
            if (moved && abs(drift) > if (room.syncMatters) ALIGN_TOLERANCE_MS else HOST_LOOSE_LIMIT_MS) { correct(deck, want, now); return }
        }
        // Unheard, this phone only has to show about the right place.
        if (abs(drift) <= if (room.syncMatters) DRIFT_LIMIT_MS else HOST_LOOSE_LIMIT_MS) { driftStrikes = 0; trim(room, deck, drift); return }
        if (now < driftCooldownUntilMs || ++driftStrikes < DRIFT_STRIKES) return
        Log.i(TAG, "correcting ${drift}ms of drift")
        driftStrikes = 0
        driftCooldownUntilMs = now + DRIFT_COOLDOWN_MS
        correct(deck, want, now)
    }

    private val smallDrift = ArrayList<Long>(DRIFT_READINGS)
    private var trimJob: Job? = null

    /** Closes a small gap by playing a touch faster or slower for a moment: a seek would be heard as a skip. */
    private fun trim(room: Together.State, deck: Player, drift: Long) {
        if (!Together.tightSync.value || !room.syncMatters) { endTrim(); return }
        // Still settling after a seek, already closing a gap, or a blend holds the speed.
        if (correctedAtMs != 0L || trimJob?.isActive == true || deck.playbackParameters.speed != 1f ||
            !deck.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) { smallDrift.clear(); return }
        smallDrift += drift
        if (smallDrift.size < DRIFT_READINGS) return
        val gap = smallDrift.sorted()[DRIFT_READINGS / 2]
        Log.d(TAG, "off the room by ${gap}ms, readings ${smallDrift.min()}..${smallDrift.max()}")
        smallDrift.clear()
        val (speed, forMs) = trimFor(gap) ?: return
        Log.i(TAG, "easing out ${gap}ms of drift")
        deck.setPlaybackSpeed(speed)
        trimJob = scope.launch {
            try { delay(forMs) } finally { if (deck.playbackParameters.speed == speed) deck.setPlaybackSpeed(1f) }
        }
    }

    private fun endTrim() {
        trimJob?.cancel()
        smallDrift.clear()
    }

    private fun correct(deck: Player, want: Long, now: Long) {
        endTrim()
        deck.seekTo(want + seekLeadMs)
        correctedAtMs = now
        settledDrift.clear()
    }

    /** Puts the room's running order on this player, prepared where the room is. */
    private fun load(room: Together.State) {
        val track = room.playback.track ?: return
        if (loadingId == track.videoId) return
        loadingId = track.videoId
        scope.launch {
            val index = roomQueueIndexOf(room.queue, room.playback, track.videoId)
            val queue = if (index >= 0) room.queue.items else listOf(track)
            val start = if (index >= 0) index else 0
            val items = withContext(Dispatchers.Default) { queue.map { playableItem(context, music(it), queued = !it.fromAutoplay) } }
            val deck = deck() ?: run { loadingId = null; return@launch }
            // Read after the build: the room has moved on while the items were made.
            val startAt = Together.roomPositionMs() ?: room.playback.positionMs
            deck.setMediaItems(items, start, startAt + if (room.playback.isPlaying) seekLeadMs else 0)
            deck.prepare()
            alignedSeq = room.playback.seq
            lastAnchor = Triple(room.playback.anchorMs, room.playback.positionMs, room.playback.isPlaying)
            if (room.playback.isPlaying && room.clockSynced && !locallyPaused) {
                deck.play()
                correctedAtMs = SystemClock.elapsedRealtime()
            }
        }
    }

    /** Keeps what follows the current song equal to the room's, without touching the song itself. */
    private fun reconcileQueue(room: Together.State, deck: Player) {
        val at = roomQueueIndexOf(room.queue, room.playback, room.playback.track?.videoId)
        if (at < 0) return
        val want = room.queue.items.drop(at + 1)
        val current = deck.currentMediaItemIndex
        val first = current + 1
        // The rows that already agree stay, with what is buffered of the next song.
        var same = 0
        while (same < want.size && first + same < deck.mediaItemCount && deck.getMediaItemAt(first + same).mediaId == want[same].videoId) same++
        if (first + same < deck.mediaItemCount) deck.removeMediaItems(first + same, deck.mediaItemCount)
        if (same < want.size) deck.addMediaItems(want.drop(same).map { playableItem(context, music(it), queued = !it.fromAutoplay) })
        // Loaded before the room's queue came: without the songs played, "previous" would have nowhere to go.
        if (current == 0 && at > 0) deck.addMediaItems(0, room.queue.items.take(at).map { playableItem(context, music(it), queued = false) })
    }

    companion object {
        private const val TAG = "MeloTogether"
        const val TICK_MS = 700L
        /** Past this two phones in one room are heard as an echo; below it two decoders simply differ. */
        const val DRIFT_LIMIT_MS = 250L
        const val DRIFT_STRIKES = 3
        const val DRIFT_COOLDOWN_MS = 6_000L
        const val PAUSED_TOLERANCE_MS = 400L
        const val ALIGN_TOLERANCE_MS = 150L
        const val SETTLE_MS = 2_500L
        const val MAX_SEEK_LEAD_MS = 1_500L
        const val SETTLE_READINGS = 3
        const val MAX_LEAD_STEP_MS = 400L
        const val PUBLISH_DEBOUNCE_MS = 150L
        /** Readings whose median is acted on: one alone can be tens of milliseconds off. */
        const val DRIFT_READINGS = 5
        /** With [TRIM_FROM_MS], the most two phones may differ is under the 25 ms or so where an echo starts. */
        const val HOST_DRIFT_LIMIT_MS = 12L
        const val HOST_LOOSE_LIMIT_MS = 400L
        const val TRIM_FROM_MS = 8L
        const val TRIM_RATE = 0.02f

        /** The speed that closes a gap of [driftMs], and for how long; null when it is too small to hear. */
        fun trimFor(driftMs: Long): Pair<Float, Long>? =
            if (abs(driftMs) < TRIM_FROM_MS) null
            else (if (driftMs > 0) 1f - TRIM_RATE else 1f + TRIM_RATE) to (abs(driftMs) / TRIM_RATE).toLong()
        /** A listener's seek, against the little their screen and the host's player differ anyway. */
        const val GUEST_SEEK_MS = 1_000L
        /** Past the fade a pause may end with. */
        const val UNHUSH_AFTER_MS = 1_000L
        const val EXPLAIN_EVERY_MS = 4_000L
        /** The controls a listener reaches for to move the music, which only the host can. */
        private val SKIP_AND_SEEK = setOf(
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE,
        )
        /** The songs to come a room holds, the server's own limit. */
        const val MAX_COMING = 25
        /** The current song and those after it. */
        const val MAX_QUEUE = MAX_COMING + 1
        /** Songs already played that the room gets, for a listener to go back to. */
        const val MAX_PLAYED = 10
        /** The server closes the socket on a message over 16 KiB; a listener's edit of this list must still fit one. */
        const val HOST_QUEUE_BYTES = 13_500
        /** "Previous" goes to the song before only this early in the current one, as Media3 does. */
        const val PREVIOUS_WITHIN_MS = 3_000L

        /** Whether another device can play this item: a catalogue track, not a file or an add-on row. */
        fun shareable(item: MediaItem): Boolean = shareableId(item.mediaId)

        fun shareableId(id: String): Boolean = id.startsWith("spotify:track:") || id.startsWith(YTM_TRACK_PREFIX)

        /** A song of this player for the room; one nobody queued (the album running on, autoplay) is filler. */
        fun roomTrack(item: MediaItem): RoomTrack = roomTrack(musicOf(item)).copy(fromAutoplay = !item.isQueued())

        fun roomTrack(music: Music): RoomTrack = RoomTrack(
            videoId = music.id, title = music.title, artist = music.subtitle, album = music.album,
            thumbnailUrl = music.imageUrl?.takeIf { it.startsWith("https://") },
            durationMs = music.durationMs.toLong().takeIf { it > 0 },
        )

        fun music(track: RoomTrack): Music = Music(
            id = track.videoId, title = track.title, subtitle = track.artist, kind = MusicKind.Track,
            imageUrl = track.artwork, durationMs = (track.durationMs ?: 0).toInt(), album = track.album,
        )
    }
}

/** One change of the room, with what was there before it. Both sides pair a playback with the queue of its own version. */
internal class RoomChange(
    val playbackBefore: RoomPlayback,
    val queueBefore: RoomQueue,
    val playback: RoomPlayback,
    val queue: RoomQueue,
    /** The member who changed the queue, when it changed and that is known. */
    val queueBy: String?,
)

/** The songs after the current one. */
internal fun upcomingOf(queue: RoomQueue, playback: RoomPlayback): List<RoomTrack> =
    queue.items.drop(roomQueueIndexOf(queue, playback, playback.track?.videoId) + 1)

/**
 * [items] cut to what one message carries, and where the current song ([at]) is then: the oldest
 * songs played go first, the furthest to come only after them.
 */
internal fun fitRoomQueue(items: List<RoomTrack>, at: Int, maxBytes: Int, bytesOf: (RoomTrack) -> Int): Pair<List<RoomTrack>, Int> {
    val sizes = items.map(bytesOf)
    var total = sizes.sum()
    var from = 0
    while (total > maxBytes && from < at) total -= sizes[from++]
    var to = items.size
    while (total > maxBytes && to > at.coerceAtLeast(0) + 1) total -= sizes[--to]
    return items.subList(from, to).toList() to at - from
}

/**
 * The row of the room's queue behind a row of a listener's own, [offset] rows from the song [playingId]
 * playing there and holding [id]. When the two differ just now, the nearest copy on that side; -1 for none.
 */
internal fun roomRowOf(queue: RoomQueue, playback: RoomPlayback, playingId: String?, offset: Int, id: String): Int {
    val at = roomQueueIndexOf(queue, playback, playingId)
    val row = at + offset
    if (at >= 0 && queue.items.getOrNull(row)?.videoId == id) return row
    return queue.items.indices.filter { queue.items[it].videoId == id && (it > at) == (offset > 0) }.minByOrNull { abs(it - row) } ?: -1
}

/**
 * The row of the host's queue a listener moved the room to. [steps] rows of the room's queue away when
 * known, which tells two copies of a song apart; the rows only this phone can play do not count.
 */
internal fun hostRowOf(ids: List<String>, current: Int, id: String, steps: Int?): Int? {
    if (steps != null && steps != 0) {
        val way = if (steps > 0) 1 else -1
        var left = abs(steps)
        var row = current
        while (left > 0 && row + way in ids.indices) {
            row += way
            if (TogetherSync.shareableId(ids[row])) left--
        }
        if (left == 0 && ids[row] == id) return row
    }
    val next = (current + 1 until ids.size).firstOrNull { ids[it] == id }
    val previous = (current - 1 downTo 0).firstOrNull { ids[it] == id }
    return if (steps != null && steps < 0) previous ?: next else next ?: previous
}

/** One step in the host's queue; rows are counted from the one after the current song, each step after the last. */
internal sealed interface QueueEdit {
    data class Remove(val at: Int) : QueueEdit
    /** [to] is the row's place once it has moved. */
    data class Move(val from: Int, val to: Int) : QueueEdit
    /** [item] is the song's place in the room's new list. */
    data class Insert(val at: Int, val item: Int) : QueueEdit
}

/** What the host's queue has to go through; [clear] empties it whole, songs the room never saw included. */
internal data class QueuePlan(val edits: List<QueueEdit> = emptyList(), val clear: Boolean = false)

/**
 * How to make in the host's queue the change a listener made in the room's. All three lists hold what
 * follows the current song: the room's [before] and [after] the change, and the host's own [rows].
 *
 * The room only shows a window of the host's queue, and the host may have changed its own meanwhile.
 * So only the difference between [before] and [after] is applied: rows the room does not know (files
 * of this phone, songs past the window, what the host just added) keep their place, and a song the
 * host just removed does not come back. A full room pushes songs off its end to take new ones in,
 * [cap] being its size; those were not removed by anyone and stay too.
 */
internal fun planQueueEdits(before: List<String>, rows: List<String>, after: List<String>, cap: Int = TogetherSync.MAX_COMING): QueuePlan {
    if (before == after) return QueuePlan()
    // One song gone may be a plain removal; more at once is the queue being emptied.
    if (after.isEmpty() && before.size > 1) return QueuePlan(clear = true)

    val rowOf = inOrder(before, rows)
    // Where each song of the new list was in the old one: in order first, then those that moved; -1 is a new one.
    val origin = inOrder(after, before)
    val stays = BooleanArray(before.size)
    origin.forEach { if (it >= 0) stays[it] = true }
    for (i in after.indices) if (origin[i] < 0) {
        val from = before.indices.firstOrNull { !stays[it] && before[it] == after[i] } ?: continue
        origin[i] = from
        stays[from] = true
    }

    var end = before.size
    if (after.size >= cap) {
        var added = origin.count { it < 0 }
        while (added > 0 && end > 0 && !stays[end - 1]) { end--; added-- }
    }
    val known = rowOf.filterTo(HashSet<Int>()) { it >= 0 }
    val goes = HashSet<Int>()
    for (i in 0 until end) if (!stays[i]) {
        // A row the host moved meanwhile is out of order, but still near the front.
        val row = rowOf[i].takeIf { it >= 0 }
            ?: rows.indices.take(before.size).firstOrNull { it !in known && it !in goes && rows[it] == before[i] } ?: continue
        goes += row
    }

    // The queue to end with: old rows by their number, new songs as -1 - (place in the new list).
    val target = rows.indices.filterTo(ArrayList<Int>()) { it !in goes }
    val kept = origin.filter { it >= 0 }.map { rowOf[it] }.filter { it >= 0 }
    val places = kept.toHashSet().let { shown -> target.indices.filter { target[it] in shown } }
    places.forEachIndexed { i, place -> target[place] = kept[i] }
    var previous: Int? = null
    for (i in after.indices) {
        if (origin[i] < 0) {
            target.add(previous?.let { target.indexOf(it) + 1 } ?: 0, -1 - i)
            previous = -1 - i
        } else rowOf[origin[i]].let { if (it >= 0) previous = it }
    }

    val edits = ArrayList<QueueEdit>()
    val now = rows.indices.toMutableList()
    for (row in goes.sortedDescending()) { edits += QueueEdit.Remove(row); now.removeAt(row) }
    for (i in target.indices) {
        val want = target[i]
        when {
            want < 0 -> { edits += QueueEdit.Insert(i, -1 - want); now.add(i, want) }
            now[i] == want -> Unit
            // The row here goes further down: one move, instead of one for every row it passes.
            now[i + 1] == want -> {
                val row = now.removeAt(i)
                val place = target.indexOf(row)
                // The new songs in between are not there yet.
                val to = (0 until place).count { it < i || target[it] >= 0 }
                edits += QueueEdit.Move(i, to)
                now.add(to, row)
            }
            else -> {
                val from = now.indexOf(want)
                edits += QueueEdit.Move(from, i)
                now.add(i, now.removeAt(from))
            }
        }
    }
    return QueuePlan(edits)
}

/** For each of [ids] its place in [within], over the longest run of them found there in the same order; -1 for the others. */
private fun inOrder(ids: List<String>, within: List<String>): IntArray {
    val best = Array(ids.size + 1) { IntArray(within.size + 1) }
    for (i in ids.indices.reversed()) for (j in within.indices.reversed()) {
        best[i][j] = if (ids[i] == within[j]) best[i + 1][j + 1] + 1 else maxOf(best[i + 1][j], best[i][j + 1])
    }
    val found = IntArray(ids.size) { -1 }
    var i = 0
    var j = 0
    while (i < ids.size && j < within.size) when {
        ids[i] == within[j] -> found[i++] = j++
        best[i + 1][j] >= best[i][j + 1] -> i++
        else -> j++
    }
    return found
}
