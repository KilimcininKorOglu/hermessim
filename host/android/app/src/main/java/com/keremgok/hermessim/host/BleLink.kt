// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * BLE peripheral side of the control channel (protocol/v2/SPEC.md "Bluetooth LE service"). The values of each
 * direction are one byte stream of frames: what a peer writes is handed on as it comes ([onBytes]), and what goes to
 * a peer is pulled from its channel ([next]) one notification at a time. Lessons from the M1 spike: restart
 * advertising after a real disconnect; verify DISCONNECTED against the stack (a short duplicate connection produced a
 * false one); persist CCCD state for bonded clients; one notification in flight per device (Android drops the rest).
 */
@SuppressLint("MissingPermission") // runtime permissions are granted by the Magisk module (headless host)
class BleLink(
    private val ctx: Context,
    /** The bytes a peer wrote, in order. Binder threads. */
    private val onBytes: (BluetoothDevice, ByteArray) -> Unit,
    private val onLink: (BluetoothDevice, Boolean) -> Unit,
    /** The next bytes for a peer, at most the given count; empty when it has nothing to send. Main thread. */
    private val next: (BluetoothDevice, Int) -> ByteArray,
    private val pairable: () -> Boolean = { false },
) {
    companion object {
        /** adb debug (AUDIO_LEAN --ez slow true): calls stay on the idle connection interval, to measure a slow link. */
        @Volatile var slowForced = false

        /** The link's connection interval as Android last reported it (ms; 0 = not yet). */
        @Volatile var lastIntervalMs = 0.0

        /** The interval the last call ran on: read as the call ends, before the idle rate is asked back (call audio check). */
        @Volatile var callIntervalMs = 0.0

        /** What asking for a call's fast rate came to ([LinkPriority.fastAsk]; empty: no phone was subscribed). */
        @Volatile var fastAsk = ""

        /** Advertised instead of [SERVICE] while the host shows a pairing code; a phone's Add host sheet looks for it only. */
        val PAIR_SERVICE: UUID = UUID.fromString("7d5f00f0-3c1a-4b6e-9e42-5a1c0de51a00")
        private const val TAG = "HermesSimHost"
        val SERVICE: UUID = UUID.fromString("7d5f0001-3c1a-4b6e-9e42-5a1c0de51a00")
        val DOWN: UUID = UUID.fromString("7d5f0002-3c1a-4b6e-9e42-5a1c0de51a00")
        val UP: UUID = UUID.fromString("7d5f0003-3c1a-4b6e-9e42-5a1c0de51a00")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** A service that only exists to change the table ([tellServicesChanged]); nothing reads it. */
        val CHANGED: UUID = UUID.fromString("7d5f00fe-3c1a-4b6e-9e42-5a1c0de51a00")

        /** ATT caps an attribute value at 512 bytes, whatever the MTU. */
        private const val MAX_VALUE = 512

        /** Advertising data naming one service and nothing else. */
        fun advertised(uuid: UUID): AdvertiseData = AdvertiseData.Builder().addServiceUuid(ParcelUuid(uuid)).build()

        /**
         * The packet of a host waiting for its first phone: the HermesSIM marker and the host's name. An iPhone's
         * Add host sheet reads only this packet, and a 128-bit service UUID left no room for the name in it.
         */
        fun pairAdvertised(withName: Boolean): AdvertiseData =
            AdvertiseData
                .Builder()
                .addManufacturerData(PairAdvert.COMPANY_ID, PairAdvert.MARKER)
                .setIncludeDeviceName(withName)
                .build()
    }

    private val main = Handler(Looper.getMainLooper())
    private val bt = ctx.getSystemService(BluetoothManager::class.java)
    private val prefs = ctx.getSharedPreferences("ble", Context.MODE_PRIVATE)
    private var gatt: BluetoothGattServer? = null
    private lateinit var tx: BluetoothGattCharacteristic
    private val mtu = ConcurrentHashMap<String, Int>()

    /** Main thread: the value in the air per link, and the one a failed notify left to send again. */
    private val inFlight = HashSet<String>()
    private val held = HashMap<String, ByteArray>()
    private val notifyFails = HashMap<String, Int>()

    /** Links Android told us came up and not yet that they ended. */
    private val up = ConcurrentHashMap<String, BluetoothDevice>()

    /** The L2CAP channel of call audio (AudioBridge): the Welcome carries it. */
    @Volatile var audioPsm = 0

    /**
     * A host without Bluetooth is unreachable near its iPhone, so it doesn't stay off: switched off by someone,
     * airplane mode or an OEM power saver, it comes back on after 10 s (as root; at most every 30 s). Our own reset
     * turns it back on within 2 s, so this only acts when nobody else will (audit, 19 Oct).
     */
    private var lastRadioKick = 0L

    private fun radioBack() {
        main.removeCallbacks(radioCheck)
        main.postDelayed(radioCheck, 10_000)
    }

    private val radioCheck: Runnable =
        Runnable {
            if (bt.adapter?.isEnabled == true) return@Runnable
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastRadioKick < 30_000) {
                radioBack()
                return@Runnable
            }
            lastRadioKick = now
            Log.i(TAG, "Bluetooth is off: switching it back on")
            Root.background("svc bluetooth enable")
            radioBack() // checks again; the 30 s limit paces it
        }

    /**
     * Android 12+: without its Bluetooth permissions every GATT call throws. The module grants them at boot, but
     * HermesSIM's data cleared in Settings resets them: the service crashed at start, Android gave up after two
     * crashes, and the module's watchdog saw the process alive (its other parts), so the host stayed dead until
     * someone opened its screen (J7 Prime, 5 Nov 2026). Now the GATT service waits for them; self-repair grants them.
     */
    fun allowed(): Boolean =
        android.os.Build.VERSION.SDK_INT < 31 ||
            Onboarding.missing(ctx, listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)).isEmpty()

    private var waitingPermission = false
    private val permissionCheck: Runnable = Runnable { if (gatt == null) start() }

    /** GATT service + advertising; with the radio off (left off, or mid-toggle) STATE_ON calls this again. */
    fun start() {
        if (!radioWatch) {
            radioWatch = true
            ctx.registerReceiver(radioReceiver, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
            ctx.registerReceiver(nameReceiver, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED))
        }
        if (!allowed()) {
            if (!waitingPermission) {
                waitingPermission = true
                Log.w(TAG, "no Bluetooth permission: GATT service waits for self-repair")
            }
            Onboarding.selfHeal(ctx) // grants it as root now (then on its own back-off)
            main.removeCallbacks(permissionCheck)
            main.postDelayed(permissionCheck, 5_000)
            return
        }
        if (waitingPermission) {
            waitingPermission = false
            Log.i(TAG, "Bluetooth permission back: starting the GATT service")
        }
        if (bt.adapter?.isEnabled != true) {
            Log.w(TAG, "Bluetooth is off: GATT service waits for it")
            radioBack()
            return
        }
        val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        tx =
            BluetoothGattCharacteristic(
                DOWN,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED,
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD,
                        BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED,
                    ),
                )
            }
        service.addCharacteristic(tx)
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                UP,
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED,
            ),
        )
        val server =
            bt.openGattServer(ctx, callback) ?: run {
                Log.w(TAG, "GATT server unavailable (radio turning off?)")
                return
            }
        server.addService(service)
        gatt = server
        advertise()
    }

    /**
     * Bluetooth switched off and on (our own link reset after a restart, the user, the stack): Android drops our GATT
     * service and advertising with the radio, and nothing brought them back, so the host stayed deaf until the app
     * restarted (19 Oct). Rebuild on STATE_ON; per-link state is stale after STATE_OFF.
     */
    @Volatile private var radioWatch = false
    private val radioReceiver =
        object : android.content.BroadcastReceiver() {
            override fun onReceive(
                c: android.content.Context,
                i: android.content.Intent,
            ) {
                when (i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)) {
                    android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF -> {
                        main.post {
                            Log.i(TAG, "Bluetooth turning off: GATT server down")
                            PairWatch.bluetoothWentDown()
                            runCatching { gatt?.close() }
                            gatt = null
                            serviceHandle = 0
                            // Every link ends with the radio, and with the server closed nobody tells us: the phone stayed
                            // "served" here, so when it came back silent the host took none of a silent link's steps.
                            val ended = up.values.toList()
                            up.clear()
                            ended.forEach { runCatching { onLink(it, false) } }
                            advSet = null
                            registered = false
                            starting = false
                            replacing = false
                            enableTries = 0
                            failures = 0
                            advDisabled =
                                false // the radio drops it
                            advStatus = null
                            resetPace()
                            held.clear()
                            inFlight.clear()
                            mtu.clear()
                            notifyFails.clear()
                            dropClients()
                        }
                    }

                    android.bluetooth.BluetoothAdapter.STATE_OFF -> {
                        radioBack()
                    }

                    android.bluetooth.BluetoothAdapter.STATE_ON -> {
                        main.post {
                            if (gatt != null) return@post
                            Log.i(TAG, "Bluetooth on again: rebuilding the GATT service and advertising")
                            start()
                        }
                    }
                }
            }
        }

    /**
     * The phone's Bluetooth name changed (the host screen's Bluetooth name, or Android's settings): put the new name in
     * the running set's scan response, so phones adding the host see it without a restart. A name that did not fit
     * before may fit now, so it is tried again. Peers get the new name and the hotspot takes it ([HostName]).
     */
    private val nameReceiver =
        object : android.content.BroadcastReceiver() {
            override fun onReceive(
                c: android.content.Context,
                i: android.content.Intent,
            ) {
                main.post {
                    HostName.changed(ctx)
                    withName = true
                    val set = advSet ?: return@post
                    runCatching {
                        set.setAdvertisingData(adData())
                        set.setScanResponseData(scanResponse())
                    }.onSuccess { Log.i(TAG, "advertising: Bluetooth name changed (${nameBytes()} bytes)") }
                        .onFailure { Log.w(TAG, "advertising: new Bluetooth name not taken: $it") }
                }
            }
        }

    fun stop() {
        runCatching { bt.adapter.bluetoothLeAdvertiser.stopAdvertisingSet(advCallback) }
        advSet = null
        registered = false
        starting = false
        replacing = false
        resetPace()
        gatt?.close()
        gatt = null
    }

    /** Devices the stack reports connected that have subscribed to [DOWN] (now or in an earlier connection). */
    fun subscribers(): List<BluetoothDevice> {
        if (gatt == null) return emptyList() // no service (radio off, or no permission: the stack would throw)
        return bt.getConnectedDevices(BluetoothProfile.GATT).filter { it.address in subscribed() }
    }

    /** The peer's channel has bytes to send: they go out as soon as no notification to it is in the air. Any thread. */
    fun kick(device: BluetoothDevice) = Bg.onMain { pump(device) }

    fun disconnect(device: BluetoothDevice) {
        gatt?.cancelConnection(device)
    }

    /** Links that are already up (they outlive an app restart: the Bluetooth stack keeps the connection). */
    @SuppressLint("MissingPermission")
    fun connectedDevices(): List<BluetoothDevice> =
        runCatching {
            bt.getConnectedDevices(BluetoothProfile.GATT_SERVER)
        }.getOrDefault(emptyList())

    // ---- Connection interval ----
    // As the peripheral, Android can only ask for a link's interval through a GATT *client* on the same ACL link
    // (BluetoothGatt.requestConnectionPriority), opened when a peer subscribes. HIGH asks for ~11.25-15 ms during a
    // call (iOS grants within its own rules, 15 ms steps): a short interval cuts audio transit time and burstiness.
    // Otherwise LOW_POWER (~100-125 ms) keeps the peer's radio asleep most of the time (LinkPriority).
    private val clients = ConcurrentHashMap<String, BluetoothGatt>()

    @Volatile private var wantHigh = false

    /** Disconnects ignored because the stack still listed the link: looked at again when our client role goes. */
    private val ignoredDown: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * A call is up: the link's signal is read every 5 s ([LinkSignal]). Outside a call the owner's minute tick asks
     * for the look ([IdleSignal]): a timer of this thread stands still while the host sleeps. The answer comes to the
     * client role.
     */
    @Volatile private var calling = false

    private val signalLook =
        object : Runnable {
            override fun run() {
                lookAtSignal()
                if (calling) main.postDelayed(this, 5_000)
            }
        }

    /** Asks every link for its signal once. */
    fun lookAtSignal() {
        for (g in clients.values) runCatching { g.readRemoteRssi() }
    }

    /** The next signal look in [ms], and from there every 5 s while a call is up. */
    private fun lookAtSignalIn(ms: Long) {
        main.removeCallbacks(signalLook)
        main.postDelayed(signalLook, ms)
    }

    fun setCallPriority(asked: Boolean) {
        val high = asked && !slowForced
        if (calling != asked) {
            calling = asked
            lookAtSignalIn(1_000)
        }
        if (wantHigh == high) return
        if (!high) callIntervalMs = lastIntervalMs // the call's own rate: the idle one is asked back right below
        wantHigh = high
        for (d in subscribers()) {
            applyPriority(d)
            // A call starts: its numbers say what the link runs on
            if (high) runCatching { gatt?.readPhy(d) }
        }
    }

    /**
     * Ask the link for the host's radio mode ([LinkRadio.mask]). A change comes to onPhyUpdate; not every stack passes
     * that on, and no change means no word at all, so the mode is read once the exchange has had its time.
     */
    private fun askPhy(
        d: BluetoothDevice,
        why: String,
    ) {
        val m = LinkRadio.mask
        LinkRadio.asked(m, why)
        runCatching { gatt?.setPreferredPhy(d, m, m, BluetoothDevice.PHY_OPTION_NO_PREFERRED) }
            .onFailure { Log.w(TAG, "BLE radio mode: asking failed: $it") }
        main.postDelayed({ runCatching { gatt?.readPhy(d) } }, 2_000)
    }

    private fun priorityFor(d: BluetoothDevice): Int = LinkPriority.of(wantHigh)

    private fun applyPriority(d: BluetoothDevice) {
        val existing = clients[d.address]
        if (existing != null && askKept(existing, priorityFor(d))) {
            if (wantHigh) fastAsk = LinkPriority.fastAsk(hadRole = true, accepted = true, madeRole = true)
            return
        }
        if (existing != null) {
            // Refused: Android only says no when this client role is gone on its side. Bluetooth restarted since it
            // was made (the host's own reset of a silent link, the user, the stack) and no disconnect ever reached it,
            // so it sat here and every later call ran on the idle rate: 45 ms with a Galaxy S23 Ultra, a third of each
            // half-second's audio late on both sides (a Redmi Note 10 Pro, 28 Nov 2026). A new one takes its place.
            Log.w(TAG, "connection priority: the client role is dead (Bluetooth restarted since): a new one")
            clients.remove(d.address, existing)
        }
        val g = openClientRole(d)
        if (g != null) clients[d.address] = g else Log.w(TAG, "connection priority: no GATT client right now")
        if (wantHigh) fastAsk = LinkPriority.fastAsk(hadRole = existing != null, accepted = false, madeRole = g != null)
        existing?.let { runCatching { it.close() } } // closed once the new one stands
    }

    /** Asks a kept client role for [prio]; false when Android refuses it. */
    private fun askKept(
        role: BluetoothGatt,
        prio: Int,
    ): Boolean {
        val ok = runCatching { role.requestConnectionPriority(prio) }.getOrDefault(false)
        Log.i(TAG, "connection priority ${LinkPriority.name(prio)} -> $ok")
        return ok
    }

    /** Bluetooth goes off: every client role dies with the stack and is told nothing, so none may be kept for the next link. */
    private fun dropClients() {
        val gone = clients.values.toList()
        clients.clear()
        gone.forEach { runCatching { it.close() } }
        if (gone.isNotEmpty()) Log.i(TAG, "Bluetooth turning off: ${gone.size} client role(s) dropped")
    }

    /**
     * First use: attach a client role to the existing link; request priority once connected. Null while the Bluetooth
     * service restarts (a call ringing then crashed the host: audit, 19 Oct).
     */
    private fun openClientRole(d: BluetoothDevice): BluetoothGatt? =
        runCatching { d.connectGatt(ctx, false, clientRoleCallback(d), BluetoothDevice.TRANSPORT_LE) }.getOrNull()

    private fun clientRoleCallback(d: BluetoothDevice) =
        object : android.bluetooth.BluetoothGattCallback() {
            override fun onConnectionStateChange(
                g: BluetoothGatt,
                status: Int,
                newState: Int,
            ) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    val p = priorityFor(d)
                    Log.i(TAG, "client role up; connection priority ${LinkPriority.name(p)} -> ${g.requestConnectionPriority(p)}")
                    askLongPackets(g)
                    lookAtSignalIn(500) // a link at the edge of range ends within seconds: look before it does
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    clients.remove(d.address, g)
                    g.close()
                    // Our own client role was what kept the link listed: the iPhone's disconnect was real. Ignored, it left
                    // the host serving a dead link, advertising off and the iPhone in the room unserved (5 times, 20-24
                    // Oct 2026, after calls)
                    if (ignoredDown.remove(d.address) && bt.getConnectedDevices(BluetoothProfile.GATT).none { it.address == d.address }) {
                        Log.i(TAG, "BLE ${d.address}: down after all (our client role was holding the link)")
                        linkDown(d)
                    }
                }
            }

            // Hidden in the SDK stubs but invoked by the framework (same signature = override at runtime).
            @Suppress("unused")
            fun onConnectionUpdated(
                g: BluetoothGatt,
                interval: Int,
                latency: Int,
                timeout: Int,
                status: Int,
            ) {
                Log.i(
                    TAG,
                    "BLE connection updated: interval ${interval * 1.25} ms, latency $latency, timeout ${timeout * 10} ms, status $status",
                )
                if (status == BluetoothGatt.GATT_SUCCESS) lastIntervalMs = interval * 1.25
            }

            override fun onMtuChanged(
                g: BluetoothGatt,
                m: Int,
                status: Int,
            ) {
                Log.i(TAG, "client role: MTU $m (status $status): this phone's Bluetooth has asked its chip for long radio packets")
            }

            override fun onReadRemoteRssi(
                g: BluetoothGatt,
                rssi: Int,
                status: Int,
            ) {
                if (status != BluetoothGatt.GATT_SUCCESS) return
                val inCall = calling
                val idle = IdleSignal.seen(rssi, android.os.SystemClock.elapsedRealtime(), inCall)
                (if (inCall) LinkSignal.seen(rssi) else idle)?.let { Log.i(TAG, it) }
            }
        }

    /**
     * Long radio packets for the link, asked through the one door an app has: an MTU request on its client role.
     *
     * A Bluetooth LE link starts with 27-byte radio packets, and a frame of call audio with its headers is 30 to 45:
     * two packets each. The length grows only when a chip is told to, and Android's Bluetooth tells it at one moment,
     * when an MTU exchange ends: on Android 14 and later with the MTU an app asked for, 27 bytes when none did. Most
     * chips lengthen their packets anyway at the other side's request; MediaTek's stay at what their own host last told
     * them. So this app asks the largest MTU once per client role; the stack then asks the chip for up to 251 bytes.
     * On a link that has long packets already nothing changes.
     */
    private fun askLongPackets(g: BluetoothGatt) {
        val ok = runCatching { g.requestMtu(517) }.getOrDefault(false)
        if (!ok) Log.w(TAG, "client role: the MTU request for long radio packets was refused")
    }

    /**
     * Main thread: one value to [device] when none is in the air. The value is as long as the link takes (ATT caps it
     * at 512 bytes: a 514-byte value at MTU 517 reached iOS 2 bytes short, 18 Oct), so small frames share it.
     */
    private fun pump(device: BluetoothDevice) {
        val address = device.address
        if (address in inFlight || address !in subscribed()) return
        val value = held.remove(address) ?: next(device, minOf((mtu[address] ?: 23) - 3, MAX_VALUE))
        if (value.isEmpty()) return
        val rc = notify(device, value)
        if (rc == BluetoothStatusCodes.SUCCESS) {
            inFlight.add(address)
            notifyFails.remove(address)
            return
        }
        notifyFailed(device, value, rc)
    }

    /** The link did not take [value]: try the same bytes again in 50 ms, and give the link up after about 5 s of that. */
    private fun notifyFailed(
        device: BluetoothDevice,
        value: ByteArray,
        rc: Int?,
    ) {
        val address = device.address
        val n = (notifyFails[address] ?: 0) + 1
        if (n > 100) { // ~5 s: the link is gone; the peer resumes its session on the next one
            Log.w(TAG, "notify to $address keeps failing (rc=$rc): giving the link up")
            notifyFails.remove(address)
            gatt?.cancelConnection(device)
            return
        }
        if (n == 1 || n % 20 == 0) Log.w(TAG, "notify to $address rc=$rc, retrying (#$n)")
        notifyFails[address] = n
        held[address] = value // the stream has no gaps: the same bytes go again
        main.postDelayed({ pump(device) }, 50)
    }

    /** notifyCharacteristicChanged(device, char, confirm, value) is API 33; Android 11-12 set the value first. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun notify(
        device: BluetoothDevice,
        chunk: ByteArray,
    ): Int? {
        val g = gatt ?: return null
        if (android.os.Build.VERSION.SDK_INT >= 33) return g.notifyCharacteristicChanged(device, tx, false, chunk)
        tx.value = chunk
        return if (g.notifyCharacteristicChanged(device, tx, false)) BluetoothStatusCodes.SUCCESS else -1
    }

    private fun subscribed(): Set<String> = prefs.getStringSet("cccd", emptySet()) ?: emptySet()

    private fun setSubscribed(
        address: String,
        on: Boolean,
    ) {
        val s = subscribed().toMutableSet()
        if (on) s.add(address) else s.remove(address)
        prefs.edit().putStringSet("cccd", s).apply()
    }

    /** A link came or went: nothing of the one before is sent on. The peer's channel starts its own link apart ([onLink]). */
    private fun resetStream(address: String) {
        if (bt.getConnectedDevices(BluetoothProfile.GATT).none { it.address == address }) mtu.remove(address)
        main.post {
            held.remove(address)
            inFlight.remove(address)
            notifyFails.remove(address)
        }
    }

    private fun linkDown(d: BluetoothDevice) {
        up.remove(d.address)
        phoneDownAt = android.os.SystemClock.elapsedRealtime()
        IdleSignal.atEnd(phoneDownAt).takeIf { it.isNotEmpty() }?.let { Log.i(TAG, "link down: $it") }
        resetStream(d.address)
        onLink(d, false)
        restartAdvertising()
    }

    /** Our GATT service is registered: notifications can reach clients from now on. */
    var onServiceReady: (() -> Unit)? = null

    /** A link came up (before it subscribes or says anything). Main thread. */
    var onConnected: ((BluetoothDevice) -> Unit)? = null

    /**
     * Where our service sits in the phone's table of Bluetooth services (its first attribute handle; 0: not added yet).
     * Android gives a service the next free place each time it is added: after a Bluetooth restart or a restart of this
     * app that can be another place than before. A phone that paired keeps a copy of the table and writes by place.
     */
    @Volatile var serviceHandle = 0
        private set

    /** [serviceHandle] when the paired phone last said Hello over Bluetooth (0: never). */
    var handleAtHello: Int
        get() = prefs.getInt("handle_at_hello", 0)
        set(v) {
            if (v != handleAtHello) prefs.edit().putInt("handle_at_hello", v).apply()
        }

    /**
     * Tell every connected phone that our table of services changed, so it reads the table again instead of using its
     * copy. Android sends Bluetooth's "Service Changed" to connected phones whenever a service is added or removed, so
     * a service of no other use is added, or taken away if an earlier telling left it there. Ours keeps its place.
     * A phone that writes from a copy made before a Bluetooth restart writes to places that are no longer ours, and its
     * Hello never reaches this app (the iPhone logs "Writing is not permitted").
     */
    fun tellServicesChanged(): Boolean {
        val g = gatt ?: return false
        return runCatching {
            val there = g.getService(CHANGED)
            if (there != null) {
                g.removeService(there)
            } else {
                g.addService(
                    BluetoothGattService(CHANGED, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                        addCharacteristic(
                            BluetoothGattCharacteristic(
                                CHANGED,
                                BluetoothGattCharacteristic.PROPERTY_READ,
                                BluetoothGattCharacteristic.PERMISSION_READ,
                            ),
                        )
                    },
                )
            }
        }.onFailure { Log.w(TAG, "telling phones the services changed failed: $it") }.getOrDefault(false)
    }

    private val callback =
        object : BluetoothGattServerCallback() {
            override fun onServiceAdded(
                status: Int,
                service: BluetoothGattService,
            ) {
                if (service.uuid == CHANGED) return // [tellServicesChanged]: not ours to announce
                val ok = status == BluetoothGatt.GATT_SUCCESS
                if (ok && service.uuid == SERVICE) serviceHandle = service.instanceId
                val place = if (ok && service.uuid == SERVICE) SilentLinkCore.placeNote(service.instanceId, handleAtHello) else ""
                Log.i(TAG, "GATT service ${service.uuid} added status=$status$place")
                if (!ok) return
                main.post { onServiceReady?.invoke() }
            }

            override fun onConnectionStateChange(
                device: BluetoothDevice,
                status: Int,
                newState: Int,
            ) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.i(TAG, "BLE connected ${device.address} bond=${device.bondState}")
                    PairWatch.note(device.address, "control link up, bond ${PairWatch.bondName(device.bondState)}")
                    up[device.address] = device
                    ignoredDown.remove(device.address)
                    resetStream(device.address)
                    LinkRadio.linkUp()
                    askPhy(device, "connected")
                    main.post { onConnected?.invoke(device) }
                    return
                }
                // A false DISCONNECTED comes from a short duplicate connection while the real link stays up (M1 spike)
                val stillUp = bt.getConnectedDevices(BluetoothProfile.GATT).any { it.address == device.address }
                Log.i(TAG, "BLE disconnected ${device.address} status=$status (stack says ${if (stillUp) "STILL UP, ignored" else "down"})")
                PairWatch.note(
                    device.address,
                    "control link down (status $status${if (stillUp) ", Android says the phone is still connected" else ""})",
                )
                if (stillUp) {
                    ignoredDown.add(device.address)
                    return
                }
                ignoredDown.remove(device.address)
                linkDown(device)
            }

            // Hidden in the SDK stubs but invoked by the framework: the link's actual connection parameters.
            @Suppress("unused")
            fun onConnectionUpdated(
                device: BluetoothDevice,
                interval: Int,
                latency: Int,
                timeout: Int,
                status: Int,
            ) {
                Log.i(
                    TAG,
                    "BLE link ${device.address}: interval ${interval * 1.25} ms, latency $latency, timeout ${timeout * 10} ms (status $status)",
                )
                if (status == BluetoothGatt.GATT_SUCCESS) lastIntervalMs = interval * 1.25
            }

            // The link's radio mode, after a change and when read (askPhy, a call's start): a call's numbers say it
            override fun onPhyUpdate(
                device: BluetoothDevice,
                txPhy: Int,
                rxPhy: Int,
                status: Int,
            ) = LinkRadio.seen(txPhy, rxPhy, status, "changed")

            override fun onPhyRead(
                device: BluetoothDevice,
                txPhy: Int,
                rxPhy: Int,
                status: Int,
            ) = LinkRadio.seen(txPhy, rxPhy, status, "read")

            override fun onMtuChanged(
                device: BluetoothDevice,
                m: Int,
            ) {
                mtu[device.address] = m
                Log.i(TAG, "mtu ${device.address} = $m")
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                d: BluetoothGattDescriptor,
                prepared: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray,
            ) {
                if (d.uuid == CCCD) {
                    val on = value.isNotEmpty() && value[0].toInt() and 1 == 1
                    setSubscribed(device.address, on)
                    Log.i(TAG, "down notify=$on for ${device.address}")
                    if (on) {
                        resetStream(device.address)
                        onLink(device, true)
                        // Every link asks for its interval at the start: LOW_POWER when idle, HIGH when a call is already up
                        applyPriority(device)
                    }
                }
                if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                c: BluetoothGattCharacteristic,
            ) {
                gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, ByteArray(0))
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                c: BluetoothGattCharacteristic,
                prepared: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray,
            ) {
                if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                if (c.uuid == UP) onBytes(device, value)
            }

            override fun onNotificationSent(
                device: BluetoothDevice,
                status: Int,
            ) {
                if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "notification to ${device.address} status=$status")
                main.post {
                    inFlight.remove(device.address)
                    pump(device)
                }
            }
        }

    // ---------------------------------------------------------------- advertising

    // One advertising set for the host's life, enabled again after each disconnect. Android gives every new set a
    // new random address; before the iPhone bonds (no shared key to follow address changes), the host it picked in
    // Apple's accessory sheet then vanished at the first disconnect and the iPhone hung at "connecting" (19 Oct).
    //
    // A small state machine on the main thread: at most one start in flight; a set is replaced only after Android
    // confirms the old one stopped (or 2 s pass); each failure kind has its own answer, and none retries every 2 s
    // forever or leaves advertising off for good (audit, 19 Oct).
    @Volatile private var advSet: AdvertisingSet? = null
    private var registered = false // our callback is attached to a set (started, not yet stopped)
    private var starting = false
    private var replacing = false
    private var enableTries = 0
    private var failures = 0
    private var withName = true // the name in the scan response, unless it doesn't fit
    private var advDisabled = false // the controller can't advertise as we need: reported, not retried
    private val reportedAdv = HashSet<Int>()

    /** Android's last answer to our advertising: null before any (or while Bluetooth is off), ADVERTISE_SUCCESS, or the
     *  failure status. The setup screen shows this, the only real test: we run one advertising set, which every
     *  Bluetooth LE controller can do since Android 8; isMultipleAdvertisementSupported (several sets at once) said
     *  nothing about it and turned away older chips that work (1 Nov 2026). */
    @Volatile var advStatus: Int? = null
        private set

    private val advCallback =
        object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(
                set: AdvertisingSet?,
                txPower: Int,
                status: Int,
            ) {
                starting = false
                advStatus = status
                if (status ==
                    ADVERTISE_SUCCESS
                ) {
                    advSet = set
                    registered = true
                    failures = 0
                    enableTries = 0
                    Log.i(TAG, "advertising")
                    schedulePace()
                    return
                }
                failures++
                Log.w(TAG, "advertising failed $status (try $failures)")
                report(status)
                when (status) {
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> {
                        withName = false
                        retry(0)
                    }

                    // a long Bluetooth name
                    ADVERTISE_FAILED_ALREADY_STARTED -> {
                        replaceSet()
                    }

                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> {
                        advDisabled = true
                        Log.e(TAG, "this Bluetooth can't advertise as a host")
                    }

                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> {
                        retry(60_000)
                    }

                    // another app holds the only slot
                    else -> {
                        retry(minOf(60_000L, 2_000L shl minOf(failures, 5)))
                    }
                }
            }

            override fun onAdvertisingEnabled(
                set: AdvertisingSet?,
                enable: Boolean,
                status: Int,
            ) {
                if (!enable) {
                    pacing?.let { paceParams(set, it) }
                    return
                }
                if (status == ADVERTISE_SUCCESS) {
                    enableTries = 0
                    advStatus = status
                    Log.i(TAG, "advertising again (same address)")
                    return
                }
                // Right after a disconnect the controller can still refuse: the same set is retried a few times (its
                // address is what an unbonded iPhone knows), except for the status that never clears ([AdvertPace]).
                enableTries++
                if (status == AdvertPace.STILL_BUSY) {
                    // Expected at a link's end ([AdvertPace.enableAgainMs]): no warning, a new set advertises at once
                    Log.i(TAG, "advertising again: the set is still busy after the link's end ($status), a new set takes its place")
                } else {
                    Log.w(TAG, "advertising again failed $status (try $enableTries)")
                }
                AdvertPace.enableAgainMs(status, enableTries)?.let(::retry) ?: replaceSet()
            }

            override fun onAdvertisingParametersUpdated(
                set: AdvertisingSet?,
                txPower: Int,
                status: Int,
            ) {
                val target = pacing ?: return
                if (status != ADVERTISE_SUCCESS) Log.w(TAG, "advertising: interval not changed (status $status)")
                finishPace(if (status == ADVERTISE_SUCCESS) target else null)
            }

            override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
                if (advSet === set) advSet = null
                registered = false
                if (replacing) {
                    replacing = false
                    retry(300)
                }
            }
        }

    private fun retry(ms: Long) {
        main.postDelayed({ advertise() }, ms)
    }

    private fun report(status: Int) {
        if (reportedAdv.add(status)) {
            Diag.event(
                "advertising_failed",
                org.json
                    .JSONObject()
                    .put("what", "status $status")
                    .put("multi_adv", bt.adapter?.isMultipleAdvertisementSupported)
                    .put("name_bytes", nameBytes()),
                withLog = false,
            )
        }
    }

    @Suppress("MissingPermission")
    private fun nameBytes(): Int =
        runCatching {
            bt.adapter
                ?.name
                ?.toByteArray()
                ?.size ?: 0
        }.getOrDefault(0)

    /** While [pairable]: the HermesSIM marker and the name, which an iPhone's Add host sheet reads ([PairAdvert]).
     *  Otherwise [SERVICE] (the paired iPhone's search). The GATT service is [SERVICE] either way. */
    private fun adData(): AdvertiseData =
        if (pairable()) pairAdvertised(withName && PairAdvert.nameFits(bt.adapter?.name)) else advertised(SERVICE)

    /** While [pairable]: [PAIR_SERVICE], which an Android phone's Add host search looks for. Otherwise the phone's
     *  name when it fits (31 bytes - 2; Android 11/12 count the whole name, and refuse the set otherwise). */
    private fun scanResponse(): AdvertiseData =
        if (pairable()) {
            advertised(PAIR_SERVICE)
        } else {
            AdvertiseData.Builder().setIncludeDeviceName(withName && nameBytes() <= 29).build()
        }

    /** The pairable state changed: update the running set's data (same set, same address). */
    fun refreshAdvertising() =
        main.post {
            val set = advSet ?: return@post
            val p = pairable()
            runCatching {
                set.setAdvertisingData(adData())
                set.setScanResponseData(scanResponse())
            }.onSuccess { Log.i(TAG, "advertising: ${if (p) "ready to pair" else "paired"}") }
            if (p && slowAdv) setPace(false) else schedulePace()
        }

    /** Drop the set; a new one (new address) starts once Android confirms it stopped, or after 2 s without a word. */
    private fun replaceSet() {
        enableTries = 0
        val adv = bt.adapter?.bluetoothLeAdvertiser
        if (adv == null || !registered) {
            advSet = null
            registered = false
            retry(300)
            return
        }
        replacing = true
        if (runCatching { adv.stopAdvertisingSet(advCallback) }.isFailure) {
            replacing = false
            advSet = null
            registered = false
            retry(300)
            return
        }
        main.postDelayed({
            if (replacing) {
                replacing = false
                advSet = null
                registered = false
                Log.w(TAG, "advertising: no stop confirmation")
                advertise()
            }
        }, 2000)
    }

    private fun advertise() {
        if (gatt == null || advDisabled || starting || replacing || pacing != null) return
        val adv =
            bt.adapter?.bluetoothLeAdvertiser ?: run {
                Log.w(TAG, "no advertiser: Bluetooth is off")
                return
            }
        if (resumeSet()) return
        if (registered) {
            replaceSet()
            return
        } // a set we lost track of still holds our callback
        starting = true
        slowAdv = false
        runCatching { adv.startAdvertisingSet(params(false), adData(), scanResponse(), null, null, advCallback) }.onFailure { e ->
            starting = false
            Log.w(TAG, "advertising: $e")
            startFailed(e)
        }
    }

    /** True when the set we hold went on advertising (or moved back to the fast interval); a set that cannot is dropped. */
    private fun resumeSet(): Boolean {
        val set = advSet ?: return false
        if (slowAdv && !wantSlow()) {
            setPace(false)
            return true
        } // a phone came back: fast again (same set)
        if (runCatching { set.enableAdvertising(true, 0, 0) }.isSuccess) {
            schedulePace()
            return true
        }
        advSet = null
        return false
    }

    private fun startFailed(e: Throwable) {
        when {
            e.message?.contains("too big", ignoreCase = true) == true -> {
                withName = false
                retry(0)
            }

            e.message?.contains("already associated", ignoreCase = true) == true -> {
                registered = true
                replaceSet()
            }

            else -> {
                failures++
                retry(minOf(60_000L, 2_000L shl minOf(failures, 5)))
            }
        }
    }

    /** Connectable advertising stops once a central connects; enable it again after every real disconnect. */
    private fun restartAdvertising() = main.post { advertise() }

    // ---- Advertising pace (AdvertPace): the short interval while a phone may look for the host, the medium one once
    // no phone has been linked for 2 minutes. The set stays the same, so its address does too (an unbonded iPhone
    // knows the host by it).
    private var phoneDownAt = android.os.SystemClock.elapsedRealtime() // the host's start counts as a link's end
    private var slowAdv = false // the running set advertises at the medium interval
    private var pacing: Boolean? = null // a pace change in flight: the interval it goes to (true = medium)
    private val paceCheck = Runnable { if (!slowAdv && wantSlow()) setPace(true) }
    private val paceTimeout =
        Runnable {
            if (pacing !=
                null
            ) {
                Log.w(TAG, "advertising: interval change got no answer")
                finishPace(null)
            }
        }

    private fun params(slow: Boolean): AdvertisingSetParameters =
        AdvertisingSetParameters
            .Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(if (slow) AdvertisingSetParameters.INTERVAL_MEDIUM else AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()

    @SuppressLint("MissingPermission")
    private fun phoneConnected(): Boolean =
        runCatching { bt.getConnectedDevices(BluetoothProfile.GATT) }
            .getOrDefault(emptyList())
            .isNotEmpty()

    private fun sincePhoneDown(): Long = android.os.SystemClock.elapsedRealtime() - phoneDownAt

    private fun wantSlow(): Boolean = AdvertPace.slow(pairable(), phoneConnected(), sincePhoneDown())

    private fun schedulePace() {
        main.removeCallbacks(paceCheck)
        main.postDelayed(paceCheck, AdvertPace.waitMs(sincePhoneDown()))
    }

    private fun resetPace() {
        main.removeCallbacks(paceCheck)
        main.removeCallbacks(paceTimeout)
        slowAdv = false
        pacing = null
    }

    /** Moves the running set to the other interval: Android changes it only while the set is off, so off, then
     *  [paceParams] when that is confirmed, then on again in [finishPace]. */
    private fun setPace(slow: Boolean) {
        val set = advSet ?: return
        if (pacing != null) return
        pacing = slow
        if (runCatching { set.enableAdvertising(false, 0, 0) }.isFailure) {
            finishPace(null)
            return
        }
        main.postDelayed(paceTimeout, 2_000)
    }

    private fun paceParams(
        set: AdvertisingSet?,
        slow: Boolean,
    ) {
        if (set == null || runCatching { set.setAdvertisingParameters(params(slow)) }.isFailure) finishPace(null)
    }

    /** The change ended: [slow] is the interval now in use, null when it stayed. Advertising goes on again, unless a
     *  phone connected meanwhile (its disconnect starts it). */
    private fun finishPace(slow: Boolean?) {
        main.removeCallbacks(paceTimeout)
        pacing = null
        if (slow != null) {
            slowAdv = slow
            Log.i(TAG, "advertising every ${if (slow) 250 else 100} ms")
        }
        if (!phoneConnected()) runCatching { advSet?.enableAdvertising(true, 0, 0) }
        if (!slowAdv) schedulePace()
    }
}
