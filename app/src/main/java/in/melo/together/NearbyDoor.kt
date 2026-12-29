/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import `in`.melo.MainActivity
import `in`.melo.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What a visitor reads: who plays here and what, then the answer to their own question. */
@Serializable
internal data class NearbyCard(
    val name: String = "", val title: String = "", val artist: String = "",
    /** Null while there is no answer; blank for a no; the room's code for a yes. */
    val code: String? = null,
) {
    fun encode(): ByteArray {
        val full = json.encodeToString(serializer(), copy(name = name.take(40), title = title.take(40), artist = artist.take(30))).toByteArray()
        // An attribute holds 512 bytes at most: the song gives way to the name and the answer.
        return if (full.size <= MAX_BYTES) full else json.encodeToString(serializer(), NearbyCard(name = name.take(20), code = code)).toByteArray()
    }

    companion object {
        const val MAX_BYTES = 512
        private val json = Json { ignoreUnknownKeys = true }
        /** Read from a stranger's phone: anything unexpected is no card, and an unlikely code is a no. */
        fun decode(data: ByteArray?): NearbyCard? = data?.takeIf { it.size <= MAX_BYTES }
            ?.let { runCatching { json.decodeFromString(serializer(), it.decodeToString()) }.getOrNull() }
            ?.let { card -> card.copy(
                name = cleanName(card.name), title = card.title.take(40), artist = card.artist.take(30),
                code = card.code?.let { code -> TogetherInvite.parse(code)?.takeIf { it.server == null }?.code.orEmpty() },
            ) }

        fun cleanName(raw: String): String = raw.filterNot(Char::isISOControl).trim().take(40)
    }
}

/**
 * Asking someone close by to listen along, over a short Bluetooth LE connection. The visitor reads
 * the [NearbyCard], writes their name to ask, then reads the card again until it holds the answer.
 */
object NearbyDoor {
    private const val TAG = "MeloNearby"
    private const val CHANNEL = "melo_nearby_ask"
    private const val NOTIFICATION = 7302
    private val CARD: UUID = UUID.fromString("6d656c6f-746f-6765-7468-65726a616d32")
    /** An unanswered question is a no after this long, and after a no nobody can ask for a while. */
    private const val ANSWER_WINDOW_MS = 60_000L
    private const val QUIET_AFTER_NO_MS = 30_000L
    /** Long enough for the visitor to read the answer, a slow server included. */
    private const val KEEP_ANSWER_MS = 60_000L
    private const val VISIT_TIMEOUT_MS = 12_000L
    private const val READ_EVERY_MS = 1_500L

    private var server: BluetoothGattServer? = null
    private var app: Context? = null
    private val answers = ConcurrentHashMap<String, String>()
    private var timeout: Job? = null
    private var quietUntilMs = 0L
    private var answering = false
    private val mutableAsking = MutableStateFlow<NearbyAsk?>(null)
    /** Who waits for an answer from this phone's owner. */
    val asking: StateFlow<NearbyAsk?> = mutableAsking.asStateFlow()

    /** Someone still waits, or has yet to read the answer: the door cannot close on them. */
    internal val busy: Boolean get() = mutableAsking.value != null || answering || answers.isNotEmpty()

    // ------------------------------------------------------------------------------------- owner --

    @SuppressLint("MissingPermission")
    internal fun keepOpen(context: Context, open: Boolean) {
        app = context.applicationContext
        if (open == (server != null)) return
        if (!open) {
            runCatching { server?.close() }
            server = null
            answers.clear()
            settle()
            return
        }
        server = runCatching {
            context.getSystemService(BluetoothManager::class.java).openGattServer(app, Visitors)?.also { door ->
                door.addService(BluetoothGattService(NearbyRooms.SERVICE.uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                    addCharacteristic(BluetoothGattCharacteristic(
                        CARD, BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
                        BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
                    ))
                })
            }
        }.onFailure { Log.w(TAG, "door not opened: ${it.javaClass.simpleName}") }.getOrNull()
    }

