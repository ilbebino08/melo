/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import `in`.melo.presentation.components.meloTagSurface
import `in`.melo.presentation.components.meloPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import `in`.melo.MeloModel
import `in`.melo.R
import `in`.melo.presentation.components.MeloBottomSheet
import `in`.melo.presentation.components.MeloButton
import `in`.melo.presentation.components.MeloButtonSize
import `in`.melo.presentation.components.MeloButtonStyle
import `in`.melo.presentation.components.MeloGroupedList
import `in`.melo.presentation.components.MeloTextField
import `in`.melo.presentation.components.SmartImage
import `in`.melo.presentation.icons.MeloIcons
import `in`.melo.presentation.icons.meloPainter
import `in`.melo.together.NearbyRooms
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.delay
import android.bluetooth.BluetoothDevice
import `in`.melo.data.Onboarding
import `in`.melo.together.NearbyDoor
import `in`.melo.together.NearbyFound
import `in`.melo.together.NearbyLetIn
import `in`.melo.together.NearbyVisibility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import `in`.melo.together.RoomInvite
import android.bluetooth.le.ScanSettings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import `in`.melo.together.RoomListing
import `in`.melo.together.RoomPreview
import `in`.melo.together.RoomTrack
import `in`.melo.together.Together
import `in`.melo.together.artwork
import `in`.melo.together.TogetherInvite
import `in`.melo.together.TogetherNfc
import `in`.melo.ui.glass.MeloSwitch
import `in`.melo.ui.theme.MeloLayout
import `in`.melo.ui.theme.MeloTextSize
import `in`.melo.ui.theme.controlFill
import `in`.melo.ui.theme.label
import `in`.melo.ui.theme.secondaryLabel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Opens and closes the Together sheet from anywhere: a top bar, the player, a link. */
object TogetherUi {
    private val mutableOpen = MutableStateFlow(false)
    val open = mutableOpen.asStateFlow()
    fun show() { mutableOpen.value = true }
    fun hide() { mutableOpen.value = false }
}

