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
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import `in`.melo.BuildConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.math.abs
import kotlin.random.Random

/**
 * The client half of Melo Together: membership, the socket, the clock, and the room's state.
 *
 * Rooms are the host's. The host's player is the truth and [TogetherSync] publishes it; every other
 * device follows the state that comes back. The server enforces the same rule, so a listener's
 * device that sends a control anyway is refused rather than obeyed.
 *
 * The socket is a loop, not a connection with error handling: a backgrounded music app loses its
 * socket over and over (a sleeping radio, a Wi-Fi handover, the server restarting) and has to heal
 * every time without anyone opening the app. The membership itself is kept on disk, so a device
 * whose process died comes back into the same room on its next start.
 */
object Together {

    enum class Connection { OFFLINE, CONNECTING, LIVE }

    /** Why this device is no longer in a room, for the screen to say once. */
    enum class EndReason { ENDED, REMOVED, GONE }

    data class State(
        val code: String? = null,
        val server: String? = null,
        val name: String = "",
        val discoverable: Boolean = false,
        val you: RoomMember? = null,
        val members: List<RoomMember> = emptyList(),
        val maxMembers: Int = 5,
        val hostOnlyControl: Boolean = true,
        val guestsCanQueue: Boolean = true,
        val playback: RoomPlayback = RoomPlayback(),
        /** Held apart from [playback] because it arrives apart. */
        val queue: RoomQueue = RoomQueue(),
        val connection: Connection = Connection.OFFLINE,
        /** False until the first round trip; the playhead is a guess until then. */
        val clockSynced: Boolean = false,
        val roundTripMs: Long = 0,
        val error: String? = null,
        /** False on a phone that only controls the room: the music plays on the others. */
        val listenHere: Boolean = true,
    ) {
        val inRoom: Boolean get() = code != null
        val isHost: Boolean get() = you?.isHost == true
        /** A listener in a room: the host drives this device's player. */
        val following: Boolean get() = inRoom && !isHost
        val host: RoomMember? get() = members.firstOrNull(RoomMember::isHost)
        val canQueue: Boolean get() = isHost || guestsCanQueue || canControl
        /** A listener the host lets manage the music and the queue. */
        val canControl: Boolean get() = following && !hostOnlyControl
        /** Whether a few milliseconds off the room can be heard: not with one phone playing. */
        val syncMatters: Boolean get() =
            if (isHost) members.any { it.memberId != you?.memberId && it.connected && it.listening } else listenHere
    }

    /** A line for the person using this phone: a string resource and what fills it in. */
    data class Notice(val message: Int, val args: List<Any> = emptyList())

    /** A refusal from the server, with its machine-readable code. */
    class TogetherException(val code: String, message: String, val status: Int? = null) : Exception(message)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val membershipMutex = Mutex()
    private val http by lazy {
        HttpClient(OkHttp) {
            expectSuccess = false
            install(WebSockets)
            install(HttpTimeout) { connectTimeoutMillis = 15_000; requestTimeoutMillis = 30_000 }
        }
    }
    private val clock = ServerClock { SystemClock.elapsedRealtime() }

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    private val mutableEnded = MutableSharedFlow<EndReason>(extraBufferCapacity = 1)
    /** Fires once each time this device is put out of a room it did not leave itself. */
    val ended: SharedFlow<EndReason> = mutableEnded.asSharedFlow()

    @Volatile private var session: DefaultClientWebSocketSession? = null
    private var socketJob: Job? = null
    @Volatile private var token: String? = null
    private lateinit var prefs: SharedPreferences
    private lateinit var resolver: android.content.ContentResolver
    @Volatile private var profile: Pair<String?, String?> = null to null

