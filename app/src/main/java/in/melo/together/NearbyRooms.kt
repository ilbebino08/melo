/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.security.MessageDigest

/** When this phone shows itself to the phones around it. */
enum class NearbyVisibility { NEVER, IN_ROOM, WHILE_PLAYING }

/** Whether someone close by who asks to listen along waits for the owner's yes. */
enum class NearbyLetIn { ASK, IN_CAR, ALWAYS;
    fun withoutAsking(inCar: Boolean): Boolean = this == ALWAYS || (this == IN_CAR && inCar)
}

/** Someone close by who asks to listen along; [address] is theirs for this visit only. */
data class NearbyAsk(val address: String, val name: String)

/** What a search hears: rooms by their code, and people who play music and can be asked. */
data class NearbyFound(val codes: Set<String> = emptySet(), val people: Set<BluetoothDevice> = emptySet())

/**
 * Finds rooms and people on phones close by. A phone that hosts a room is a Bluetooth LE beacon that
 * carries the room's code. One that only plays music says just that: whoever wants to join connects
 * and asks ([NearbyDoor]), and a room is made on the Together server once its owner says yes. The
 * server holds few rooms, so one is never made only because music plays.
 */
object NearbyRooms {
    private const val TAG = "MeloNearby"
    private const val PREFS = "melo_nearby"
    private const val KEY_VISIBILITY = "visibility"
    private const val KEY_LET_IN = "let_in"
    private const val KEY_OPENED = "opened_room"
    /** A room opened for a visitor closes once its owner has been alone in it this long. */
    private const val ALONE_MS = 60_000L
    internal val SERVICE = ParcelUuid.fromString("6d656c6f-746f-6765-7468-65726a616d31")
    /** A phone not heard for this long has left, or closed its room. */
    private const val LOST_AFTER_MS = 8_000L
    private const val SWEEP_MS = 2_000L
    /** Anyone can send beacons: only this many are looked up. */
    private const val MAX_FOUND = 8

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var app: Context? = null
    private val mutableVisibility = MutableStateFlow<NearbyVisibility?>(null)
    /** The owner's choice; null until it is asked. */
    val visibility: StateFlow<NearbyVisibility?> = mutableVisibility.asStateFlow()
    private val mutableLetIn = MutableStateFlow(NearbyLetIn.ASK)
    val letIn: StateFlow<NearbyLetIn> = mutableLetIn.asStateFlow()
    /** Told by the playback service: Android Auto shows Melo, or the phone is on a marked car's Bluetooth. */
    @Volatile internal var inCar = false
    private val mutableVisible = MutableStateFlow(false)
    /** Whether the phones around can see this one right now. */
    val visible: StateFlow<Boolean> = mutableVisible.asStateFlow()

    private var advertiser: BluetoothLeAdvertiser? = null
    private var callback: AdvertiseCallback? = null
    private var said: ByteArray? = null

    /** What this phone plays, for a visitor who connects; null while nothing plays. */
    internal var playing: Pair<String, String>? = null
        private set