/**
 * The Together sheet, hosted once at the root of the app. It opens from the top bar and the player,
 * and on its own when a room link or a tap arrives, to ask before joining.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun TogetherHost(model: MeloModel) {
    val open by TogetherUi.open.collectAsState()
    val invite by TogetherInvite.pending.collectAsState()
    LaunchedEffect(invite) { if (invite != null) TogetherUi.show() }
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        Together.ended.collect { reason ->
            val text = when (reason) {
                Together.EndReason.ENDED -> R.string.together_room_ended
                Together.EndReason.REMOVED -> R.string.together_removed
                Together.EndReason.GONE -> R.string.together_room_gone
            }
            android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    NearbyAskDialog()
    val room by Together.state.collectAsState()
    if (!room.inRoom) NearbyOffer(search = !open)
    if (open) {
        MeloBottomSheet(onDismissRequest = { TogetherUi.hide(); TogetherInvite.handled() }) {
            TogetherSheetContent(model)
        }
    }
}

@Composable
private fun ColumnScope.TogetherSheetContent(model: MeloModel) {
    val room by Together.state.collectAsState()
    val invite by TogetherInvite.pending.collectAsState()
    // Fully open, the sheet would reach under the status bar and the clock would sit on the title.
    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f, fill = false)) {
    Column(
        Modifier.fillMaxWidth().heightIn(max = maxHeight - statusBar - MeloLayout.Space6).verticalScroll(rememberScrollState())
            .padding(horizontal = MeloLayout.PageGutter).padding(bottom = MeloLayout.Space6),
        verticalArrangement = Arrangement.spacedBy(MeloLayout.Space4),
    ) {
        val pending = invite
        AnimatedContent(
            targetState = when {
                pending != null && !(room.code == pending.code.uppercase() && room.inRoom) -> 0
                room.inRoom -> 1
                else -> 2
            },
            label = "togetherPage",
        ) { page ->
            Column(verticalArrangement = Arrangement.spacedBy(MeloLayout.Space4)) {
                when (page) {
                    0 -> pending?.let { JoinInvite(it) }
                    1 -> RoomPage(model, room)
                    else -> StartPage()
                }
            }
        }
    }
    }
}

// ------------------------------------------------------------------------------------- start --

@Composable
private fun StartPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var nickname by rememberSaveable { mutableStateOf(Together.nickname()) }
    var roomName by rememberSaveable { mutableStateOf("") }
    var discoverable by rememberSaveable { mutableStateOf(false) }
    var guestsQueue by rememberSaveable { mutableStateOf(true) }
    // Friends manage the music too, unless anyone at all can walk in; until the person decides.
    var controlChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val guestsControl = controlChoice ?: !discoverable
    var size by rememberSaveable { mutableStateOf(Together.DEFAULT_SIZE) }
    var code by rememberSaveable { mutableStateOf("") }
    var server by rememberSaveable { mutableStateOf(Together.server()) }
    var showServer by rememberSaveable { mutableStateOf(Together.server().isBlank()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val rooms = remember { mutableStateListOf<RoomListing>() }
    val displayName = nickname.ifBlank { Together.displayName() }
    val defaultRoomName = stringResource(R.string.together_default_room_name, displayName)
    val unreachable = stringResource(R.string.together_unreachable)

    suspend fun refreshRooms() {
        Together.discoverable().onSuccess { rooms.clear(); rooms.addAll(it) }
    }
    LaunchedEffect(Unit) { refreshRooms() }
    ListenForTaps()

    Hero(title = stringResource(R.string.together_title), subtitle = stringResource(R.string.together_intro))

    // Start a room.
    Section(stringResource(R.string.together_start_title)) {
        MeloTextField(
            value = roomName, onValueChange = { roomName = it.take(Together.MAX_ROOM_NAME) },
            singleLine = true, placeholder = { Text(defaultRoomName) },
            label = { Text(stringResource(R.string.together_room_name)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
        MeloGroupedList {
            ToggleRow(stringResource(R.string.together_discoverable), stringResource(R.string.together_discoverable_note), discoverable) { discoverable = it }
            ToggleRow(stringResource(R.string.together_guests_control), stringResource(R.string.together_guests_control_note), guestsControl) { controlChoice = it }
            // Managing the queue includes adding to it.
            if (!guestsControl) ToggleRow(stringResource(R.string.together_guests_queue), stringResource(R.string.together_guests_queue_note), guestsQueue) { guestsQueue = it }
            SizeRow(size, Together.MIN_SIZE) { size = it }
        }
        MeloButton(
            text = stringResource(R.string.together_start),
            icon = null,
            leadingContent = { Icon(meloPainter(R.drawable.rounded_group_24), null, Modifier.size(MeloLayout.IconMedium)) },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                busy = true; error = null
                Together.setNickname(nickname)
                scope.launch {
                    Together.create(roomName.ifBlank { defaultRoomName }, discoverable, guestsQueue, size, guestsControl)
                        .onFailure { error = it.message ?: unreachable }
                    busy = false
                }
            },
        )
    }

    // Join one.
    Section(stringResource(R.string.together_join_title), subtitle = stringResource(R.string.together_join_note)) {
        MeloTextField(
            value = code, onValueChange = { code = it.take(400) }, singleLine = true,
            placeholder = { Text(stringResource(R.string.together_code_hint)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { TogetherInvite.parse(code)?.let(TogetherInvite::offer) }),
            isError = code.isNotBlank() && TogetherInvite.parse(code) == null && code.length >= TogetherInvite.CODE_LENGTH,
            modifier = Modifier.fillMaxWidth(),
        )
        MeloButton(
            text = stringResource(R.string.together_join),
            style = MeloButtonStyle.Tonal,
            enabled = TogetherInvite.parse(code) != null,
            modifier = Modifier.fillMaxWidth(),
            onClick = { TogetherInvite.parse(code)?.let(TogetherInvite::offer) },
        )
    }

    if (NearbyRooms.supported(context)) {
        NearbySection()
        VisibilityRow()
        NearbyLetInRow()
        TightSyncRow()
    }

    if (rooms.isNotEmpty()) {
        Section(stringResource(R.string.together_open_rooms)) {
            MeloGroupedList {
                rooms.forEach { listing ->
                    RoomListingRow(listing) { TogetherInvite.offer(RoomInvite(listing.code)) }
                }
            }
        }
    }

    // Who you are, and where rooms live.
    Section(stringResource(R.string.together_you)) {
        MeloTextField(
            value = nickname, onValueChange = { nickname = it.take(40); Together.setNickname(nickname) }, singleLine = true,
            placeholder = { Text(Together.displayName()) },
            label = { Text(stringResource(R.string.together_your_name)) },
            modifier = Modifier.fillMaxWidth(),
        )
        if (showServer) {
            MeloTextField(
                value = server,
                onValueChange = { server = it.trim(); if (Together.setServer(server)) scope.launch { refreshRooms() } },
                singleLine = true, placeholder = { Text("https://") },
                label = { Text(stringResource(R.string.together_server)) },
                supportingText = { Text(stringResource(R.string.together_server_note)) },
                isError = server.isNotBlank() && TogetherInvite.sanitizeServer(server) == null,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Text(
                stringResource(R.string.together_change_server),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clip(MeloLayout.PillShape).clickable { showServer = true }.padding(MeloLayout.Space2),
            )
        }
    }
    error?.let { ErrorNote(it) }
}

@Composable
private fun JoinInvite(invite: RoomInvite) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember(invite) { mutableStateOf<RoomPreview?>(null) }
    var failed by remember(invite) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    // Asked once, before the first room: without it the others see the phone's model.
    val askName = remember { Together.needsName() }
    var name by rememberSaveable { mutableStateOf("") }
    val unreachable = stringResource(R.string.together_unreachable)
    LaunchedEffect(invite) {
        // Looked up again until it answers: the network may only be away for a moment.
        while (preview == null) {
            Together.preview(invite).onSuccess { preview = it; failed = null }
                .onFailure { failed = (it as? Together.TogetherException)?.message ?: unreachable }
            delay(PREVIEW_RETRY_MS)
        }
    }
    Hero(
        title = preview?.name?.takeIf(String::isNotBlank) ?: stringResource(R.string.together_join_invite_title),
        subtitle = preview?.let {
            context.resources.getQuantityString(R.plurals.together_invite_summary, it.memberCount, it.hostName, it.memberCount)
        } ?: failed ?: stringResource(R.string.together_looking_up),
    )
    CodeBadge(invite.code)
    preview?.let { room ->
        room.trackTitle?.takeIf(String::isNotBlank)?.let { title ->
            Section(stringResource(if (room.isPlaying) R.string.together_now_playing else R.string.together_paused)) {
                MeloGroupedList {
                    TrackRow(RoomTrack(videoId = "", title = title, artist = room.trackArtist.orEmpty(), thumbnailUrl = room.thumbnailUrl))
                }
            }
        }
        if (room.members.isNotEmpty()) {
            Section(stringResource(R.string.together_in_room)) {
                MeloGroupedList {
                    room.members.forEach { member ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = MeloLayout.Space4, vertical = MeloLayout.Space2),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space3),
                        ) {
                            Avatar(member.displayName, member.avatarUrl, true)
                            Text(member.displayName, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.label,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            if (member.isHost) Text(stringResource(R.string.together_role_host), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondaryLabel)
                        }
                    }
                }
            }
        }
    }
    if (askName) {
        MeloTextField(
            value = name, onValueChange = { name = it.take(40) }, singleLine = true,
            placeholder = { Text(Together.displayName()) },
            label = { Text(stringResource(R.string.together_your_name)) },
            supportingText = { Text(stringResource(R.string.together_name_note)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    invite.server?.takeIf { it != Together.server() }?.let { other ->
        Text(stringResource(R.string.together_other_server, other.substringAfter("://")),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel)
    }
    // Asked every time: one speaker for everyone, or music on every phone.
    fun join(listenHere: Boolean) {
        busy = true; failed = null
        if (name.isNotBlank()) Together.setNickname(name)
        scope.launch {
            Together.join(invite, listenHere)
                .onSuccess { TogetherInvite.handled() }
                .onFailure { failed = (it as? Together.TogetherException)?.message ?: unreachable }
            busy = false
        }
    }
    val open = !busy && preview?.isFull != true
    Section(stringResource(R.string.together_join_how), subtitle = stringResource(R.string.together_join_how_note)) {
        MeloButton(stringResource(R.string.together_join_listen), modifier = Modifier.fillMaxWidth(), enabled = open, onClick = { join(true) })
        MeloButton(stringResource(R.string.together_join_control), style = MeloButtonStyle.Tonal, modifier = Modifier.fillMaxWidth(), enabled = open, onClick = { join(false) })
        MeloButton(stringResource(R.string.together_not_now), style = MeloButtonStyle.Text, modifier = Modifier.fillMaxWidth(), onClick = { TogetherInvite.handled() })
    }
    if (preview?.isFull == true) ErrorNote(stringResource(R.string.together_full))
}

// -------------------------------------------------------------------------------------- room --

@Composable
private fun RoomPage(model: MeloModel, room: Together.State) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val server = room.server.orEmpty()
    val code = room.code.orEmpty()
    val webLink = TogetherInvite.webUrl(code, server)
    var sharingByTap by remember { mutableStateOf(false) }
    var confirmEnd by remember { mutableStateOf(false) }
    var showQr by remember { mutableStateOf(false) }
    var choosingHeir by remember { mutableStateOf(false) }

    Hero(title = room.name.ifBlank { stringResource(R.string.together_title) }, subtitle = statusLine(room))

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space3)) {
        CodeBadge(code, Modifier.clickable { clipboard.setText(AnnotatedString(webLink)) })
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.together_code_label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondaryLabel)
            Text(
                if (room.discoverable) stringResource(R.string.together_is_discoverable) else stringResource(R.string.together_is_private),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel,
            )
        }
    }

    val shareText = stringResource(R.string.together_share_text, room.name.ifBlank { code }, webLink)
    // Bring people in: a link anywhere, a tap in the room, a code on a camera.
    Row(horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space2)) {
        ActionPill(MeloIcons.Share, stringResource(R.string.together_share_link), Modifier.weight(1f)) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, shareText)
            context.startActivity(Intent.createChooser(send, null))
        }
        if (TogetherNfc.available(context)) {
            ActionPill(null, stringResource(R.string.together_tap_to_share), Modifier.weight(1f), selected = sharingByTap) {
                sharingByTap = !sharingByTap
            }
        }
    }
    if (sharingByTap) TapToShare(webLink) { sharingByTap = false }
    // In person, on a phone without NFC: the camera opens the same link.
    Text(
        stringResource(if (showQr) R.string.together_hide_qr else R.string.together_show_qr),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.clip(MeloLayout.PillShape).clickable { showQr = !showQr }.padding(MeloLayout.Space2),
    )
    if (showQr) QrCode(webLink)

    if (room.following) MeloGroupedList {
        ToggleRow(stringResource(R.string.together_listen_here), stringResource(R.string.together_listen_here_note), room.listenHere) { Together.setListenHere(it) }
    }

    Section(context.resources.getQuantityString(R.plurals.together_listeners, room.members.size, room.members.size)) {
        MeloGroupedList {
            room.members.forEach { member ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = MeloLayout.Space4, vertical = MeloLayout.Space2),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space3),
                ) {
                    Avatar(member.displayName, member.avatarUrl, member.connected)
                    Column(Modifier.weight(1f)) {
                        Text(
                            member.displayName + if (member.memberId == room.you?.memberId) " · " + stringResource(R.string.together_you_marker) else "",
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            stringResource(when {
                                member.isHost -> R.string.together_role_host
                                !member.connected -> R.string.together_role_away
                                member.listening -> R.string.together_role_listening
                                else -> R.string.together_role_controlling
                            }),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel,
                        )
                    }
                    if (room.isHost && !member.isHost) {
                        Text(
                            stringResource(R.string.together_make_host), color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.clip(MeloLayout.PillShape).clickable { Together.setHost(member.memberId) }.padding(MeloLayout.Space2),
                        )
                        Text(
                            stringResource(R.string.together_remove), color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.clip(MeloLayout.PillShape).clickable { Together.kick(member.memberId) }.padding(MeloLayout.Space2),
                        )
                    }
                }
            }
        }
    }

    val at = `in`.melo.together.roomQueueIndexOf(room.queue, room.playback, room.playback.track?.videoId)
    // The room's queue also keeps the songs before this one; [firstNext] turns a row back into its place there.
    val firstNext = at + 1
    val upNext = room.queue.items.drop(firstNext)
    val guestEdits = !room.isHost && room.canControl
    Section(stringResource(R.string.together_up_next), subtitle = stringResource(
        when {
            room.isHost -> R.string.together_queue_host_note
            guestEdits -> R.string.together_queue_control_note
            room.canQueue -> R.string.together_queue_guest_note
            else -> R.string.together_queue_closed_note
        },
    )) {
        if (upNext.isEmpty()) {
            Text(stringResource(R.string.together_queue_empty), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondaryLabel)
        } else {
            MeloGroupedList {
                upNext.forEachIndexed { index, track ->
                    val place = firstNext + index
                    TrackRow(
                        track,
                        onClick = if (guestEdits) ({ Together.playNow(track, place) }) else null,
                        onMoveUp = when {
                            index == 0 -> null
                            room.isHost -> ({ moveInHostQueue(model, track.videoId, -1) })
                            guestEdits -> ({ Together.queueMove(place, place - 1, track.videoId) })
                            else -> null
                        },
                        onRemove = when {
                            room.isHost -> ({ removeFromHostQueue(model, track.videoId) })
                            guestEdits -> ({ Together.queueRemove(track.videoId, place) })
                            else -> null
                        },
                    )
                }
            }
            if (room.isHost || guestEdits) ClearQueue { if (room.isHost) model.player.clearExceptCurrent() else Together.queueClear() }
        }
    }

    if (room.isHost) {
        MeloGroupedList {
            ToggleRow(stringResource(R.string.together_guests_control), stringResource(R.string.together_guests_control_note), !room.hostOnlyControl) {
                Together.setGuestsControl(it)
            }
            // Managing the queue includes adding to it.
            if (room.hostOnlyControl) ToggleRow(stringResource(R.string.together_guests_queue), stringResource(R.string.together_guests_queue_note), room.guestsCanQueue) {
                Together.setGuestsCanQueue(it)
            }
            // Never below the phones already in the room.
            SizeRow(room.maxMembers, maxOf(Together.MIN_SIZE, room.members.size)) { Together.setMaxMembers(it) }
        }
        if (NearbyRooms.supported(context)) VisibilityRow()
    }

    val others = room.members.filter { it.memberId != room.you?.memberId }
    if (room.isHost && others.isNotEmpty()) {
        if (choosingHeir) {
            Section(stringResource(R.string.together_choose_heir), subtitle = stringResource(R.string.together_choose_heir_note)) {
                MeloGroupedList {
                    others.forEach { member ->
                        Row(
                            Modifier.fillMaxWidth().clickable { scope.launch { Together.leave(handTo = member.memberId) } }
                                .heightIn(min = 56.dp).padding(horizontal = MeloLayout.Space4, vertical = MeloLayout.Space2),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space3),
                        ) {
                            Avatar(member.displayName, member.avatarUrl, member.connected)
                            Text(member.displayName, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.label,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Icon(MeloIcons.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.secondaryLabel)
                        }
                    }
                }
            }
        } else {
            MeloButton(stringResource(R.string.together_leave_hand_over), style = MeloButtonStyle.Tonal, modifier = Modifier.fillMaxWidth(),
                onClick = { choosingHeir = true; confirmEnd = false })
        }
    }

    if (room.isHost) {
        MeloButton(
            stringResource(if (confirmEnd) R.string.together_end_confirm else R.string.together_end),
            containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError,
            modifier = Modifier.fillMaxWidth(),
            onClick = { if (confirmEnd) Together.end() else confirmEnd = true },
        )
    } else {
        MeloButton(stringResource(R.string.together_leave), style = MeloButtonStyle.Tonal, modifier = Modifier.fillMaxWidth(),
            onClick = { scope.launch { Together.leave() } })
    }
}

/** Empties the room's queue for everyone, so it asks first, as the player's queue does. */
@Composable
private fun ClearQueue(onClear: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    if (confirm) Text(stringResource(R.string.queue_dialog_clear_queue_message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.label)
    Row(horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space2)) {
        Text(
            stringResource(R.string.queue_action_clear_queue),
            style = MaterialTheme.typography.labelLarge, color = if (confirm) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            modifier = Modifier.clip(MeloLayout.PillShape).clickable { if (confirm) { confirm = false; onClear() } else confirm = true }.padding(MeloLayout.Space2),
        )
        if (confirm) Text(
            stringResource(R.string.together_not_now),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clip(MeloLayout.PillShape).clickable { confirm = false }.padding(MeloLayout.Space2),
        )
    }
}