    /** The server a new room is made on: the one set in the Together screen, else the build's. */
    val defaultServer: String get() = TogetherInvite.sanitizeServer(BuildConfig.TOGETHER_SERVER).orEmpty()

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        resolver = context.applicationContext.contentResolver
        mutableTightSync.value = prefs.getBoolean(KEY_TIGHT, true)
        restoreMembership()
        NearbyRooms.init(context)
    }

    fun server(): String = prefs.getString(KEY_SERVER, null)?.takeIf(String::isNotBlank) ?: defaultServer

    /** Sets the server rooms are made on; blank goes back to the build's. False when it is not an address. */
    fun setServer(value: String): Boolean {
        if (value.isBlank()) { prefs.edit { remove(KEY_SERVER) }; return true }
        val clean = TogetherInvite.sanitizeServer(value) ?: return false
        prefs.edit { putString(KEY_SERVER, clean) }
        return true
    }

    /** The name the others see; blank falls back to the account's name, then the device's. */
    fun nickname(): String = prefs.getString(KEY_NICKNAME, null).orEmpty()

    fun setNickname(value: String) = prefs.edit { putString(KEY_NICKNAME, value.trim().take(MAX_NAME)) }

    /** The account's own name and picture, offered to the room when no nickname is set. */
    fun setProfile(displayName: String?, avatarUrl: String?) {
        profile = displayName?.trim()?.takeIf(String::isNotEmpty) to avatarUrl?.takeIf { it.startsWith("https://") }
    }

    /** No name of their own yet: the others would see the phone's. */
    fun needsName(): Boolean = nickname().isBlank() && profile.first == null

    fun displayName(): String = nickname().ifBlank { profile.first ?: deviceName() }.take(MAX_NAME)

    /** The name its owner gave the phone in Android's settings, or else its model. */
    private fun deviceName(): String = android.provider.Settings.Global.getString(resolver, android.provider.Settings.Global.DEVICE_NAME)?.trim().orEmpty()
        .ifBlank { Build.MODEL.orEmpty().ifBlank { "Melo" } }

    // ----------------------------------------------------------------------------- membership --

    /** With [guestsControl] the others manage the music and the queue too; by default not where anyone can walk in. */
    suspend fun create(
        name: String, discoverable: Boolean, guestsCanQueue: Boolean, maxMembers: Int = DEFAULT_SIZE, guestsControl: Boolean = !discoverable,
    ): Result<String> = membershipMutex.withLock {
        runCatching {
            val server = server().ifBlank { throw TogetherException("no_server", "Set a Together server first.") }
            val request = request().copy(
                name = name.trim().take(MAX_ROOM_NAME), discoverable = discoverable, guestsCanQueue = guestsCanQueue,
                maxMembers = maxMembers.coerceIn(MIN_SIZE, MAX_SIZE),
            )
            openControls = guestsControl
            keepListening(true)
            enter(server, post("$server/api/parties", json.encodeToString(JoinRequest.serializer(), request), null))
        }.onFailure(::remember)
    }

    /** With [listenHere] off this phone stays silent and only controls the room. */
    suspend fun join(invite: RoomInvite, listenHere: Boolean = true): Result<String> = membershipMutex.withLock {
        runCatching {
            val server = invite.server ?: server().ifBlank { throw TogetherException("no_server", "Set a Together server first.") }
            val code = invite.code.uppercase()
            val current = mutableState.value
            if (current.code == code && current.server == server) return@runCatching code
            if (current.inRoom) leaveQuietly()
            val held = storedToken(code, server)
            keepListening(listenHere)
            enter(server, post("$server/api/parties/$code/join", json.encodeToString(JoinRequest.serializer(), request()), held))
        }.onFailure(::remember)
    }

    /** Who is in a room, without taking a place in it. */
    suspend fun preview(invite: RoomInvite): Result<RoomPreview> = runCatching {
        val server = invite.server ?: server()
        val response = http.get("$server/api/parties/${invite.code.uppercase()}/preview")
        if (!response.status.isSuccess()) throw response.failure()
        json.decodeFromString(RoomPreview.serializer(), response.bodyAsText())
    }

    /** The rooms their hosts made discoverable on this device's server. */
    suspend fun discoverable(): Result<List<RoomListing>> = runCatching {
        val server = server().ifBlank { return@runCatching emptyList() }
        val response = http.get("$server/api/parties")
        if (!response.status.isSuccess()) throw response.failure()
        json.decodeFromString(RoomListingPage.serializer(), response.bodyAsText()).rooms
    }

    /**
     * Gives up this device's place. A host leaving ends the room for everyone, unless [handTo] names
     * the member who takes the room on.
     */
    suspend fun leave(handTo: String? = null) = membershipMutex.withLock { leaveQuietly(handTo) }

    private suspend fun leaveQuietly(handTo: String? = null) {
        val current = mutableState.value
        val code = current.code ?: return
        val server = current.server
        val held = token
        dropMembership()
        if (server != null && held != null) {
            val query = handTo?.takeIf { current.isHost }?.let { "?handTo=${java.net.URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
            withContext(NonCancellable) {
                runCatching { http.post("$server/api/parties/$code/leave$query") { header("Authorization", "Bearer $held") } }
                    .onFailure { Log.i(TAG, "leave left to the server's grace period") }
            }
        }
    }

    private suspend fun enter(server: String, membership: RoomMembership): String {
        withContext(NonCancellable) {
            token = membership.token
            prefs.edit {
                putString(KEY_CODE, membership.code); putString(KEY_ROOM_SERVER, server)
                putString(KEY_TOKEN, membership.token); putLong(KEY_JOINED_AT, System.currentTimeMillis())
            }
            clock.reset()
            mutableState.value = State(
                code = membership.code, server = server, name = membership.party.name,
                discoverable = membership.party.discoverable, you = membership.you, members = membership.party.members,
                maxMembers = membership.party.maxMembers, hostOnlyControl = membership.party.hostOnlyControl,
                guestsCanQueue = membership.party.guestsCanQueue, playback = membership.party.playback,
                queue = membership.party.queue, connection = Connection.CONNECTING,
                listenHere = prefs.getBoolean(KEY_LISTEN, true),
            )
        }
        connect()
        return membership.code
    }

    private fun restoreMembership() {
        val code = prefs.getString(KEY_CODE, null) ?: return
        val server = prefs.getString(KEY_ROOM_SERVER, null)
        val held = prefs.getString(KEY_TOKEN, null)
        val age = System.currentTimeMillis() - prefs.getLong(KEY_JOINED_AT, 0)
        if (server == null || held == null || age > RESTORE_WINDOW_MS) { forget(); return }
        token = held
        mutableState.value = State(code = code, server = server, connection = Connection.CONNECTING, listenHere = prefs.getBoolean(KEY_LISTEN, true))
        connect()
    }

    private fun dropMembership() {
        socketJob?.cancel(); socketJob = null
        session = null
        token = null
        forget()
        clock.reset()
        mutableState.value = State()
    }

    private fun forget() = prefs.edit { remove(KEY_CODE); remove(KEY_ROOM_SERVER); remove(KEY_TOKEN); remove(KEY_JOINED_AT) }

    private fun storedToken(code: String, server: String): String? =
        prefs.getString(KEY_TOKEN, null)?.takeIf { prefs.getString(KEY_CODE, null) == code && prefs.getString(KEY_ROOM_SERVER, null) == server }

    private fun endedBy(reason: EndReason) {
        val current = mutableState.value
        if (!current.inRoom) return
        dropMembership()
        // The host who ended the room needs no telling.
        if (!(current.isHost && reason == EndReason.ENDED)) mutableEnded.tryEmit(reason)
    }

    private fun request() = JoinRequest(userId = deviceId(), deviceId = deviceId(), displayName = displayName(), avatarUrl = profile.second)

    private fun deviceId(): String = prefs.getString(KEY_DEVICE, null) ?: UUID.randomUUID().toString().also { id ->
        prefs.edit { putString(KEY_DEVICE, id) }
    }

    private val mutableNotices = MutableSharedFlow<Notice>(extraBufferCapacity = 8)
    /** One-line notices for the app to show. */
    val notices: SharedFlow<Notice> = mutableNotices.asSharedFlow()

    /** Songs this listener sent to the room's queue that the room has not shown yet. */
    @Volatile private var awaitingAdd: Set<String> = emptySet()

    /** Tells the person using this phone something about the room, through the app's message line. */
    fun notice(message: Int, vararg args: Any) { mutableNotices.tryEmit(Notice(message, args.toList())) }

    /**
     * Sends a listener's "add to queue" (or pick) to the room. True when this device follows a
     * room, so the caller leaves its own queue alone; the host's player takes the songs from there.
     */
    fun queueFromListener(tracks: List<`in`.melo.data.Music>, playNext: Boolean): Boolean {
        val room = mutableState.value
        if (!room.following) return false
        val shared = tracks.filter { TogetherSync.shareableId(it.id) }.map { TogetherSync.roomTrack(it) }
        when {
            !room.canQueue -> notice(`in`.melo.R.string.together_host_controls)
            shared.isEmpty() -> notice(`in`.melo.R.string.together_not_shareable)
            else -> {
                val picks = fitRoomQueue(shared.take(TogetherSync.MAX_QUEUE - 1), 0, GUEST_QUEUE_BYTES, ::bytesOf).first
                // Said once the room's queue shows them, so a refusal is never preceded by "added".
                awaitingAdd = picks.mapTo(HashSet(), RoomTrack::videoId)
                queueAdd(picks, playNext)
            }
        }
        return true
    }

    /**
     * A song a listener picked anywhere in the app: with the host's leave it plays now for the room,
     * and what was waiting still follows; without it, it joins the queue. True when a room is followed.
     */
    fun pickFromListener(track: `in`.melo.data.Music): Boolean {
        val room = mutableState.value
        if (!room.following) return false
        if (!room.canControl) return queueFromListener(listOf(track), playNext = false)
        if (TogetherSync.shareableId(track.id)) playPicked(room, TogetherSync.roomTrack(track))
        else notice(`in`.melo.R.string.together_not_shareable)
        return true
    }

    // ----------------------------------------------------------------------- a listener's edits --

    /*
     * A listener with full control edits the room's queue; the host's player takes the edit from there
     * (the host edits its own player instead). The server finds a song to remove or move by its id
     * alone, from the top, played songs included, so an id the queue holds twice is edited by sending
     * the new list. The edit also shows here at once: a second one made before the room answers must
     * build on it.
     */

    /** The room, when this device may edit its queue now; says why when it may not. */
    private fun editable(): State? {
        val room = mutableState.value
        if (!room.canControl) { notice(`in`.melo.R.string.together_host_controls); return null }
        return room.takeIf { session != null }
    }

    private fun rowPlaying(room: State): Int = roomQueueIndexOf(room.queue, room.playback, room.playback.track?.videoId)

    /** The row a listener means by [id]: the one at [index] while it still holds it, else the nearest one to come. */
    private fun rowOf(room: State, id: String, index: Int?): Int {
        val items = room.queue.items
        if (index != null && items.getOrNull(index)?.videoId == id) return index
        val next = rowPlaying(room) + 1
        return (next until items.size).filter { items[it].videoId == id }.minByOrNull { abs(it - (index ?: next)) } ?: -1
    }

    /** Removes a song to come. [index] is its place in the room's queue, for a song that waits twice. */
    fun queueRemove(id: String, index: Int? = null) {
        val room = editable() ?: return
        removeRow(room, rowOf(room, id, index))
    }

    /** Moves a song to come; both places are in the room's queue. */
    fun queueMove(fromIndex: Int, toIndex: Int, id: String) {
        val room = editable() ?: return
        moveRow(room, rowOf(room, id, fromIndex), toIndex)
    }

    /** Empties what is still to come. */
    fun queueClear() {
        val room = editable() ?: return
        val at = rowPlaying(room)
        val track = room.playback.track
        val left = if (at >= 0) room.queue.items.take(at + 1) else listOfNotNull(track)
        if (at >= 0 && room.queue.items.size <= at + 1) return
        // Without a place in the queue the server would drop every row, the played ones too.
        if (at >= 0 && room.playback.queueIndex >= 0) control("queueClear") {} else setQueue(left, left.lastIndex)
        showQueue(room, left)
    }

    /**
     * Plays [track] for the whole room now: a song in the queue is jumped to (the one at [index] when
     * it is there more than once), any other goes in after the current one first.
     */
    fun playNow(track: RoomTrack, index: Int? = null) {
        val room = editable() ?: return
        val row = rowOf(room, track.videoId, index)
        if (row >= 0) jumpTo(room, row) else playPicked(room, track)
    }

    /*
     * The same edits from this phone's own queue. Its rows are counted from the song playing here
     * ([playingId]); the room's queue begins elsewhere. False when nothing was changed.
     */

    fun listenerRemoves(playingId: String?, offset: Int, id: String): Boolean {
        val room = editable() ?: return false
        return removeRow(room, roomRowOf(room.queue, room.playback, playingId, offset, id))
    }

    fun listenerMoves(playingId: String?, offset: Int, toOffset: Int, id: String): Boolean {
        val room = editable() ?: return false
        val row = roomRowOf(room.queue, room.playback, playingId, offset, id)
        return moveRow(room, row, row + toOffset - offset)
    }

    fun listenerJumps(playingId: String?, offset: Int, id: String) {
        val room = editable() ?: return
        val row = roomRowOf(room.queue, room.playback, playingId, offset, id)
        if (row >= 0) jumpTo(room, row)
    }

    fun listenerInserts(playingId: String?, offset: Int, tracks: List<`in`.melo.data.Music>, queued: Boolean) {
        val room = editable() ?: return
        val shared = tracks.filter { TogetherSync.shareableId(it.id) }.map { TogetherSync.roomTrack(it).copy(fromAutoplay = !queued) }
        if (shared.isEmpty()) { notice(`in`.melo.R.string.together_not_shareable); return }
        val at = rowPlaying(room)
        if (at < 0) { queueAdd(shared, playNext = true); return }
        val here = roomQueueIndexOf(room.queue, room.playback, playingId).takeIf { it >= 0 } ?: at
        val items = room.queue.items.toMutableList()
        items.addAll((here + offset).coerceIn(at + 1, items.size), shared)
        if (replaceQueue(items, at) != null) showQueue(room, items)
    }

    /** Songs already played stay: only what is to come can go. */
    private fun removeRow(room: State, row: Int): Boolean {
        val at = rowPlaying(room)
        val items = room.queue.items
        if (row <= at || row !in items.indices) return false
        val id = items[row].videoId
        val left = items.filterIndexed { i, _ -> i != row }
        if (items.count { it.videoId == id } == 1) control("queueRemove") { put("videoId", id) }
        else if (replaceQueue(left, at) == null) return false
        showQueue(room, left)
        return true
    }

    private fun moveRow(room: State, from: Int, toIndex: Int): Boolean {
        val at = rowPlaying(room)
        val items = room.queue.items
        if (from <= at || from !in items.indices) return false
        val to = toIndex.coerceIn(at + 1, items.lastIndex)
        if (to == from) return false
        val id = items[from].videoId
        val moved = items.toMutableList().apply { add(to, removeAt(from)) }
        if (items.count { it.videoId == id } == 1) control("queueMove") {
            put("fromIndex", from); put("toIndex", to); put("videoId", id)
        } else if (replaceQueue(moved, at) == null) return false
        showQueue(room, moved)
        return true
    }

    private fun jumpTo(room: State, row: Int) = setTrack(room.queue.items[row], 0, true, row, null)

    /**
     * Puts [track] right after the current song and moves the room on to it. The queue goes first: a
     * song the server does not find in its queue leaves the room without a place in it.
     */
    private fun playPicked(room: State, track: RoomTrack) {
        if (session == null) return
        val at = rowPlaying(room)
        val items = room.queue.items
        when {
            track.videoId == room.playback.track?.videoId -> setTrack(track, 0, true, at.takeIf { it >= 0 }, null)
            items.isEmpty() -> { setQueue(listOf(track), 0); setTrack(track, 0, true, 0, null) }
            // No telling which rows are still to come: the host's player finds the song its place.
            at < 0 -> setTrack(track, 0, true, null, null)
            else -> {
                val waiting = (at + 1 until items.size).firstOrNull { items[it].videoId == track.videoId }
                val list = items.filterIndexed { i, _ -> i != waiting }.toMutableList().apply { add(at + 1, track) }
                val sentAt = replaceQueue(list, at)
                if (sentAt != null) showQueue(room, list)
                setTrack(track, 0, true, sentAt?.plus(1), null)
            }
        }
    }

    /** Sends a whole new list, and answers where its current song went; null when it does not fit one message. */
    private fun replaceQueue(items: List<RoomTrack>, at: Int): Int? {
        val (fitted, place) = fitRoomQueue(items, at, GUEST_QUEUE_BYTES, ::bytesOf)
        // Only played songs may be left out: the host would take a missing one to come for a removal.
        if (at < 0 || fitted.size - place != items.size - at) { Log.w(TAG, "queue too long to send"); return null }
        setQueue(fitted, place)
        return place
    }

    /** Shows this device's edit of [room]'s queue before the room answers, unless the room changed it meanwhile. */
    private fun showQueue(room: State, items: List<RoomTrack>) = mutableState.update {
        if (it.queue === room.queue) it.copy(queue = it.queue.copy(items = items)) else it
    }

    /** What a song takes in a message, with the comma after it. */
    internal fun bytesOf(track: RoomTrack): Int = json.encodeToString(RoomTrack.serializer(), track).toByteArray().size + 1

    // -------------------------------------------------------------------------------- controls --

    /*
     * The host's controls carry the server instant their position was true at ([anchorMs]), read
     * off the measured clock. The host's speakers are already there, so the room is pinned to them
     * rather than to a start scheduled ahead.
     */
    fun play(positionMs: Long, anchorMs: Long?) = control("play") { put("positionMs", positionMs); anchorMs?.let { put("anchorMs", it) } }
    fun pause(positionMs: Long) = control("pause") { put("positionMs", positionMs) }
    fun seek(positionMs: Long, anchorMs: Long?) = control("seek") { put("positionMs", positionMs); anchorMs?.let { put("anchorMs", it) } }

    fun setTrack(track: RoomTrack, positionMs: Long, isPlaying: Boolean, queueIndex: Int?, anchorMs: Long?) = control("setTrack") {
        put("track", json.encodeToJsonElement(RoomTrack.serializer(), track))
        put("positionMs", positionMs); put("isPlaying", isPlaying)
        queueIndex?.let { put("queueIndex", it) }
        anchorMs?.let { put("anchorMs", it) }
    }

    fun setQueue(queue: List<RoomTrack>, index: Int) = control("setQueue") {
        put("queue", buildJsonArray { queue.forEach { add(json.encodeToJsonElement(RoomTrack.serializer(), it)) } })
        put("queueIndex", index)
    }

    fun queueAdd(tracks: List<RoomTrack>, playNext: Boolean) = control("queueAdd") {
        put("tracks", buildJsonArray { tracks.forEach { add(json.encodeToJsonElement(RoomTrack.serializer(), it)) } })
        put("playNext", playNext)
    }

    fun kick(memberId: String) = control("kick") { put("memberId", memberId) }
    fun setGuestsCanQueue(enabled: Boolean) = control("setGuestsCanQueue") { put("enabled", enabled) }
    fun setMaxMembers(size: Int) = control("setMaxMembers") { put("maxMembers", size.coerceIn(MIN_SIZE, MAX_SIZE)) }
    /** Skips to the room's next song; a listener needs the host's leave, see [setGuestsControl]. */
    fun next() = control("next") {}
    /** Goes back to the song before the current one in the room's queue, as [next] goes on. */
    fun previous() = control("previous") {}
    fun setGuestsControl(enabled: Boolean) = control("setHostOnlyControl") { put("enabled", !enabled) }
    /** Makes another member the host; this device follows from then on. */
    fun setHost(memberId: String) = control("setHost") { put("memberId", memberId) }

    /** Ends the room for everyone. The host only; the server says so to anyone else. */
    fun end() {
        control("end") {}
        scope.launch { delay(END_GRACE_MS); membershipMutex.withLock { if (mutableState.value.inRoom) leaveQuietly() } }
    }

    /** Whether the music also plays on this phone, or it only controls the room. */
    fun setListenHere(enabled: Boolean) {
        keepListening(enabled)
        mutableState.update { it.copy(listenHere = enabled) }
        sendListening()
    }

    /** Tells the room whether music comes out of this phone, for the host to know how close it must keep. A host's always does. */
    private fun sendListening() {
        val room = mutableState.value
        send(buildJsonObject { put("type", "listening"); put("enabled", room.isHost || room.listenHere) })
    }

    private val mutableTightSync = MutableStateFlow(true)
    /** Whether this phone also closes the small gaps to the room; off, only those heard as an echo. */
    val tightSync: StateFlow<Boolean> = mutableTightSync.asStateFlow()

    fun setTightSync(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_TIGHT, enabled) }
        mutableTightSync.value = enabled
    }

    private fun keepListening(enabled: Boolean) = prefs.edit { putBoolean(KEY_LISTEN, enabled) }

    /** A room starts with the host alone in control; this opens it once the room is live. */
    @Volatile private var openControls = false

    private fun control(action: String, body: JsonObjectBuilder.() -> Unit) = send(buildJsonObject {
        put("type", "control"); put("action", action); body()
    })

    /** Started undispatched, so frames leave in the order they were made: a new queue before the track that plays in it. */
    private fun send(frame: JsonObject) {
        val live = session ?: return
        scope.launch(start = CoroutineStart.UNDISPATCHED) { runCatching { live.send(Frame.Text(frame.toString())) }.onFailure { Log.w(TAG, "frame not sent") } }
    }

    // ------------------------------------------------------------------------------ the changes --

    private val mutableChanges = MutableSharedFlow<RoomChange>(extraBufferCapacity = 64)
    /** Every change of the room in order, none skipped as [state] may, with who made it: what a host's player answers to. */
    internal val changes: SharedFlow<RoomChange> = mutableChanges.asSharedFlow()
    /** The last playback and queue told, always of one version. */
    private var told: Pair<RoomPlayback, RoomQueue>? = null
    /** Who made a version of the queue. The queue frame does not say; the first state after it does. */
    private var queueAuthor: Pair<Long, String?>? = null

    /** The queue arrives before the state that goes with it, so a change is told once both are here. */
    private fun tellChange() {
        val playback = mutableState.value.playback
        val queue = mutableState.value.queue
        val before = told
        if (before == null || playback.queueSeq != queue.seq) return
        if (before.first.seq == playback.seq && before.second.seq == queue.seq) return
        told = playback to queue
        mutableChanges.tryEmit(RoomChange(before.first, before.second, playback, queue, queueAuthor?.takeIf { it.first == queue.seq }?.second))
    }

    // ---------------------------------------------------------------------------- the playhead --

    /** Where this device should be in the room's track right now; null with nothing playing. */
    fun roomPositionMs(): Long? = roomPositionAt(mutableState.value.playback, clock.serverNowMs())

    /** The server's clock read from here, or null before the first round trip. */
    fun serverNowMs(): Long? = clock.serverNowMs()

    /** How long until a scheduled resume, so a follower starts on the same instant as the others. */
    fun msUntilStart(): Long {
        val playback = mutableState.value.playback
        if (!playback.isPlaying) return 0
        val serverNow = clock.serverNowMs() ?: return 0
        return (playback.anchorMs - serverNow).coerceAtLeast(0)
    }

    // ---------------------------------------------------------------------------------- socket --

    private fun connect() {
        socketJob?.cancel()
        socketJob = scope.launch { runSocketLoop() }
    }

    private suspend fun runSocketLoop() {
        var backoffMs = 1_000L
        var refusals = 0
        while (currentCoroutineContext().isActive) {
            val current = mutableState.value
            val code = current.code ?: return
            val server = current.server ?: return
            val held = token ?: return
            try {
                mutableState.update { it.copy(connection = Connection.CONNECTING) }
                http.webSocket(urlString = "${wsBase(server)}/ws/parties/$code", request = { header("Authorization", "Bearer $held") }) {
                    session = this
                    backoffMs = 1_000L
                    refusals = 0
                    mutableState.update { it.copy(connection = Connection.LIVE, error = null) }
                    launch { pingLoop() }
                    launch { reportLoop() }
                    for (frame in incoming) if (frame is Frame.Text) onFrame(frame.readText())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "room socket dropped: ${failure.javaClass.simpleName}")
                // A refused handshake may be a room that no longer exists (the server restarted, or
                // the room ended while this device was away). Asked directly, the server says which.
                if (failure.message.orEmpty().let { "401" in it || "404" in it } && ++refusals >= 2 && roomIsGone(server, code, held)) {
                    // A server that restarted forgot every room. The host brings its room back
                    // under the same code and the listeners find it there.
                    val before = mutableState.value
                    scope.launch { revive(server, code, before) }
                    return
                }
            } finally {
                session = null
            }
            if (!currentCoroutineContext().isActive || !mutableState.value.inRoom) return
            // The offset is not carried across a gap: it has not been measured since.
            clock.reset()
            mutableState.update { it.copy(connection = Connection.CONNECTING, clockSynced = false) }
            // Jittered, so every device that lost the same server does not retry on the same instant.
            delay(backoffMs / 2 + Random.nextLong(backoffMs + 1))
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        }
    }

    /**
     * Brings a room the server forgot back: the host makes it again under its code, with its name
     * and settings, and republishes what it plays; a listener joins it again once it is there.
     * Gives up after [REVIVE_WINDOW_MS], or at once when the server says no for good.
     */
    private suspend fun revive(server: String, code: String, before: State) {
        val deadline = SystemClock.elapsedRealtime() + REVIVE_WINDOW_MS
        while (true) {
            val result = runCatching {
                membershipMutex.withLock {
                    // Left or moved to another room meanwhile: nothing to bring back.
                    if (mutableState.value.code != code) return
                    if (before.isHost) {
                        val request = request().copy(
                            name = before.name, discoverable = before.discoverable,
                            guestsCanQueue = before.guestsCanQueue, maxMembers = before.maxMembers, code = code,
                        )
                        openControls = !before.hostOnlyControl
                        enter(server, post("$server/api/parties", json.encodeToString(JoinRequest.serializer(), request), null))
                    } else {
                        enter(server, post("$server/api/parties/$code/join", json.encodeToString(JoinRequest.serializer(), request()), null))
                    }
                }
            }
            val failure = result.exceptionOrNull() ?: run { notice(`in`.melo.R.string.together_room_back); return }
            if (failure is CancellationException) throw failure
            val reason = (failure as? TogetherException)?.code
            val worthRetrying = failure !is TogetherException || reason in RETRY_REVIVE
            if (!worthRetrying || SystemClock.elapsedRealtime() > deadline) {
                Log.i(TAG, "room not brought back: ${reason ?: failure.javaClass.simpleName}")
                membershipMutex.withLock { if (mutableState.value.code == code) endedBy(EndReason.GONE) }
                return
            }
            delay(REVIVE_RETRY_MS)
        }
    }

    private suspend fun roomIsGone(server: String, code: String, held: String): Boolean = runCatching {
        val status = http.get("$server/api/parties/$code") { header("Authorization", "Bearer $held") }.status.value
        status == 401 || status == 404
    }.getOrDefault(false)

    /** A burst on arrival for an accurate first offset, then a slow trickle to follow drift. */
    private suspend fun DefaultClientWebSocketSession.pingLoop() {
        repeat(8) { ping(); delay(150) }
        while (true) { delay(PING_INTERVAL_MS); ping() }
    }

    private suspend fun DefaultClientWebSocketSession.ping() {
        runCatching { send(Frame.Text(buildJsonObject { put("type", "ping"); put("clientMs", clock.nowMs()) }.toString())) }
    }

    /** Tells the server where this device is. It decides nothing; it keeps the place alive and makes drift visible. */
    private suspend fun DefaultClientWebSocketSession.reportLoop() {
        while (true) {
            delay(REPORT_INTERVAL_MS)
            val position = roomPositionMs() ?: continue
            runCatching {
                send(Frame.Text(buildJsonObject {
                    put("type", "report"); put("positionMs", position); put("isPlaying", mutableState.value.playback.isPlaying)
                }.toString()))
            }
        }
    }

    private fun onFrame(text: String) {
        val received = clock.nowMs()
        val frame = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        when (frame["type"]?.jsonPrimitive?.content) {
            "welcome" -> {
                val party = frame["party"]?.let { runCatching { json.decodeFromJsonElement(RoomSnapshot.serializer(), it) }.getOrNull() } ?: return
                val you = frame["you"]?.let { runCatching { json.decodeFromJsonElement(RoomMember.serializer(), it) }.getOrNull() }
                mutableState.update { it.copy(
                    code = party.code, name = party.name, discoverable = party.discoverable, you = you ?: it.you,
                    members = party.members, maxMembers = party.maxMembers, hostOnlyControl = party.hostOnlyControl,
                    guestsCanQueue = party.guestsCanQueue, playback = party.playback, queue = party.queue,
                    connection = Connection.LIVE, error = null,
                ) }
                // A host whose player holds something else than the room says so again.
                told = party.playback to RoomQueue()
                queueAuthor = party.queue.seq to null
                tellChange()
                told = party.playback to party.queue
                val listens = mutableState.value.let { it.isHost || it.listenHere }
                if (!listens || mutableState.value.you?.listening == false) sendListening()
                if (openControls && mutableState.value.isHost) { openControls = false; setGuestsControl(true) }
            }
            "pong" -> {
                val sentAt = frame["clientMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: return
                val serverMs = frame["serverMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: return
                clock.record(sentAt, serverMs, received)
                mutableState.update { it.copy(clockSynced = clock.synced, roundTripMs = clock.roundTripMs) }
            }
            "state" -> {
                val playback = frame["playback"]?.let { runCatching { json.decodeFromJsonElement(RoomPlayback.serializer(), it) }.getOrNull() } ?: return
                // Older than what is applied: it says nothing.
                if (playback.seq < mutableState.value.playback.seq) return
                mutableState.update { it.copy(playback = playback) }
                if (queueAuthor?.first != playback.queueSeq) queueAuthor = playback.queueSeq to playback.updatedBy
                // Only the queue's version rides on the state; a mismatch means a queue frame was missed.
                if (playback.queueSeq != mutableState.value.queue.seq) askForQueue()
                else tellChange()
            }
            "queue" -> {
                val queue = frame["queue"]?.let { runCatching { json.decodeFromJsonElement(RoomQueue.serializer(), it) }.getOrNull() } ?: return
                if (queue.seq < mutableState.value.queue.seq) return
                mutableState.update { it.copy(queue = queue) }
                tellChange()
                if (awaitingAdd.isNotEmpty() && queue.items.any { it.videoId in awaitingAdd }) {
                    awaitingAdd = emptySet()
                    notice(`in`.melo.R.string.together_added_to_room)
                }
            }
            "activity" -> {
                val byId = frame["byId"]?.jsonPrimitive?.content
                if (byId == null || byId == mutableState.value.you?.memberId) return
                val by = frame["by"]?.jsonPrimitive?.content.orEmpty()
                val title = frame["trackTitle"]?.jsonPrimitive?.content.orEmpty()
                if (frame["action"]?.jsonPrimitive?.content == "queueAdd" && title.isNotBlank()) {
                    val more = (frame["trackCount"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1) - 1
                    if (more > 0) notice(`in`.melo.R.string.together_activity_added_more, by, title, more)
                    else notice(`in`.melo.R.string.together_activity_added, by, title)
                }
            }
            "members" -> {
                val members = frame["members"]?.let {
                    runCatching { json.decodeFromJsonElement(ListSerializer(RoomMember.serializer()), it) }.getOrNull()
                } ?: return
                announceChanges(mutableState.value, members)
                mutableState.update { current -> current.copy(
                    members = members.sortedBy(RoomMember::joinedAtMs),
                    maxMembers = frame["maxMembers"]?.jsonPrimitive?.content?.toIntOrNull() ?: current.maxMembers,
                    hostOnlyControl = frame["hostOnlyControl"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: current.hostOnlyControl,
                    guestsCanQueue = frame["guestsCanQueue"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: current.guestsCanQueue,
                    you = current.you?.let { mine -> members.firstOrNull { it.memberId == mine.memberId } } ?: current.you,
                ) }
            }
            "error" -> {
                val reason = frame["error"]?.jsonPrimitive?.content
                Log.w(TAG, "room refused a frame: $reason")
                mutableState.update { it.copy(error = frame["message"]?.jsonPrimitive?.content) }
                if (reason == "queue_full" || reason == "host_only") awaitingAdd = emptySet()
                // An edit already shown here did not happen.
                if (reason in REFUSED_EDITS) askForQueue()
                when (reason) {
                    "queue_full" -> notice(`in`.melo.R.string.together_queue_full)
                    "host_only" -> notice(`in`.melo.R.string.together_host_controls)
                }
                if (reason == "bad_token" || reason == "no_such_party") scope.launch { endedBy(EndReason.GONE) }
            }
            "bye" -> {
                val reason = when (frame["reason"]?.jsonPrimitive?.content) {
                    "kicked" -> EndReason.REMOVED
                    "left" -> null
                    else -> EndReason.ENDED
                }
                scope.launch { if (reason != null) endedBy(reason) else dropMembership() }
            }
        }
    }

    private fun askForQueue() = send(buildJsonObject { put("type", "syncQueue") })

    /** Says who came, who went and who holds the room now, leaving out what this device did itself. */
    private fun announceChanges(before: State, members: List<RoomMember>) {
        val mine = before.you?.memberId ?: return
        if (before.members.isEmpty()) return
        val had = before.members.associateBy(RoomMember::memberId)
        val now = members.associateBy(RoomMember::memberId)
        members.filter { it.memberId !in had && it.memberId != mine }
            .forEach { notice(`in`.melo.R.string.together_activity_joined, it.displayName) }
        before.members.filter { it.memberId !in now && it.memberId != mine }
            .forEach { notice(`in`.melo.R.string.together_activity_left, it.displayName) }
        val newHost = members.firstOrNull(RoomMember::isHost) ?: return
        if (newHost.memberId == before.host?.memberId) return
        if (newHost.memberId == mine) notice(`in`.melo.R.string.together_you_are_host)
        else notice(`in`.melo.R.string.together_new_host, newHost.displayName)
    }

    // -------------------------------------------------------------------------------- plumbing --

    private suspend fun post(url: String, body: String, bearer: String?): RoomMembership {
        val response = http.post(url) {
            contentType(ContentType.Application.Json)
            bearer?.let { header("Authorization", "Bearer $it") }
            setBody(body)
        }
        if (!response.status.isSuccess()) throw response.failure()
        return json.decodeFromString(RoomMembership.serializer(), response.bodyAsText())
    }

    private suspend fun HttpResponse.failure(): TogetherException {
        val error = runCatching { json.decodeFromString(ApiError.serializer(), bodyAsText()) }.getOrNull()
        return TogetherException(error?.code ?: "http_${status.value}", error?.message?.takeIf(String::isNotBlank) ?: "The Together server said ${status.value}.", status.value)
    }

    private fun remember(failure: Throwable) {
        if (failure is CancellationException) return
        Log.w(TAG, "room request failed: ${failure.javaClass.simpleName}")
        mutableState.update { it.copy(error = failure.message) }
    }

    private fun wsBase(server: String) = server.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")

    private const val TAG = "MeloTogether"
    private const val PREFS = "melo_together"
    private const val KEY_SERVER = "server"
    private const val KEY_NICKNAME = "nickname"
    private const val KEY_DEVICE = "device_id"
    private const val KEY_CODE = "room_code"
    private const val KEY_ROOM_SERVER = "room_server"
    private const val KEY_TOKEN = "room_token"
    private const val KEY_LISTEN = "listen_here"
    private const val KEY_TIGHT = "tight_sync"
    private const val KEY_JOINED_AT = "room_joined_at"
    private const val MAX_NAME = 40
    const val MAX_ROOM_NAME = 48
    /** How many phones a room holds: the server's own bounds, and its default. */
    const val MIN_SIZE = 2
    const val MAX_SIZE = 10
    const val DEFAULT_SIZE = 5
    /** How long a room the server forgot is looked for again before it counts as gone. */
    private const val REVIVE_WINDOW_MS = 3L * 60 * 1000
    private const val REVIVE_RETRY_MS = 4_000L
    /** Refusals that may pass: the room is not back yet, or the server is still starting. */
    private val RETRY_REVIVE = setOf("no_such_party", "create_rate_limited", "server_full", "http_502", "http_503", "http_504")
    /** Answers to a queue edit the server did not make. */
    private val REFUSED_EDITS = setOf("not_found", "invalid_move", "no_upcoming", "host_only", "rate_limited")
    /** The server closes the socket on a message over 16 KiB; this leaves room for what goes around the songs. */
    private const val GUEST_QUEUE_BYTES = 15_500
    private const val PING_INTERVAL_MS = 5_000L
    private const val REPORT_INTERVAL_MS = 10_000L
    private const val END_GRACE_MS = 1_500L
    /** A room outlives a process for at most this long; the server ends every room after 12 hours. */
    private const val RESTORE_WINDOW_MS = 12L * 60 * 60 * 1000
}