    val beaconPermissions: Array<String> get() =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()
    /**
     * What a choice asks for. Searching is in Android's same "nearby devices" question from 12 on; before
     * that it needs location, asked only by the search button. One who can be asked while Melo is away
     * from the screen needs the notification too.
     */
    fun permissionsFor(choice: NearbyVisibility): Array<String> = when {
        choice == NearbyVisibility.NEVER || Build.VERSION.SDK_INT < 31 -> emptyArray()
        choice == NearbyVisibility.WHILE_PLAYING && Build.VERSION.SDK_INT >= 33 -> beaconPermissions + scanPermissions + Manifest.permission.POST_NOTIFICATIONS
        else -> beaconPermissions + scanPermissions
    }
    /** Rooms by code and people by name already offered since Melo started: each is offered once. */
    internal val offered = mutableSetOf<String>()
    val scanPermissions: Array<String> get() =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun allowed(context: Context, permissions: Array<String>): Boolean =
        permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    fun supported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) && adapter(context) != null

    fun bluetoothOn(context: Context): Boolean = adapter(context)?.isEnabled == true

    /** Up to Android 11 a Bluetooth search finds nothing while location is off. */
    fun locationMissing(context: Context): Boolean = Build.VERSION.SDK_INT < 31 &&
        context.getSystemService(LocationManager::class.java)?.let(LocationManagerCompat::isLocationEnabled) == false

    private fun adapter(context: Context): BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    fun init(context: Context) {
        if (app != null) return
        val owner = context.applicationContext
        app = owner
        val prefs = owner.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        mutableVisibility.value = prefs.getString(KEY_VISIBILITY, null)?.let { kept -> NearbyVisibility.entries.firstOrNull { it.name == kept } }
        mutableLetIn.value = prefs.getString(KEY_LET_IN, null)?.let { kept -> NearbyLetIn.entries.firstOrNull { it.name == kept } } ?: NearbyLetIn.ASK
        // Turning Bluetooth off drops the beacon without a word, and turning it on does not bring it back.
        ContextCompat.registerReceiver(owner, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { refresh() }
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        scope.launch { Together.state.map { Triple(it.code, it.server, it.isHost) }.distinctUntilChanged().collect { refresh() } }
        scope.launch {
            Together.state.map { it.isHost && it.connection == Together.Connection.LIVE && it.members.size <= 1 && it.code == prefs.getString(KEY_OPENED, null) }
                .distinctUntilChanged().collectLatest { alone -> if (alone) { delay(ALONE_MS); Together.end() } }
        }
    }

    fun setVisibility(choice: NearbyVisibility) {
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit { putString(KEY_VISIBILITY, choice.name) }
        mutableVisibility.value = choice
        refresh()
    }

    /** Remembers a room made for a visitor rather than by its owner: nobody else will think of closing it. */
    internal fun openedFor(code: String) {
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit { putString(KEY_OPENED, code) }
    }

    fun setLetIn(choice: NearbyLetIn) {
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit { putString(KEY_LET_IN, choice.name) }
        mutableLetIn.value = choice
    }

    /** Told by the playback service: the song's title and artist while it plays, null once it stops. */
    fun onPlayback(song: Pair<String, String>?) {
        if (song == playing) return
        playing = song
        refresh()
    }

    /** Puts the beacon and the door in the state the choice, the room and the player ask for. */
    @SuppressLint("MissingPermission") // Checked by [allowed]; a permission taken back is caught.
    fun refresh() {
        val context = app ?: return
        val choice = mutableVisibility.value ?: return
        val room = Together.state.value
        val ready = choice != NearbyVisibility.NEVER && allowed(context, beaconPermissions) && bluetoothOn(context)
        val atTheDoor = ready && choice == NearbyVisibility.WHILE_PLAYING && !room.inRoom && playing != null
        NearbyDoor.keepOpen(context, atTheDoor || (ready && NearbyDoor.busy))
        val say = when {
            !ready -> null
            room.isHost -> NearbyBeacon.room(room.code.orEmpty(), room.server.orEmpty())
            atTheDoor -> NearbyBeacon.person(Together.server())
            else -> null
        }
        if (say.contentEquals(said)) return
        callback?.let { old -> runCatching { advertiser?.stopAdvertising(old) } }
        advertiser = null; callback = null; said = null
        mutableVisible.value = false
        if (say == null) return
        val radio = adapter(context)?.bluetoothLeAdvertiser ?: return
        val told = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) { val mine = this; scope.launch { if (callback === mine) mutableVisible.value = true } }
            override fun onStartFailure(errorCode: Int) { Log.w(TAG, "beacon refused: $errorCode") }
        }
        runCatching {
            radio.startAdvertising(
                AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).setConnectable(!room.isHost).build(),
                AdvertiseData.Builder().addServiceData(SERVICE, say).build(),
                told,
            )
        }.onSuccess { advertiser = radio; callback = told; said = say }
            .onFailure { Log.w(TAG, "beacon not started: ${it.javaClass.simpleName}") }
    }

    /** The rooms and people around, on this device's server. Searches while it is collected. */
    @SuppressLint("MissingPermission")
    fun search(context: Context, mode: Int = ScanSettings.SCAN_MODE_LOW_LATENCY): Flow<NearbyFound> = callbackFlow {
        /** By room code, or by the device of someone who only plays. */
        val heard = LinkedHashMap<Any, Long>()
        val scanner = adapter(context)?.takeIf { it.isEnabled }?.bluetoothLeScanner
        fun publish() { trySend(NearbyFound(heard.keys.filterIsInstance<String>().toSet(), heard.keys.filterIsInstance<BluetoothDevice>().toSet())) }
        // Results come on the main thread, as does the sweep below.
        val found = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val data = result.scanRecord?.getServiceData(SERVICE)
                val who: Any = NearbyBeacon.roomCode(data, Together.server())
                    ?: result.device.takeIf { NearbyBeacon.isPerson(data, Together.server()) } ?: return
                if (who !in heard && heard.size >= MAX_FOUND) return
                heard[who] = SystemClock.elapsedRealtime()
                publish()
            }

            override fun onScanFailed(errorCode: Int) { Log.w(TAG, "search refused: $errorCode"); close() }
        }
        runCatching {
            scanner?.startScan(
                listOf(NearbyBeacon.ROOM, NearbyBeacon.PERSON).map { ScanFilter.Builder().setServiceData(SERVICE, byteArrayOf(it), byteArrayOf(-1)).build() },
                ScanSettings.Builder().setScanMode(mode).build(),
                found,
            )
        }.onFailure { Log.w(TAG, "search not started: ${it.javaClass.simpleName}") }
        val sweep = scope.launch {
            while (true) {
                delay(SWEEP_MS)
                val oldest = SystemClock.elapsedRealtime() - LOST_AFTER_MS
                if (heard.values.removeAll { it < oldest }) publish()
            }
        }
        awaitClose { sweep.cancel(); runCatching { scanner?.stopScan(found) } }
    }.distinctUntilChanged()
}

/** What a beacon says: its kind, two bytes that tell the Together server apart, and a room's code. */
internal object NearbyBeacon {
    const val ROOM: Byte = 1
    const val PERSON: Byte = 2
    private const val TAG_SIZE = 2

    fun room(code: String, server: String): ByteArray? =
        if (validCode(code)) byteArrayOf(ROOM) + serverTag(server) + code.toByteArray(Charsets.US_ASCII) else null

    fun person(server: String): ByteArray = byteArrayOf(PERSON) + serverTag(server)

    /** The room's code, or null when it is not a room's beacon or its room is on another server. */
    fun roomCode(data: ByteArray?, server: String): String? {
        if (data == null || data.size != 1 + TAG_SIZE + TogetherInvite.CODE_LENGTH || data[0] != ROOM) return null
        if (!data.copyOfRange(1, 1 + TAG_SIZE).contentEquals(serverTag(server))) return null
        return String(data, 1 + TAG_SIZE, TogetherInvite.CODE_LENGTH, Charsets.US_ASCII).takeIf(::validCode)
    }

    fun isPerson(data: ByteArray?, server: String): Boolean = data.contentEquals(person(server))

    private fun validCode(code: String) = code.length == TogetherInvite.CODE_LENGTH && code.all { it in 'A'..'Z' || it in '0'..'9' }

    private fun serverTag(server: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(server.trimEnd('/').lowercase().toByteArray()).copyOf(TAG_SIZE)
}