@Composable
private fun statusLine(room: Together.State): String {
    val host = room.host?.displayName.orEmpty()
    return when {
        room.connection != Together.Connection.LIVE -> stringResource(R.string.together_reconnecting)
        room.isHost -> stringResource(R.string.together_you_host)
        !room.listenHere -> stringResource(R.string.together_controlling, host)
        else -> stringResource(R.string.together_following, host)
    }
}

/** The host's player holds the shared queue; editing the room's is editing that. */
private fun hostIndexOf(model: MeloModel, id: String): Int? {
    val playback = model.player.state.value
    return (playback.index + 1 until playback.queue.size).firstOrNull { playback.queue[it].id == id }
}

private fun removeFromHostQueue(model: MeloModel, id: String) {
    hostIndexOf(model, id)?.let(model.player::removeAt)
}

private fun moveInHostQueue(model: MeloModel, id: String, by: Int) {
    val from = hostIndexOf(model, id) ?: return
    val to = from + by
    if (to > model.player.state.value.index) model.player.move(from, to)
}

// ----------------------------------------------------------------------------------- nearby --

/** Rooms and people on phones close by. Searches while the page is open, once the permission is there. */
@Composable
private fun NearbySection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var searching by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var around by remember { mutableStateOf(NearbyFound()) }
    var asking by remember { mutableStateOf<String?>(null) }
    val rooms = remember { mutableStateMapOf<String, RoomListing>() }
    val people = remember { mutableStateMapOf<BluetoothDevice, RoomListing>() }
    fun search() {
        problem = when {
            !NearbyRooms.bluetoothOn(context) -> R.string.together_nearby_bluetooth_off
            NearbyRooms.locationMissing(context) -> R.string.together_nearby_location_off
            else -> null
        }
        searching = problem == null
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) search() else problem = R.string.together_nearby_denied
    }
    LaunchedEffect(Unit) { if (NearbyRooms.allowed(context, NearbyRooms.scanPermissions)) search() }
    LaunchedEffect(searching) {
        if (!searching) return@LaunchedEffect
        NearbyRooms.search(context).collect { around = it }
        // The search ended by itself: Android refused it.
        searching = false; problem = R.string.together_nearby_failed
    }
    // The beacon gives only a code; the server says what the room is, and whether it is still there.
    LaunchedEffect(around.codes) {
        rooms.keys.retainAll(around.codes)
        while (around.codes.isNotEmpty()) {
            around.codes.forEach { code ->
                launch {
                    Together.preview(RoomInvite(code)).onSuccess {
                        rooms[code] = RoomListing(code, it.name, it.hostName, it.memberCount, it.maxMembers, it.isPlaying, it.trackTitle, it.trackArtist, it.thumbnailUrl)
                    }.onFailure { rooms.remove(code) }
                }
            }
            delay(NEARBY_REFRESH_MS)
        }
    }
    // Someone who only plays music says who they are when asked, one phone at a time.
    LaunchedEffect(around.people, asking) {
        people.keys.retainAll(around.people)
        while (asking == null && around.people.any { it !in people }) {
            around.people.filter { it !in people }.forEach { device ->
                NearbyDoor.card(context, device)?.takeIf { it.name.isNotBlank() }?.let {
                    people[device] = RoomListing("", it.name, it.name, 1, isPlaying = true, trackTitle = it.title.ifBlank { null }, trackArtist = it.artist.ifBlank { null })
                }
            }
            delay(NEARBY_REFRESH_MS)
        }
    }
    Section(stringResource(R.string.together_nearby), subtitle = stringResource(R.string.together_nearby_note)) {
        if (rooms.isNotEmpty() || people.isNotEmpty()) MeloGroupedList {
            rooms.values.sortedBy(RoomListing::code).forEach { listing ->
                RoomListingRow(listing) { TogetherInvite.offer(RoomInvite(listing.code)) }
            }
            people.entries.sortedBy { it.value.name }.forEach { (device, listing) ->
                RoomListingRow(listing) {
                    if (asking == null) scope.launch {
                        asking = listing.name; problem = null
                        val code = NearbyDoor.ask(context, device)
                        asking = null
                        if (code != null) TogetherInvite.offer(RoomInvite(code)) else problem = R.string.together_nearby_ask_refused
                    }
                }
            }
        }
        if (searching) {
            val line = asking?.let { stringResource(R.string.together_nearby_ask_waiting, it) }
                ?: stringResource(R.string.together_nearby_searching).takeIf { rooms.isEmpty() && people.isEmpty() }
            if (line != null) Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondaryLabel)
        } else MeloButton(
            text = stringResource(R.string.together_nearby_find), style = MeloButtonStyle.Tonal, modifier = Modifier.fillMaxWidth(),
            onClick = {
                if (NearbyRooms.allowed(context, NearbyRooms.scanPermissions)) search() else permission.launch(NearbyRooms.scanPermissions)
            },
        )
        problem?.let { ErrorNote(stringResource(it)) }
    }
}