    /** Called on Bluetooth's own threads. */
    @SuppressLint("MissingPermission")
    private object Visitors : BluetoothGattServerCallback() {
        /** The card as each visitor began to read it: a long one is read in parts, which have to match. */
        private val reading = ConcurrentHashMap<String, ByteArray>()

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            val card = if (offset == 0) null else reading[device.address]
            val value = card ?: NearbyCard(
                Together.displayName(), NearbyRooms.playing?.first.orEmpty(), NearbyRooms.playing?.second.orEmpty(), answers[device.address],
            ).encode().also { reading[device.address] = it }
            val status = if (offset <= value.size) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_INVALID_OFFSET
            runCatching { server?.sendResponse(device, requestId, status, offset, if (offset < value.size) value.copyOfRange(offset, value.size) else ByteArray(0)) }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            val fine = !preparedWrite && offset == 0 && value != null
            if (responseNeeded) runCatching { server?.sendResponse(device, requestId, if (fine) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null) }
            if (fine) NearbyRooms.scope.launch { onAsk(device.address, NearbyCard.cleanName(value!!.decodeToString())) }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState != BluetoothProfile.STATE_DISCONNECTED) return
            reading.remove(device.address)
            NearbyRooms.scope.launch {
                answers.remove(device.address)
                if (mutableAsking.value?.address == device.address && !answering) settle()
                NearbyRooms.refresh()
            }
        }
    }

    private fun onAsk(address: String, name: String) {
        val room = Together.state.value
        val waiting = mutableAsking.value
        val welcome = NearbyRooms.letIn.value.withoutAsking(NearbyRooms.inCar)
        if (waiting?.address == address) return
        if (waiting != null || answering || name.isBlank() || room.following || (!welcome && SystemClock.elapsedRealtime() < quietUntilMs)) { answers[address] = ""; return }
        // Someone else was let in a moment ago: the room is there already, but this is a new question.
        answers.remove(address)
        mutableAsking.value = NearbyAsk(address, name)
        if (welcome) { answer(true); return }
        app?.let { notifyAsk(it, name) }
        timeout = NearbyRooms.scope.launch { delay(ANSWER_WINDOW_MS); answer(false) }
    }

    /** The owner's answer. A yes makes the room, or gives the code of the one already open. */
    fun answer(yes: Boolean) {
        val ask = mutableAsking.value ?: return
        val context = app ?: return
        if (answering) return
        settle()
        if (!yes) {
            quietUntilMs = SystemClock.elapsedRealtime() + QUIET_AFTER_NO_MS
            answers[ask.address] = ""
            forgetLater(ask.address)
            return
        }
        answering = true
        NearbyRooms.scope.launch {
            val room = Together.state.value
            val code = if (room.isHost) room.code else
                Together.create(context.getString(R.string.together_default_room_name, Together.displayName()), discoverable = false, guestsCanQueue = true)
                    .onSuccess(NearbyRooms::openedFor).onFailure { Together.notice(R.string.together_unreachable) }.getOrNull()
            answers[ask.address] = code.orEmpty()
            answering = false
            forgetLater(ask.address)
        }
    }

    private fun forgetLater(address: String) {
        NearbyRooms.scope.launch { delay(KEEP_ANSWER_MS); answers.remove(address); NearbyRooms.refresh() }
    }

    private fun settle() {
        // Last, as answer() may be running inside this very job.
        val waiting = timeout
        timeout = null
        mutableAsking.value = null
        app?.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION)
        if (waiting != null) NearbyRooms.scope.launch { waiting.cancel() }
    }

    private fun notifyAsk(context: Context, name: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.together_nearby_ask_channel), NotificationManager.IMPORTANCE_HIGH))
        fun reply(yes: Boolean) = PendingIntent.getBroadcast(
            context, if (yes) 1 else 0, Intent(context, NearbyAskReceiver::class.java).putExtra(NearbyAskReceiver.YES, yes),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(NOTIFICATION, NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_melo)
            .setContentTitle(context.getString(R.string.together_nearby_ask_title, name))
            .setContentText(context.getString(R.string.together_nearby_ask_note))
            .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true).setTimeoutAfter(ANSWER_WINDOW_MS)
            .addAction(0, context.getString(R.string.together_nearby_ask_no), reply(false))
            .addAction(0, context.getString(R.string.together_nearby_ask_yes), reply(true))
            .build())
    }

    // ----------------------------------------------------------------------------------- visitor --

    /** Who [device] is and what it plays; null when it cannot be read. */
    internal suspend fun card(context: Context, device: BluetoothDevice): NearbyCard? =
        visit(context, device) { it.read() }

    /** Asks to listen along and waits for the answer: the room's code, or null for a no. */
    internal suspend fun ask(context: Context, device: BluetoothDevice): String? = visit(context, device) { visit ->
        visit.write(Together.displayName())
        withTimeoutOrNull(ANSWER_WINDOW_MS + KEEP_ANSWER_MS) {
            var code: String?
            do { delay(READ_EVERY_MS); code = visit.read()?.code } while (code == null)
            code
        }?.takeIf(String::isNotBlank)
    }

    @SuppressLint("MissingPermission")
    private suspend fun <T> visit(context: Context, device: BluetoothDevice, block: suspend (Visit) -> T?): T? {
        val visit = Visit()
        var gatt: BluetoothGatt? = null
        return try {
            gatt = device.connectGatt(context.applicationContext, false, visit, BluetoothDevice.TRANSPORT_LE) ?: return null
            withTimeoutOrNull(VISIT_TIMEOUT_MS) { visit.ready.await() } ?: return null
            block(visit)
        } catch (failure: IOException) {
            Log.i(TAG, "visit ended: ${failure.message}"); null
        } catch (refused: SecurityException) { null } finally {
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
        }
    }

    /** One connection; Bluetooth takes one request at a time, so each waits for its answer. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // The newer calls need Android 13, and there call these.
    private class Visit : BluetoothGattCallback() {
        val ready = CompletableDeferred<BluetoothGatt>()
        @Volatile private var pending: CompletableDeferred<ByteArray?>? = null
        @Volatile private var lost = false

        private fun lose(why: String) {
            lost = true
            ready.completeExceptionally(IOException(why))
            pending?.completeExceptionally(IOException(why))
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) lose("connection $status")
            // Room for a whole name in one write.
            else if (newState == BluetoothProfile.STATE_CONNECTED && !gatt.requestMtu(247)) gatt.discoverServices()
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) { if (!ready.isCompleted) gatt.discoverServices() }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (card(gatt) != null) ready.complete(gatt) else lose("not Melo")
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            pending?.complete(characteristic.value.takeIf { status == BluetoothGatt.GATT_SUCCESS })
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) pending?.complete(null) else pending?.completeExceptionally(IOException("write $status"))
        }

        private fun card(gatt: BluetoothGatt) = gatt.getService(NearbyRooms.SERVICE.uuid)?.getCharacteristic(CARD)

        suspend fun read(): NearbyCard? = NearbyCard.decode(request { gatt, card -> gatt.readCharacteristic(card) })

        suspend fun write(text: String) { request { gatt, card -> card.value = text.toByteArray(); gatt.writeCharacteristic(card) } }

        private suspend fun request(start: (BluetoothGatt, BluetoothGattCharacteristic) -> Boolean): ByteArray? {
            val gatt = ready.await()
            val answer = CompletableDeferred<ByteArray?>()
            pending = answer
            if (lost || !start(gatt, card(gatt) ?: throw IOException("not Melo"))) throw IOException("request refused")
            var value: ByteArray? = null
            withTimeoutOrNull(VISIT_TIMEOUT_MS) { value = answer.await(); true } ?: throw IOException("no answer")
            return value
        }
    }
}

/** The notification's two buttons. */
class NearbyAskReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = NearbyDoor.answer(intent.getBooleanExtra(YES, false))
    companion object { const val YES = "yes" }
}