private const val NEARBY_REFRESH_MS = 10_000L
private const val PREVIEW_RETRY_MS = 5_000L

private val NearbyVisibility.title: Int get() = when (this) {
    NearbyVisibility.NEVER -> R.string.together_visible_never
    NearbyVisibility.IN_ROOM -> R.string.together_visible_room
    NearbyVisibility.WHILE_PLAYING -> R.string.together_visible_playing
}

private val NearbyVisibility.note: Int get() = when (this) {
    NearbyVisibility.NEVER -> R.string.together_visible_never_note
    NearbyVisibility.IN_ROOM -> R.string.together_visible_room_note
    NearbyVisibility.WHILE_PLAYING -> R.string.together_visible_playing_note
}

@Composable
private fun visibilityOptions(text: (NearbyVisibility) -> Int): Map<String, String> =
    NearbyVisibility.entries.associate { it.name to stringResource(text(it)) }

/** Keeps the choice, by its name, then asks Android for what it needs, and only if it needs something. */
@Composable
private fun rememberVisibilityChoice(): (String) -> Unit {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { NearbyRooms.refresh() }
    return { key ->
        val option = NearbyVisibility.valueOf(key)
        NearbyRooms.setVisibility(option)
        val needed = NearbyRooms.permissionsFor(option)
        if (!NearbyRooms.allowed(context, needed)) permission.launch(needed)
    }
}

/** When the phones around see this one: a row like those in Settings, with their sheet of options. */
@Composable
private fun VisibilityRow() {
    val context = LocalContext.current
    val choice by NearbyRooms.visibility.collectAsState()
    val visible by NearbyRooms.visible.collectAsState()
    val choose = rememberVisibilityChoice()
    val shown = choice ?: NearbyVisibility.NEVER
    ThemeSelectorItem(
        label = stringResource(R.string.together_nearby_visible),
        description = stringResource(R.string.together_visible_question_note),
        options = visibilityOptions { it.title }, details = visibilityOptions { it.note },
        selectedKey = shown.name, onSelectionChanged = choose,
        leadingIcon = { Icon(MeloIcons.Bluetooth, null, tint = MaterialTheme.colorScheme.secondary) },
    )
    when {
        visible -> Text(stringResource(R.string.together_visible_now), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel)
        shown != NearbyVisibility.NEVER && !NearbyRooms.allowed(context, NearbyRooms.beaconPermissions) -> ErrorNote(stringResource(R.string.together_nearby_denied))
    }
}

/** Whether this phone keeps to the room as closely as it can; in Settings and on the Together page. */
@Composable
internal fun TightSyncRow() {
    val tight by Together.tightSync.collectAsState()
    val room by Together.state.collectAsState()
    // In a room with nothing to keep in step with, the switch rests and says why.
    val useful = !room.inRoom || room.syncMatters
    SwitchSettingItem(
        title = stringResource(R.string.together_tight_sync),
        subtitle = stringResource(when {
            useful -> R.string.together_tight_sync_note
            room.following && !room.listenHere -> R.string.together_tight_sync_control_only
            else -> R.string.together_tight_sync_alone
        }),
        checked = tight, onCheckedChange = Together::setTightSync, enabled = useful,
        leadingIcon = { Icon(MeloIcons.MusicNote, null, tint = MaterialTheme.colorScheme.secondary) },
    )
}

/** Who gets in without asking the owner; in Settings and on the Together page. */
@Composable
internal fun NearbyLetInRow() {
    if (!NearbyRooms.supported(LocalContext.current)) return
    val choice by NearbyRooms.letIn.collectAsState()
    ThemeSelectorItem(
        label = stringResource(R.string.together_let_in),
        description = stringResource(R.string.together_let_in_note),
        options = mapOf(
            NearbyLetIn.ASK.name to stringResource(R.string.together_let_in_ask),
            NearbyLetIn.IN_CAR.name to stringResource(R.string.together_let_in_car),
            NearbyLetIn.ALWAYS.name to stringResource(R.string.together_let_in_always),
        ),
        details = mapOf(
            NearbyLetIn.IN_CAR.name to stringResource(R.string.together_let_in_car_note),
            NearbyLetIn.ALWAYS.name to stringResource(R.string.together_let_in_always_note),
        ),
        selectedKey = choice.name, onSelectionChanged = { NearbyRooms.setLetIn(NearbyLetIn.valueOf(it)) },
        leadingIcon = { Icon(MeloIcons.Person, null, tint = MaterialTheme.colorScheme.secondary) },
    )
}

/** Asked on the first start after the welcome, until it is answered: whether the phones around may see this one. */
@Composable
fun NearbyQuestion() {
    val context = LocalContext.current
    val choice by NearbyRooms.visibility.collectAsState()
    val welcomed by Onboarding.done.collectAsState()
    var open by rememberSaveable { mutableStateOf(false) }
    // Outside the sheet: Android's answer comes after the sheet has closed.
    val choose = rememberVisibilityChoice()
    LaunchedEffect(welcomed) {
        val due = withContext(Dispatchers.IO) { !Onboarding.shouldShow(context) }
        if (due && choice == null && NearbyRooms.supported(context) &&
            !context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)) open = true
    }
    if (open) SettingsOptionsSheet(
        title = stringResource(R.string.together_visible_question), note = stringResource(R.string.together_visible_question_note),
        options = visibilityOptions { it.title }, details = visibilityOptions { it.note },
        selectedKey = choice?.name.orEmpty(),
        onSelect = { choose(it); open = false }, onDismiss = { open = false },
    )
}

/** A room, or someone who plays music and can be asked ([device]). */
private class Offer(val hostName: String, val song: String?, val code: String?, val device: BluetoothDevice?)

/**
 * While Melo is on screen it listens for rooms and people close by, once the permission is there, and
 * offers to join each one once. The Together page lists them all, so the search rests while it is open.
 */
@Composable
private fun NearbyOffer(search: Boolean) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var offer by remember { mutableStateOf<Offer?>(null) }
    var asking by remember { mutableStateOf<Job?>(null) }
    var joining by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val refused = stringResource(R.string.together_nearby_ask_refused)
    val unreachable = stringResource(R.string.together_unreachable)
    val searching = search && offer == null
    LaunchedEffect(searching) {
        if (!searching || !NearbyRooms.supported(context)) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Phones whose card was read already: their address changes now and then, so names count too.
            val read = mutableSetOf<BluetoothDevice>()
            while (true) {
                if (NearbyRooms.allowed(context, NearbyRooms.scanPermissions) && NearbyRooms.bluetoothOn(context) && !Onboarding.shouldShow(context)) {
                    // Each find is looked up before the next; a newer one meanwhile starts over.
                    NearbyRooms.search(context, ScanSettings.SCAN_MODE_BALANCED).collectLatest { found ->
                        found.codes.filter { it !in NearbyRooms.offered }.forEach { code ->
                            val room = Together.preview(RoomInvite(code)).getOrNull() ?: return@forEach
                            if (room.isFull) return@forEach
                            NearbyRooms.offered += code
                            offer = Offer(room.hostName, songLine(room.trackTitle, room.trackArtist), code, null)
                            return@collectLatest
                        }
                        found.people.filter { it !in read }.forEach { device ->
                            val card = NearbyDoor.card(context, device)?.takeIf { it.name.isNotBlank() } ?: return@forEach
                            read += device
                            if (!NearbyRooms.offered.add(card.name)) return@forEach
                            offer = Offer(card.name, songLine(card.title, card.artist), null, device)
                            return@collectLatest
                        }
                    }
                }
                delay(NEARBY_REFRESH_MS)
            }
        }
    }
    val now = offer ?: return
    fun close() { asking?.cancel(); asking = null; problem = null; offer = null }
    // Not in this composition's own scope: it goes away the moment the room is entered.
    fun enter(listenHere: Boolean) {
        problem = null
        asking = NearbyRooms.scope.launch {
            val code = now.code ?: NearbyDoor.ask(context, now.device!!)
            if (code == null) { problem = refused; asking = null; return@launch }
            NearbyRooms.offered += code
            // From here on a closed sheet does not stop it halfway into the room.
            asking = null; joining = true
            Together.join(RoomInvite(code), listenHere)
                .onSuccess { offer = null }
                .onFailure { problem = (it as? Together.TogetherException)?.message ?: unreachable }
            joining = false
        }
    }
    NearbySheet(
        title = stringResource(R.string.together_nearby_offer_title, now.hostName),
        text = if (asking != null && now.code == null) stringResource(R.string.together_nearby_ask_waiting, now.hostName)
            else listOfNotNull(stringResource(R.string.together_nearby_offer_note), now.song).joinToString("\n"),
        onDismiss = ::close,
    ) {
        problem?.let { ErrorNote(it) }
        val free = asking == null && !joining
        MeloButton(stringResource(R.string.together_nearby_offer_listen), modifier = Modifier.fillMaxWidth(), enabled = free, onClick = { enter(true) })
        MeloButton(stringResource(R.string.together_nearby_offer_control), style = MeloButtonStyle.Tonal, modifier = Modifier.fillMaxWidth(), enabled = free, onClick = { enter(false) })
        MeloButton(stringResource(R.string.together_nearby_offer_no), style = MeloButtonStyle.Text, modifier = Modifier.fillMaxWidth(), onClick = ::close)
    }
}

/** A question about someone close by, in the sheet Melo asks everything else in. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun NearbySheet(title: String, text: String, onDismiss: () -> Unit, choices: @Composable ColumnScope.() -> Unit) {
    MeloBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = MeloLayout.PageGutter).padding(bottom = MeloLayout.Space6),
            verticalArrangement = Arrangement.spacedBy(MeloLayout.Space3),
        ) {
            Hero(title = title, subtitle = text)
            choices()
        }
    }
}

private fun songLine(title: String?, artist: String?): String? =
    title?.takeIf(String::isNotBlank)?.let { listOfNotNull(it, artist?.takeIf(String::isNotBlank)).joinToString(" – ") }

/** Someone close by asks to listen along, while Melo is on screen; the notification asks the same. */
@Composable
private fun NearbyAskDialog() {
    val ask by NearbyDoor.asking.collectAsState()
    val who = ask ?: return
    NearbySheet(
        title = stringResource(R.string.together_nearby_ask_title, who.name),
        text = stringResource(R.string.together_nearby_ask_note),
        onDismiss = { NearbyDoor.answer(false) },
    ) {
        MeloButton(stringResource(R.string.together_nearby_ask_yes), modifier = Modifier.fillMaxWidth(), onClick = { NearbyDoor.answer(true) })
        MeloButton(stringResource(R.string.together_nearby_ask_no), style = MeloButtonStyle.Text, modifier = Modifier.fillMaxWidth(), onClick = { NearbyDoor.answer(false) })
    }
}

// ------------------------------------------------------------------------------------- taps --

/** While the room's page is closed to taps (not in a room), a tag or a sharing phone held to this one offers its room. */
@Composable
private fun ListenForTaps() {
    val activity = LocalContext.current.findActivity() ?: return
    if (!TogetherNfc.available(activity)) return
    DisposableEffect(activity) {
        TogetherNfc.listen(activity) { tag -> TogetherNfc.readInvite(tag)?.let { TogetherInvite.offer(it) } }
        onDispose { TogetherNfc.stopListening(activity) }
    }
}

@Composable
private fun TapToShare(link: String, onDone: () -> Unit) {
    val activity = LocalContext.current.findActivity() ?: return
    val nfcOn = TogetherNfc.enabled(activity)
    DisposableEffect(link) {
        TogetherNfc.startSharing(activity, link)
        onDispose { TogetherNfc.stopSharing(activity) }
    }
    Hint(
        icon = R.drawable.rounded_nfc_24,
        text = stringResource(when {
            !nfcOn -> R.string.together_nfc_off
            !TogetherNfc.canEmulate(activity) -> R.string.together_nfc_no_hce
            else -> R.string.together_tap_hint
        }),
        action = stringResource(R.string.together_done), onAction = onDone,
    )
}

private fun Context.findActivity(): Activity? {
    var context: Context? = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return null
}

// ---------------------------------------------------------------------------------- pieces --

@Composable
private fun Hero(title: String, subtitle: String) {
    if (`in`.melo.ui.theme.isBrutalDesign()) {
        Column(Modifier.fillMaxWidth()) {
            `in`.melo.presentation.brutal.StretchText(title, `in`.melo.ui.theme.BrutalNames.Large, Modifier.fillMaxWidth(), twoLines = true, heading = true)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondaryLabel)
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space3)) {
        Box(
            Modifier.size(52.dp).clip(MeloLayout.PillShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(meloPainter(R.drawable.rounded_group_24), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.label,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondaryLabel)
        }
    }
}

@Composable
private fun Section(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(MeloLayout.Space2)) {
        if (`in`.melo.ui.theme.isBrutalDesign()) `in`.melo.presentation.brutal.StretchText(title, `in`.melo.ui.theme.BrutalNames.Header, Modifier.fillMaxWidth(), heading = true)
        else Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.label,
            modifier = Modifier.semantics { heading() })
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel)
        content()
    }
}

@Composable
private fun ToggleRow(title: String, note: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(horizontal = MeloLayout.Space4, vertical = MeloLayout.Space3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = MeloLayout.Space3)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.label)
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel)
        }
        MeloSwitch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun CodeBadge(code: String, modifier: Modifier = Modifier) {
    Text(
        code.chunked(3).joinToString(" "),
        fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = `in`.melo.ui.theme.meloTextSize(26.sp, androidx.compose.material3.MaterialTheme.typography.headlineMedium), letterSpacing = 3.sp,
        color = MaterialTheme.colorScheme.label,
        modifier = modifier.meloTagSurface(MeloLayout.CardShape)
            .padding(horizontal = MeloLayout.Space4, vertical = MeloLayout.Space2),
    )
}

@Composable
private fun ActionPill(icon: androidx.compose.ui.graphics.vector.ImageVector?, label: String, modifier: Modifier, selected: Boolean = false, onClick: () -> Unit) {
    // The theme's own button: filled while chosen, the grey one otherwise.
    MeloButton(
        text = label,
        onClick = onClick,
        modifier = modifier,
        icon = icon,
        leadingContent = if (icon != null) null else {
            { Icon(meloPainter(R.drawable.rounded_nfc_24), null, modifier = Modifier.size(MeloLayout.IconMedium)) }
        },
        size = MeloButtonSize.Medium,
        style = if (selected) MeloButtonStyle.Primary else MeloButtonStyle.Tonal,
    )
}

@Composable
private fun Hint(icon: Int, text: String, action: String, onAction: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().meloPanel(MeloLayout.CardShape, color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f))
            .padding(MeloLayout.Space4),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space3),
    ) {
        Icon(meloPainter(icon), null, tint = MaterialTheme.colorScheme.primary)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.label, modifier = Modifier.weight(1f))
        MeloButton(action, onClick = onAction, size = MeloButtonSize.Medium, style = MeloButtonStyle.Text)
    }
}

@Composable
private fun Avatar(name: String, url: String?, online: Boolean) {
    Box(Modifier.size(40.dp)) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            Text(name.trim().take(1).uppercase(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            if (url != null) SmartImage(model = url, contentDescription = null, modifier = Modifier.size(40.dp).clip(CircleShape))
        }
        // Presence: green while the device holds its connection, grey while it is away.
        Box(
            Modifier.align(Alignment.BottomEnd).size(12.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surface).padding(2.dp)
                .clip(CircleShape).background(if (online) `in`.melo.ui.theme.meloPositiveColor else MaterialTheme.colorScheme.secondaryLabel),
        )
    }
}

@Composable
private fun TrackRow(track: RoomTrack, onClick: (() -> Unit)? = null, onMoveUp: (() -> Unit)? = null, onRemove: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .heightIn(min = 60.dp).padding(horizontal = MeloLayout.Space3, vertical = MeloLayout.Space2),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space3),
    ) {
        Box(Modifier.size(44.dp).clip(MeloLayout.ArtworkShape).background(MaterialTheme.colorScheme.controlFill), contentAlignment = Alignment.Center) {
            Icon(MeloIcons.MusicNote, null, tint = MaterialTheme.colorScheme.secondaryLabel)
            track.artwork?.let { SmartImage(model = it, contentDescription = null, modifier = Modifier.size(44.dp).clip(MeloLayout.ArtworkShape)) }
        }
        Column(Modifier.weight(1f)) {
            Text(track.title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val byline = listOfNotNull(
                track.artist.takeIf(String::isNotBlank),
                track.addedBy?.takeIf(String::isNotBlank)?.let { stringResource(R.string.together_added_by, it) },
            ).joinToString(" · ")
            Text(byline, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        onMoveUp?.let { SmallIcon(MeloIcons.KeyboardArrowUp, stringResource(R.string.together_move_up), it) }
        onRemove?.let { SmallIcon(MeloIcons.Close, stringResource(R.string.together_remove), it) }
    }
}

@Composable
private fun RoomListingRow(listing: RoomListing, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 60.dp).padding(horizontal = MeloLayout.Space3, vertical = MeloLayout.Space2),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MeloLayout.Space3),
    ) {
        Avatar(listing.hostName, null, listing.isPlaying)
        Column(Modifier.weight(1f)) {
            Text(listing.name.ifBlank { listing.hostName }, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val context = LocalContext.current
            val line = listOfNotNull(
                context.resources.getQuantityString(R.plurals.together_listening_count, listing.memberCount, listing.memberCount),
                listing.trackTitle?.let { title -> listOfNotNull(title, listing.trackArtist).joinToString(" – ") },
            ).joinToString(" · ")
            Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(MeloIcons.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.secondaryLabel)
    }
}

@Composable
private fun SmallIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit) {
    `in`.melo.presentation.components.MeloRowIconButton(onClick = onClick) {
        Icon(icon, description, tint = MaterialTheme.colorScheme.secondaryLabel, modifier = Modifier.size(20.dp))
    }
}

/** How many phones a room holds, stepped one at a time between [min] and the server's limit. */
@Composable
private fun SizeRow(value: Int, min: Int, onChange: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = MeloLayout.Space4, end = MeloLayout.Space2, top = MeloLayout.Space2, bottom = MeloLayout.Space2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = MeloLayout.Space3)) {
            Text(stringResource(R.string.together_room_size), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.label)
            Text(stringResource(R.string.together_room_size_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel)
        }
        StepButton("−", stringResource(R.string.together_size_fewer), value > min) { onChange(value - 1) }
        Text(value.toString(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.label, modifier = Modifier.padding(horizontal = MeloLayout.Space2))
        StepButton("+", stringResource(R.string.together_size_more), value < Together.MAX_SIZE) { onChange(value + 1) }
    }
}

@Composable
private fun StepButton(symbol: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    // The theme's grey round button, as every other round button in a sheet.
    `in`.melo.presentation.components.MeloTonalIconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.semantics { contentDescription = description },
    ) {
        Text(symbol, style = MaterialTheme.typography.titleLarge,
            color = if (enabled) MaterialTheme.colorScheme.label else MaterialTheme.colorScheme.secondaryLabel.copy(alpha = 0.4f))
    }
}

/** The room's link as a QR code, dark on white so every camera reads it in any theme. */
@Composable
private fun QrCode(link: String) {
    val matrix = remember(link) {
        runCatching {
            com.google.zxing.qrcode.QRCodeWriter().encode(link, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0,
                mapOf(com.google.zxing.EncodeHintType.MARGIN to 0))
        }.getOrNull()
    } ?: return
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(MeloLayout.Space2)) {
        Box(Modifier.clip(MeloLayout.CardShape).background(Color.White).padding(MeloLayout.Space4)) {
            Canvas(Modifier.size(200.dp).semantics { contentDescription = link }) {
                val cell = size.width / matrix.width
                for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
                    if (matrix[x, y]) drawRect(Color.Black, androidx.compose.ui.geometry.Offset(x * cell, y * cell),
                        androidx.compose.ui.geometry.Size(cell + 0.5f, cell + 0.5f))
                }
            }
        }
        Text(stringResource(R.string.together_qr_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondaryLabel)
    }
}

@Composable
private fun ErrorNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}
