// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.protobuf.ByteString
import com.keremgok.hermessim.host.wire.Channel
import com.keremgok.hermessim.host.wire.Fields
import com.keremgok.hermessim.host.wire.PairResult
import com.keremgok.hermessim.host.wire.PairingDesk
import com.keremgok.hermessim.host.wire.StateBook
import com.keremgok.hermessim.host.wire.StreamChoice
import com.keremgok.hermessim.host.wire.Wire
import com.keremgok.hermessim.host.wire.WireException
import com.keremgok.hermessim.host.wire.WireFault
import com.keremgok.hermessim.wire.AudioPathClosed
import com.keremgok.hermessim.wire.AudioPathStandby
import com.keremgok.hermessim.wire.Bye
import com.keremgok.hermessim.wire.ByeReason
import com.keremgok.hermessim.wire.CallPhase
import com.keremgok.hermessim.wire.CallState
import com.keremgok.hermessim.wire.Candidate
import com.keremgok.hermessim.wire.Code
import com.keremgok.hermessim.wire.Event
import com.keremgok.hermessim.wire.Hello
import com.keremgok.hermessim.wire.HostInfo
import com.keremgok.hermessim.wire.Notice
import com.keremgok.hermessim.wire.Packet
import com.keremgok.hermessim.wire.PairOffer
import com.keremgok.hermessim.wire.PairProof
import com.keremgok.hermessim.wire.PairStart
import com.keremgok.hermessim.wire.Refuse
import com.keremgok.hermessim.wire.ReplayEnd
import com.keremgok.hermessim.wire.Reply
import com.keremgok.hermessim.wire.Request
import com.keremgok.hermessim.wire.Role
import com.keremgok.hermessim.wire.StateMark
import com.keremgok.hermessim.wire.TextIn
import com.keremgok.hermessim.wire.TextStatus
import com.keremgok.hermessim.wire.Welcome
import java.util.concurrent.ConcurrentHashMap

/** One transport to the phone and the session on it. Main thread, except [Channel.serving]. */
sealed class Link(
    val id: String,
) {
    val channel = Channel(SystemClock::elapsedRealtime) { java.security.SecureRandom().nextInt() }

    /** The role of the Hello the host took on this link. */
    var role: Role = Role.ROLE_UNSPECIFIED

    /** The install id of the Hello this link was refused for: a pairing proof covers the id. */
    var claimed: ByteArray? = null

    /** The `Hello.features` of the peer the host took on this link. */
    var features = 0L

    /** Served now as the phone. */
    val phone: Boolean get() = channel.serving && role == Role.ROLE_PHONE

    /** The ids of the requests that still run: one that comes again meanwhile is not run again. */
    val running = HashSet<Int>()

    /** The seq of the last `State` this link was sent, and the highest text seq. */
    var stateSeq = 0
    var textSeq = 0L

    /** Sends the CREDIT that is due once the peer has been quiet for a moment. */
    val creditTick = Runnable { kick() }

    abstract val kind: LinkKind
    val bluetooth: Boolean get() = kind == LinkKind.BLUETOOTH

    /** The channel has something to send. */
    abstract fun kick()

    abstract fun drop()

    class Ble(
        val device: BluetoothDevice,
        private val ble: BleLink,
    ) : Link(device.address) {
        override val kind = LinkKind.BLUETOOTH

        override fun kick() = ble.kick(device)

        override fun drop() = ble.disconnect(device)
    }

    /** A TCP connection on the local network whose tunnel is open; [peer] is the install id its key was made for. */
    class Lan(
        val conn: LanLink.Conn,
        val peer: String,
        id: String,
    ) : Link(id) {
        override val kind = LinkKind.LAN

        override fun kick() {
            while (true) {
                val bytes = channel.next(MESSAGE_BYTES)
                if (bytes.isEmpty()) return
                if (!conn.send(bytes)) {
                    conn.close()
                    return
                }
            }
        }

        override fun drop() = conn.close()
    }

    companion object {
        // A frame body is at most 16 448 bytes; the tunnel adds its 25 bytes to the frames
        const val MESSAGE_BYTES = 16_384
    }

    /** The internet room: a link lasts while the host and the phone are both in it. */
    object Internet : Link("remote") {
        override val kind = LinkKind.INTERNET

        override fun kick() {
            while (true) {
                val bytes = channel.next(MESSAGE_BYTES)
                if (bytes.isEmpty()) return
                RemoteLink.send(bytes)
            }
        }

        override fun drop() {}
    }
}

/** One request of a peer and the way to answer it. The answer may come later and from any thread. */
class Ask(
    val link: Link,
    val req: Request,
    val session: Int,
) {
    fun answer(
        code: Code,
        vararg args: Long,
        fill: (Reply.Builder) -> Unit = {},
    ) = Relay.reply(this, code, args, fill)

    fun ok() = answer(Code.CODE_OK)
}

/**
 * The host's side of protocol version 2 (protocol/v2/SPEC.md) on top of BleLink, and of RemoteLink in internet mode.
 * Bluetooth wins when both serve; pairing and the keys only ever travel over Bluetooth. A phone pairs with the code
 * the host shows; after that only its install id is served.
 */
object Relay {
    private const val TAG = "HermesSimHost"
    private const val TICK_MS = 60_000L
    private const val PAIRING_WINDOW_MS = 5 * 60_000L

    /** How long a phone that was told it is not paired may stay on the link to pair. */
    private const val PAIR_GRACE_MS = 60_000L
    private const val HEARTBEAT_IDLE_MS = 3 * 60_000L

    private lateinit var app: Context
    private lateinit var ble: BleLink
    private var audio: AudioBridge? = null
    private val main = Handler(Looper.getMainLooper())
    private val links = ConcurrentHashMap<String, Link.Ble>()
    private val rejected = ConcurrentHashMap.newKeySet<String>() // links told NOT_PAIRED since they connected
    private val droppedOnce = ConcurrentHashMap.newKeySet<String>() // links dropped for a missing Hello since their phone's last one
    private val toldChanged = ConcurrentHashMap.newKeySet<String>() // silent links told "our services changed", per connection
    private val silentSteps = ConcurrentHashMap<String, Pair<SilentLinkCore.Step, Int>>() // a silent link's last step, and on which link
    private val linkNo = ConcurrentHashMap<String, Int>() // a phone's links, counted as they come up
    private val seenAt = ConcurrentHashMap<String, Long>() // when a link came up, or this app first saw it (elapsedRealtime)
    private val desk = PairingDesk { n -> ByteArray(n).also(java.security.SecureRandom()::nextBytes) }

    @Volatile private var shownCode: String? = null

    @Volatile private var pairingUntil = 0L // 0: open until a phone pairs
    private val pairExec = Bg.single("pairing")
    private val dirty = HashSet<Int>()
    private var lastHotspotOn = false
    private var lastHotspotRadio = false
    private var relayStarted = false

    private fun prefs() = app.getSharedPreferences("relay", Context.MODE_PRIVATE)

    private fun event(fill: Event.Builder.() -> Unit): Packet {
        val event = Event.newBuilder().apply(fill)
        return Packet.newBuilder().setEvent(event).build()
    }

    // ------------------------------------------------------------- start

    /** Once per process: a second start (the service recreated in a live process) would build a second GATT server,
     *  advertising set and audio bridge. */
    fun start(ctx: Context) {
        if (relayStarted) return
        relayStarted = true
        app = ctx.applicationContext
        CallRegistry.init(app)
        VoiceGate.init(app)
        Api.refreshSupportTable(app) // newest phone tiers from hermessim.keremgok.tr (bundled copy as fallback)
        startLinks()
        Push.start(app)
        Health.init(app)
        DataLimit.init(app)
        watchParts()
        watchPairingRequests()
        CallRuleStore.init(app)
        Sims.protectNewSims(app)
        Sims.volteOn(app)
        Sims.log(app)
        if (pinned() == null) openPairing(0)
        main.postDelayed(tick, TICK_MS)
        scheduleHeartbeat()
        main.postDelayed({
            guardSmsRole()
            guardDialerRole()
        }, 20_000) // after the daemon is up (service.sh claims SMS 90 s after boot too)
        main.post { pushMissed() }
        touch(*HostState.ALL.toIntArray())
        Log.i(TAG, "relay up; pinned client=${pinned()?.take(8) ?: "none"}")
        // A Bluetooth stack that goes deaf to a newer Android phone right after pairing gets its switch ([BtStackFix])
        Thread({
            BtStackFix.apply(unpaired = { pinned() == null }, busy = {
                (::ble.isInitialized && ble.connectedDevices().isNotEmpty()) ||
                    CallRegistry.anyCall()
            })
        }, "bt-stack-fix")
            .apply { isDaemon = true }
            .start()
    }

    private fun startLinks() {
        pairExec.execute { RemovedMacs.cleanup(app) } // the bonds of the Macs an older host knew
        ble =
            BleLink(
                app,
                ::onBytes,
                ::onLink,
                { device, max -> links[device.address]?.channel?.next(max) ?: ByteArray(0) },
                ::pairable,
            )
        ble.onServiceReady = { askForHello() }
        ble.onConnected = ::linkCameUp
        ble.start()
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        audio = AudioBridge(adapter, ble).also { it.start() }
        RemoteLink.start(app, { bytes -> main.post { receive(Link.Internet, bytes) } }) { present -> main.post { roomChanged(present) } }
        LanKeys.init(app)
        LanLink.start(app, lanListener)
    }

    // ------------------------------------------------------------- the local network

    private var lanCount = 0
    private val lanLinks = HashMap<LanLink.Conn, Link.Lan>()

    /** Connection threads hand everything to main, like Bluetooth's binder threads. */
    private val lanListener =
        object : LanLink.Listener {
            override fun opened(conn: LanLink.Conn) = main.post { lanOpened(conn) }.let { }

            override fun frames(
                conn: LanLink.Conn,
                bytes: ByteArray,
            ) = main.post { lanLinks[conn]?.let { receive(it, bytes) } }.let { }

            override fun closed(conn: LanLink.Conn) = main.post { lanClosed(conn) }.let { }
        }

    private fun lanOpened(conn: LanLink.Conn) {
        val peer = conn.peer ?: return conn.close()
        val link = Link.Lan(conn, peer, "lan:${++lanCount}")
        lanLinks[conn] = link
        link.channel.newLink()
        Log.i(TAG, "lan: ${link.id} opened; waiting for Hello")
    }

    private fun lanClosed(conn: LanLink.Conn) {
        val link = lanLinks.remove(conn) ?: return
        // The CREDIT due for the last message has no link to go on any more.
        main.removeCallbacks(link.creditTick)
        val wasServed = link.channel.serving
        link.channel.close()
        Log.i(TAG, "lan: ${link.id} closed")
        if (wasServed) peerLeft()
    }

    /** The phone's links on the local network that serve now. */
    private fun lanPhones(): List<Link> = lanLinks.values.filter { it.phone }

    /** The paired phone hears the host without the internet room: on Bluetooth or the local network. */
    private fun phoneNear(): Boolean = bleNear() || lanPhones().isNotEmpty()

    /** A link of the phone ended: the next one in the order serves and gets what it lacks. */
    private fun peerLeft() {
        RemoteLink.phoneOnBluetooth(phoneNear())
        val next = targets().singleOrNull() ?: return
        if (next.bluetooth) return
        Log.i(TAG, "the phone's link ended, ${next.id} serves: sending it what it lacks")
        replay(
            next,
            StateMark
                .newBuilder()
                .setEpoch(HostState.epoch)
                .setSeq(next.stateSeq)
                .build(),
            next.textSeq,
        )
    }

    /** GetLanKey: the asking peer's own key and the name the host announces under. */
    internal fun lanKey(link: Link): Pair<ByteArray, String>? {
        val peer = pinned() ?: return null
        return LanKeys.keyFor(peer) to LanKeys.service()
    }

    /** A forgotten peer's key goes, and so do its links on the local network. */
    private fun forgetLan(peer: String) {
        LanKeys.forget(peer)
        lanLinks.values.filter { it.peer == peer }.forEach { it.drop() }
    }

    /** The parts whose changes the peers hear: each names the state groups it moves. */
    private fun watchParts() {
        val hotspot = intArrayOf(StateBook.HOTSPOT, StateBook.HOTSPOT_CLIENTS, StateBook.HOTSPOT_LIMITS, StateBook.WIFI, StateBook.NETWORK)
        val lines = intArrayOf(StateBook.LINES, StateBook.SIGNAL, StateBook.NETWORK)
        MobileData.watch(app) { touch(StateBook.NETWORK, delayMs = 800) }
        Updater.start(app) { touch(StateBook.UPDATE, delayMs = 500) }
        HotspotPause.init(app, ::bleNear) { touch(StateBook.HOTSPOT, StateBook.HOTSPOT_LIMITS) }
        HotspotWatch.init(app) { touch(StateBook.HOTSPOT) }
        Box.start(app) {
            hotspotMoved()
            touch(StateBook.POWER, *lines)
        }
        watchBattery()
        DataUsage.init(app) { touch(StateBook.HOTSPOT_USAGE, StateBook.HOTSPOT) }
        HotspotGuard.init(app) { touch(StateBook.HOTSPOT_CLIENTS) }
        Hotspot.watch(app) {
            hotspotMoved()
            touch(*hotspot)
        }
        HostWifi.start(
            app,
            near = ::bleNear,
            inCall = CallRegistry::live,
            paired = { pinned() != null },
            hotspotOn = { Hotspot.isOnOrStarting(app) },
            changed = { touch(StateBook.WIFI, StateBook.NETWORK) },
        )
        Sims.watch(
            app,
            changed = {
                Sims.protectNewSims(app)
                Sims.volteOn(app)
                Sims.log(app)
                touch(*lines)
            },
            radioChanged = { touch(*lines) },
        )
        Sims.attemptsKnown = { touch(StateBook.LINES) }
        ScheduledTexts.init(app) { touch(StateBook.SCHEDULED, delayMs = 0) }
    }

    /** Battery level and charging reach the phone (app and widget) right away, not with the next other change. */
    private fun watchBattery() {
        var last = -1 to false
        app.registerReceiver(
            object : android.content.BroadcastReceiver() {
                override fun onReceive(
                    c: Context,
                    i: Intent,
                ) {
                    val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val charging = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING
                    if ((level to charging) != last) {
                        last = level to charging
                        touch(StateBook.POWER)
                    }
                    // A held limit stops charging with the charger still in: the charge state needs "plugged", not "charging"
                    Box.batteryChanged(level, i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
                }
            },
            android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
    }

    /**
     * Hotspot on or off: the call pause, box mode and the host Wi-Fi rule follow it. Box mode and the Wi-Fi rule see a
     * hotspot paused for a call as on: no network-mode or Wi-Fi change in the middle of the call.
     */
    private fun hotspotMoved() {
        val radio = Hotspot.isOn(app)
        if (radio != lastHotspotRadio) {
            lastHotspotRadio = radio
            HotspotPause.hotspotChanged(radio)
        }
        val on = radio || HotspotPause.paused
        if (on == lastHotspotOn) return
        lastHotspotOn = on
        Box.hotspotChanged(on)
        HotspotWatch.hotspotChanged(radio)
        HostWifi.evaluate("hotspot ${if (on) "on" else "off"}")
    }

    /**
     * This process may have been started by the call or the text itself (the host app had died): they reached the relay
     * before [start], when nothing could be pushed, and a phone that is away never heard of them (audit, 1 Nov 2026).
     */
    private fun pushMissed() {
        val log = Events.log(app)
        if (!phoneNear()) {
            CallRegistry
                .snapshot()
                .filter { it.incoming && it.phase == CallPhase.CALL_PHASE_RINGING }
                .forEach { Push.call(log.callCursor, it) }
        }
        val recent = System.currentTimeMillis() - 120_000
        log.textsAfter(0).forEach { (seq, bytes) ->
            val event = runCatching { Event.parseFrom(bytes) }.getOrNull()
            if (event != null && event.hasTextIn() && event.textIn.atMs > recent) Push.text(seq, bytes)
        }
    }

    // ------------------------------------------------------------- what other parts ask

    /** For the setup screen: the paired phone's model; null when no phone is paired, empty when its model is unknown. */
    fun pairedClient(): String? = pinned()?.let { prefs().getString("client_model", null).orEmpty() }

    /** For the setup screen: Android's last answer to our advertising ([BleLink.advStatus]; null: none yet). */
    fun advertisingStatus(): Int? = if (::ble.isInitialized) ble.advStatus else null

    /** The paired phone is here on Bluetooth (it said Hello on a subscribed link). */
    private fun bleNear(): Boolean = ::ble.isInitialized && ble.subscribers().any { links[it.address]?.phone == true }

    fun clientConnected(): Boolean = phoneNear() || (RemoteLink.peerPresent && Link.Internet.channel.serving)

    /** [start] ran in this process (Retire can run from a host whose service never came up). */
    fun started(): Boolean = ::app.isInitialized

    /** The last step taken for [mac]'s link without a Hello ("drop", "Bluetooth reset", ...), "" when none. */
    fun silentStepOf(mac: String): String = silentSteps[mac]?.first?.wire ?: ""

    /** The paired phone's Bluetooth address as it was when it paired, null when none is paired. */
    fun clientMac(): String? = if (pinned() != null) prefs().getString("client_mac", null) else null

    /** The internet link went up or down: the phone's Host tab shows it. */
    fun remoteChanged() {
        if (started()) touch(StateBook.REMOTE)
    }

    /** A call-audio profile appeared (built after a daemon restart): the phone can offer the call test. */
    fun voiceChanged() {
        if (started()) touch(StateBook.VOICE, StateBook.HOTSPOT_LIMITS)
    }

    // The setup screen can ask before the service has started (fresh install: crashed on the Redmi, 18 Oct).
    private fun pinned(): String? = if (!::app.isInitialized) null else prefs().getString("pinned_install_id", null)

    // ------------------------------------------------------------- pairing

    /** The code a phone needs to pair now, or null while the host takes no new phone. */
    fun pairingCode(): String? = shownCode

    fun pairingOpen(): Boolean = shownCode != null

    /** Seconds until the code goes; 0 when it stays until a phone pairs, or when none is shown. */
    fun pairingSecondsLeft(): Int = if (pairingUntil == 0L) 0 else secondsLeft(pairingUntil, SystemClock.elapsedRealtime())

    /** A phone may pair now: hosts say so in their advertisement, and a phone's "Add host" sheet lists only those. */
    fun pairable(): Boolean = pairingOpen()

    /**
     * Shows a new pairing code for [ms], or with 0 until a phone pairs (a host without a phone always shows one). The
     * host's own screen comes up with it: the code is nowhere else.
     */
    fun openPairing(ms: Long = PAIRING_WINDOW_MS) =
        Bg.onMain {
            desk.open()
            pairingUntil = if (ms > 0) SystemClock.elapsedRealtime() + ms else 0
            Log.i(TAG, "pairing code shown${if (ms > 0) " for ${ms / 1000} s" else ""}")
            pairingChanged()
            if (ms > 0) {
                main.postDelayed({ closePairingWhenDue() }, ms + 500)
                runCatching {
                    app.startActivity(
                        Intent(app, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("pairing", true),
                    )
                }.onFailure { Log.w(TAG, "pairing screen: $it") }
            }
        }

    private fun closePairingWhenDue() {
        if (pairingUntil == 0L || SystemClock.elapsedRealtime() < pairingUntil) return
        if (pinned() == null) {
            pairingUntil = 0
            return
        } // nobody paired: the code stays
        desk.close()
        pairingUntil = 0
        Log.i(TAG, "pairing code gone")
        pairingChanged()
    }

    private fun pairingChanged() {
        shownCode = desk.code
        if (::ble.isInitialized) ble.refreshAdvertising()
    }

    /**
     * Bluetooth pairing requests are confirmed as root while the host shows a code (headless hosts can't tap "Pair").
     * Also the paired phone pairing again after its system dropped the keys (accessory removed, network settings
     * reset): with no screen, nobody could tap "Pair" and the phone hung at "Connecting" (19 Oct). The pairing code
     * and the pinned install id still decide who is served; other requests are left to Android.
     */
    private fun watchPairingRequests() {
        app.registerReceiver(
            object : android.content.BroadcastReceiver() {
                override fun onReceive(
                    c: Context,
                    i: Intent,
                ) {
                    val code = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, -1)
                    i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)?.let { pairingRequest(it, code, i) }
                }
            },
            android.content.IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST).apply { priority = 1000 },
        )
        PairWatch.place = { if (::ble.isInitialized) ble.serviceHandle else 0 }
        PairWatch.start(app)
    }

    /** [code]: the Bluetooth confirmation number the phone shows, or -1 when the request carries none. [request]: Android's broadcast. */
    private fun pairingRequest(
        dev: BluetoothDevice,
        code: Int,
        request: Intent,
    ) {
        val address = dev.address
        val known = pinned() != null && address == prefs().getString("client_mac", null)
        PairWatch.request(request, dev, pairable() || known)
        if (!pairable() && !known) return
        if (pairable() && code >= 0) {
            Bg.onMain {
                // One number for the phone: the code on the host's screen becomes the one the phone shows
                desk.adopt(code)
                Log.i(TAG, "pairing code set to the Bluetooth code")
                pairingChanged()
            }
        }
        if (known && !pairable()) Log.i(TAG, "pairing request from the paired phone (its keys were reset): accepting")
        pairExec.execute { PairWatch.confirmed(address, RootBt.confirm(app, address)) }
    }

    private fun pairStart(
        link: Link,
        m: PairStart,
    ) {
        if (!link.bluetooth) return refuse(link, Code.CODE_NOT_ALLOWED)
        val (hostKey, salt) = desk.offer(m.publicKey.toByteArray()) ?: return refuse(link, Code.CODE_PAIRING_CLOSED)
        sendNow(
            link,
            Packet
                .newBuilder()
                .setPairOffer(
                    PairOffer
                        .newBuilder()
                        .setPublicKey(ByteString.copyFrom(hostKey))
                        .setSalt(ByteString.copyFrom(salt))
                        .setTriesLeft(desk.triesLeft),
                ).build(),
        )
    }

    private fun pairProof(
        link: Link,
        m: PairProof,
    ) {
        val claimed = link.claimed
        if (!link.bluetooth || claimed == null) return refuse(link, Code.CODE_NOT_PAIRED)
        when (desk.check(m.proof.toByteArray(), claimed)) {
            PairResult.PAIRED -> {
                paired(link, claimed)
            }

            PairResult.CLOSED -> {
                refuse(link, Code.CODE_PAIRING_CLOSED)
            }

            PairResult.WRONG -> {
                Log.w(TAG, "pairing: wrong proof from ${link.id}, ${desk.triesLeft} tries left")
                pairingChanged() // the third wrong proof made a new code
                sendNow(
                    link,
                    Packet
                        .newBuilder()
                        .setRefuse(
                            Refuse
                                .newBuilder()
                                .setCode(Code.CODE_PAIRING_WRONG)
                                .setTriesLeft(desk.triesLeft),
                        ).build(),
                )
            }
        }
    }

    /** The proof was right: this install id is the phone from now on. A phone before it loses its keys. */
    private fun paired(
        link: Link,
        installId: ByteArray,
    ) {
        val id = installId.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        if (pinned() != null && pinned() != id) forgetKeys()
        prefs().edit().putString("pinned_install_id", id).apply()
        pairingUntil = 0
        rejected.remove(link.id)
        pairingChanged()
        Log.i(TAG, "PAIRED with install_id=${id.take(8)}")
    }

    // ------------------------------------------------------------- host -> phone

    fun callEvent(e: CallState) =
        Bg.onMain {
            if (!started()) return@onMain
            val live = CallRegistry.live()
            // Fast BLE link while any call is ringing/dialing/active (alert latency + audio), relaxed when idle.
            runCatching { ble.setCallPriority(live) }
            Log.i(TAG, "call ${e.call} ${e.phase} incoming=${e.incoming} line=${if (e.hasLine()) e.line else -1} end=${e.end}")
            if (e.phase == CallPhase.CALL_PHASE_ENDED && !live) {
                InternetPath.close("call ended")
                main.post { HostWifi.evaluate("call ended") }
            }
            val seq = Events.log(app).nextCall()
            broadcast(
                event {
                    setSeq(seq)
                    call = e
                },
            )
            // No phone on Bluetooth: the app may be closed, and its system only starts it for a push. One in the room gets
            // the event above as well; it rings the same call once.
            if (e.incoming && e.phase == CallPhase.CALL_PHASE_RINGING && !phoneNear()) Push.call(seq, e)
        }

    /**
     * A text came in ([event]: its stored `Event` bytes): to the phone now, and as a push if it does not store it.
     */
    fun textIn(
        seq: Long,
        event: ByteArray,
    ) = Bg.onMain {
        if (!started()) return@onMain
        textEvent(event)
        Push.text(seq, event)
    }

    /** A stored text event to the phone served now. It stays stored until an EventAck names it. */
    fun textEvent(event: ByteArray) =
        Bg.onMain {
            if (!started()) return@onMain
            val seq = runCatching { Event.parseFrom(event).seq }.getOrDefault(0)
            val to = targets()
            Log.i(TAG, "text $seq to the phone over ${to.joinToString { it.kind.name.lowercase() }.ifEmpty { "no link, kept" }}")
            to.forEach { link ->
                link.textSeq = maxOf(link.textSeq, seq)
                sendBytes(link, Fields.bytes(Packet.EVENT_FIELD_NUMBER, event))
            }
        }

    /** What became of a text the host sent. A status no phone was there to hear is kept (SmsSender.untold). */
    fun textStatus(status: TextStatus) =
        Bg.onMain {
            if (!started()) return@onMain
            if (broadcast(event { textStatus = status })) SmsSender.told(status.text)
        }

    /** The host closed the internet audio path by itself (InternetPath). */
    fun audioPathClosed() = Bg.onMain { broadcast(event { audioPathClosed = AudioPathClosed.getDefaultInstance() }) }

    /** The internet audio path [audioId] has a standby on mobile data (InternetPath, protocol/README.md "Standby"). */
    fun audioPathStandby(
        audioId: ByteArray,
        candidates: List<Candidate>,
    ) = Bg.onMain {
        val standby =
            AudioPathStandby
                .newBuilder()
                .setAudioId(ByteString.copyFrom(audioId))
                .addAllCandidates(candidates)
                .build()
        broadcast(event { audioPathStandby = standby })
    }

    /** A health notice: to the phone served now and, with none on Bluetooth, as a push too. */
    private fun notice(n: Notice) {
        Log.i(TAG, "notice ${n.kind} value=${n.value} line=${if (n.hasLine()) n.line else -1}")
        broadcast(event { notice = n })
        if (!phoneNear()) Push.notice(n)
    }

    /** The phone's Bluetooth links when any serves, else the local network, else the internet room. */
    private fun targets(): List<Link> {
        if (!::ble.isInitialized) return emptyList()
        val viaBle = ble.subscribers().mapNotNull { links[it.address] }.filter { it.phone }
        if (viaBle.isNotEmpty()) return viaBle
        lanPhones().takeIf { it.isNotEmpty() }?.let { return it }
        return if (RemoteLink.peerPresent && Link.Internet.phone) listOf(Link.Internet) else emptyList()
    }

    /** True when a phone was there to hear it. */
    private fun broadcast(packet: Packet): Boolean {
        val to = targets()
        if (to.isEmpty()) Log.i(TAG, "no phone connected; ${packet.kindCase} not sent")
        to.forEach { send(it, packet) }
        return to.isNotEmpty()
    }

    private fun send(
        link: Link,
        packet: Packet,
        answers: Request.OpCase? = null,
    ) {
        val bytes = packet.toByteArray()
        sendBytes(link, bytes, StreamChoice.of(packet, bytes.size, answers))
    }

    /** A serialized `Packet` to a link that is served; it leaves when the link's credit allows. */
    private fun sendBytes(
        link: Link,
        packet: ByteArray,
        stream: Int = if (packet.size > Wire.BULK_FROM) Wire.BULK else Wire.NORMAL,
    ): Int {
        if (!link.channel.serving) return stream
        link.channel.send(packet, stream)
        link.kick()
        return stream
    }

    /** To a link before its Hello was accepted: the answers of the session's start and of pairing. */
    private fun sendNow(
        link: Link,
        packet: Packet,
    ) = with(link) {
        channel.send(packet.toByteArray(), Wire.URGENT)
        kick()
    }

    /** A request's reply (Ask.answer, any thread). The last reply of a request is kept for a peer that asks again. */
    internal fun reply(
        ask: Ask,
        code: Code,
        args: LongArray,
        fill: (Reply.Builder) -> Unit,
    ) = Bg.onMain {
        val channel = ask.link.channel
        if (channel.sessionId != ask.session) return@onMain // the session ended: its ids mean nothing now
        val reply =
            Reply
                .newBuilder()
                .setId(ask.req.id)
                .setCode(code)
                .addAllArgs(args.toList())
                .also(fill)
                .build()
        val packet = Packet.newBuilder().setReply(reply).build()
        val bytes = packet.toByteArray()
        if (!reply.hasLog() || reply.log.last) ask.link.running.remove(ask.req.id)
        if (!reply.hasLog()) channel.replies.keep(ask.req.id, bytes)
        if (code != Code.CODE_OK) Log.w(TAG, "${ask.req.opCase} from ${ask.link.id}: $code ${args.toList()}")
        sendBytes(ask.link, bytes, StreamChoice.of(packet, bytes.size, ask.req.opCase))
    }

    /** The kept reply of a request that came again. */
    internal fun resend(
        link: Link,
        reply: ByteArray,
        op: Request.OpCase,
    ) {
        sendBytes(link, reply, StreamChoice.of(Packet.getDefaultInstance(), reply.size, op))
    }

    // ------------------------------------------------------------- state

    /** The parts behind [groups] changed: they are read again shortly and what differs goes to the phone. Any thread. */
    internal fun touch(
        vararg groups: Int,
        delayMs: Long = 250,
    ) = Bg.onMain {
        dirty.addAll(groups.toList())
        main.removeCallbacks(flush)
        main.postDelayed(flush, delayMs)
    }

    /** As [touch], after the phone system had time to settle. */
    internal fun touchLater(
        afterMs: Long,
        vararg groups: Int,
    ) {
        main.postDelayed({ touch(*groups) }, afterMs)
    }

    // Runs on the main thread after every change: a failure here must cost one update, not the process.
    private val flush =
        Runnable {
            Bg.guard("state") {
                val groups = dirty.toSet()
                dirty.clear()
                val (reading, signalWait) = HostState.refresh(app, groups)
                signalWait?.let { touchLater(it + 50, StateBook.SIGNAL) }
                sendChanges()
                if (StateBook.POWER in groups || StateBook.LINES in groups) {
                    Health
                        .notices(
                            HealthView(reading.battery, reading.charging, reading.sims, Box.chargeState, Box.chargeLimit),
                        ).forEach(::notice)
                }
                if (StateBook.HOTSPOT_USAGE in groups) dataLimit(reading)
            }
        }

    /** The `State` with what changed since the last one, to the links served now; [except] gets a base instead. */
    private fun sendChanges(except: Link? = null) {
        val state = HostState.book.next() ?: return
        val to = targets().filter { it !== except }
        to.forEach { link ->
            link.stateSeq = HostState.book.seq
            sendBytes(link, Fields.bytes(Packet.STATE_FIELD_NUMBER, state))
        }
        if (to.isNotEmpty()) Updater.informed()
    }

    /** GetState: the named groups read again and sent whole, with the book's current seq. */
    internal fun sendState(
        link: Link,
        groups: List<Int>,
    ) {
        val wanted = if (groups.isEmpty()) HostState.ALL else groups.toSet()
        val (reading, _) = HostState.refresh(app, wanted - StateBook.SIGNAL)
        if (StateBook.SIGNAL in wanted) {
            HostState.signal.asked(SystemClock.elapsedRealtime())
            HostState.signal(reading, force = true)
        }
        sendChanges() // what the reading changed goes to every link first, with its own seq
        link.stateSeq = HostState.book.seq
        sendBytes(link, Fields.bytes(Packet.STATE_FIELD_NUMBER, HostState.book.whole(groups)))
    }

    /** This month's hotspot usage against its limit (DataLimit): a notice, and at the limit the hotspot off once. */
    private fun dataLimit(reading: HostState.Reading) {
        val out = DataLimit.check(reading.usage.month, reading.hotspot.on)
        val kind = out.notice ?: return
        notice(
            Notice
                .newBuilder()
                .setKind(kind)
                .setValue(out.percent.toLong())
                .setAtMs(System.currentTimeMillis())
                .build(),
        )
        if (!out.cutOff) return
        Log.i(TAG, "monthly data limit used up: hotspot off")
        switchHotspot(false, 0) { code -> if (code != Code.CODE_OK) Log.w(TAG, "data limit: hotspot not turned off: $code") }
    }

    // ------------------------------------------------------------- phone -> host

    private fun onLink(
        d: BluetoothDevice,
        up: Boolean,
    ) = main.post {
        rejected.remove(d.address)
        val link = links.getOrPut(d.address) { Link.Ble(d, ble) }
        if (!up) {
            toldChanged.remove(d.address)
            seenAt.remove(d.address)
        } // per connection: the next one may need telling again
        if (up) {
            link.channel.newLink()
            PairWatch.subscribed(d.address)
            Log.i(TAG, "client ${d.address} subscribed; waiting for Hello")
            return@post
        }
        val wasServed = link.channel.serving
        link.channel.close()
        link.claimed = null
        Log.i(TAG, "client ${d.address} gone")
        HostWifi.evaluate("Bluetooth gone")
        HotspotPause.transportChanged("Bluetooth gone")
        scheduleHeartbeat()
        // The next link serves now. It heard nothing while Bluetooth served: a call's end or a text would be lost
        // until the next one (audit, 1 Nov 2026).
        if (wasServed) peerLeft() else RemoteLink.phoneOnBluetooth(phoneNear())
    }

    /** The phone opened the tunnel or lost it: a link lasts while the tunnel is open. The phone says Hello on a new link. */
    private fun roomChanged(present: Boolean) {
        if (present) {
            Link.Internet.channel.newLink()
            return
        }
        Link.Internet.channel.close()
        // A room blip mid-call doesn't touch the call's audio path (it has its own socket); it ends with the call.
        if (!CallRegistry.live()) InternetPath.close("the phone left the room")
    }

    /** BLE values arrive on binder threads: handled on main, and never let one take the process down. */
    private fun onBytes(
        dev: BluetoothDevice,
        bytes: ByteArray,
    ) {
        main.post { receive(links.getOrPut(dev.address) { Link.Ble(dev, ble) }, bytes) }
    }

    private fun receive(
        link: Link,
        bytes: ByteArray,
    ) {
        val arrived =
            try {
                link.channel.feed(bytes)
            } catch (e: WireException) {
                Log.w(TAG, "link ${link.id}: ${e.message}, reset")
                link.channel.reset(e.fault)
                link.kick()
                return
            }
        arrived.forEach { message ->
            runCatching { onPacket(link, message.packet) }.onFailure { Log.e(TAG, "message from ${link.id} failed: $it") }
        }
        link.kick()
        main.removeCallbacks(link.creditTick)
        main.postDelayed(link.creditTick, 220) // the CREDIT that says the messages arrived
    }

    private fun onPacket(
        link: Link,
        bytes: ByteArray,
    ) {
        val p =
            runCatching { Packet.parseFrom(bytes) }.getOrElse {
                Log.w(TAG, "link ${link.id}: not a packet, reset")
                link.channel.reset(WireFault.BAD_PACKET)
                return
            }
        when {
            p.hasHello() -> hello(link, p.hello)

            p.hasPairStart() -> pairStart(link, p.pairStart)

            p.hasPairProof() -> pairProof(link, p.pairProof)

            // A host whose app restarted while the link stayed up: ask for a Hello (the phone would otherwise wait)
            !link.channel.serving -> link.channel.reset(WireFault.NO_SESSION)

            p.hasRequest() -> Requests.handle(app, main, link, p.request)

            p.hasEventAck() -> textsStored(p.eventAck.textsUpTo, Events.log(app).ack(p.eventAck.textsUpTo))

            else -> Log.w(TAG, "unexpected ${p.kindCase} from ${link.id}")
        }
    }

    private fun hello(
        link: Link,
        h: Hello,
    ) {
        val refusal =
            HelloRules.refusal(h, pinned())
                // A key opens the local network only for the peer it was made for
                ?: Code.CODE_NOT_PAIRED.takeIf { link is Link.Lan && link.peer != HelloRules.id(h) }
        if (refusal != null) {
            link.role = Role.ROLE_UNSPECIFIED
            if (refusal == Code.CODE_NOT_PAIRED) notPaired(link, h)
            return refuse(link, refusal)
        }
        val resumed = link.channel.open(if (h.hasResume()) h.resume.sessionId else null)
        if (!resumed) link.running.clear()
        link.claimed = null
        link.role = h.role
        link.features = h.features
        val welcome =
            Welcome
                .newBuilder()
                .setVersion(Wire.VERSION)
                .setFeatures(HelloRules.FEATURES)
                .setSessionId(link.channel.sessionId)
                .setResumed(resumed)
                .setEpoch(HostState.epoch)
                .setHost(hostInfo())
                .setAudioPsm(if (link.bluetooth) ble.audioPsm else 0)
        if (resumed) welcome.received = link.channel.received.toInt()
        send(link, Packet.newBuilder().setWelcome(welcome).build())
        val mark = if (h.hasStateMark()) h.stateMark else null
        served(link, h, resumed)
        replay(link, mark, storedTexts(h.textCursor))
    }

    /**
     * The phone's text cursor says it stored every text up to it, so those are forgotten here even when its EventAck
     * was lost. A cursor above this host's own count is from before the host lost its data: then every kept text is
     * new to the phone and none is forgotten.
     */
    private fun storedTexts(cursor: Long): Long {
        val log = Events.log(app)
        if (cursor > log.textCursor) return 0
        textsStored(cursor, log.ack(cursor))
        return cursor
    }

    /** The log line of a phone's word that it stored the texts up to [upTo]; only when it made [forgotten] go here. */
    private fun textsStored(
        upTo: Long,
        forgotten: Int,
    ) {
        if (forgotten > 0) Log.i(TAG, "the phone stored texts up to $upTo ($forgotten forgotten here)")
    }

    private fun hostInfo(): HostInfo =
        HostInfo
            .newBuilder()
            .setAppVersion(BuildConfigInfo.version(app))
            .setDeviceModel("${Build.MANUFACTURER} ${Build.MODEL}")
            .setFirmware(Build.FINGERPRINT)
            .setMaxBlockedNumbers(CallRulesCore.MAX_NUMBERS)
            .setMaxBlockedClients(HotspotGuardCore.MAX_BLOCKED)
            .build()

    /** What the host does for a phone it serves from now on, apart from the protocol. */
    private fun served(
        link: Link,
        h: Hello,
        resumed: Boolean,
    ) {
        val via = link.kind.name.lowercase()
        Log.i(TAG, "Hello from ${h.deviceModel} app ${h.appVersion} via $via (session ${if (resumed) "resumed" else "new"})")
        val edit = prefs().edit().putString("client_model", h.deviceModel)
        if (link is Link.Ble) {
            noHelloSince = 0
            PairWatch.hello(link.id)
            saidHello(link.id)
            // What the link agreed on (RadioLook): well after the Hello, when the link serves and nothing is being set up
            main.postDelayed({ if (link.channel.serving) RadioLook.linkLook() }, 20_000)
            HostWifi.evaluate("Bluetooth up")
            HotspotPause.transportChanged("Bluetooth back")
            RemoteLink.phoneOnBluetooth(phoneNear())
            // Remembered so the same phone can pair again on its own after its system dropped the keys (see the receiver)
            edit.putString("client_mac", link.id)
            scheduleHeartbeat()
        }
        edit.apply()
        Diag.milestone("paired", org.json.JSONObject().put("client", h.deviceModel.substringBefore(' ')))
    }

    /**
     * All a phone lacks after its Hello: the state since [mark], every live call, the texts above [textCursor] and the
     * statuses nobody heard; then ReplayEnd, on the stream that carries the slowest of them, so it arrives last.
     */
    private fun replay(
        link: Link,
        mark: StateMark?,
        textCursor: Long,
    ) {
        var lane = sendBase(link, mark)
        Updater.informed()
        val log = Events.log(app)
        val calls = CallRegistry.snapshot()
        calls.forEach { live ->
            send(
                link,
                event {
                    setSeq(log.callCursor)
                    call = live
                },
            )
        }
        val texts = log.textsAfter(textCursor)
        if (texts.isNotEmpty()) {
            Log.i(TAG, "texts ${texts.first().first}..${texts.last().first} to the phone over ${link.kind.name.lowercase()} (replay)")
        }
        texts.forEach { (_, event) ->
            lane =
                maxOf(lane, sendBytes(link, Fields.bytes(Packet.EVENT_FIELD_NUMBER, event)))
        }
        link.textSeq = log.textCursor
        SmsSender.untold().forEach { status ->
            send(link, event { textStatus = status })
            SmsSender.told(status.text)
        }
        val end =
            ReplayEnd
                .newBuilder()
                .setTextCursor(log.textCursor)
                .setCallCursor(log.callCursor)
                .addAllLiveCalls(calls.filter { it.phase != CallPhase.CALL_PHASE_ENDED }.map { it.call })
                .build()
        sendBytes(
            link,
            Packet
                .newBuilder()
                .setReplayEnd(end)
                .build()
                .toByteArray(),
            lane,
        )
    }

    /** Every group read again, what changed to the other links, then [link]'s base `State` since [mark]. Its stream. */
    private fun sendBase(
        link: Link,
        mark: StateMark?,
    ): Int {
        val (reading, _) = HostState.refresh(app, HostState.ALL - StateBook.SIGNAL)
        HostState.signal(reading, force = true)
        sendChanges(except = link)
        link.stateSeq = HostState.book.seq
        val base = HostState.book.since(mark?.epoch, mark?.seq ?: 0)
        return sendBytes(link, Fields.bytes(Packet.STATE_FIELD_NUMBER, base))
    }

    private fun refuse(
        link: Link,
        code: Code,
    ) {
        Log.w(TAG, "refusing ${link.id}: $code")
        val refuse = Refuse.newBuilder().setCode(code)
        if (code == Code.CODE_VERSION) refuse.setMinVersion(Wire.VERSION).setMaxVersion(Wire.VERSION)
        link.channel.close()
        sendNow(link, Packet.newBuilder().setRefuse(refuse).build())
    }

    /**
     * A phone that is not the paired one. Its install id is kept for a pairing proof, and the link stays up for
     * pairing; a phone that does not pair is dropped, at once while the host shows no code: connectable advertising
     * stops while a phone is connected, and the paired phone must still find the host.
     */
    private fun notPaired(
        link: Link,
        h: Hello,
    ) {
        link.claimed = h.installId.toByteArray()
        if (link !is Link.Ble) return
        rejected.add(link.id)
        main.postDelayed({ if (!link.channel.serving && link.id in rejected) link.drop() }, if (pairingOpen()) PAIR_GRACE_MS else 500)
    }

    // ------------------------------------------------------------- the end of a pairing

    private fun forgetKeys() {
        // Both keys go: a room key kept here kept the host in a room nobody holds a key for, and pushing calls and
        // texts there (Push falls back to it) for a forgotten phone (audit, 1 Nov 2026)
        Push.setKey(ByteArray(0))
        RemoteLink.configure(false, null)
    }

    private fun forgetPin(): String? {
        pinned()?.let(::forgetLan)
        val address = prefs().getString("client_mac", null)
        prefs()
            .edit()
            .remove("pinned_install_id")
            .remove("client_model")
            .remove("client_mac")
            .apply()
        forgetKeys()
        return address
    }

    /** The phone's sessions end. */
    private fun closeSessions() {
        links.values.forEach { it.channel.close() }
        lanLinks.values.forEach {
            it.channel.close()
            it.drop()
        }
        Link.Internet.channel.close()
    }

    /**
     * ForgetHost was answered: the host forgets the phone too (pin, keys, Bluetooth bond), so a new pairing starts
     * clean. A stale bond made the next pairing fail ("encryption is insufficient", 19 Oct).
     */
    internal fun forgetPhone(link: Link) {
        val address = forgetPin() ?: (link as? Link.Ble)?.id
        Log.i(TAG, "UNPAIRED: the phone forgot this host")
        Diag.event("unpaired", org.json.JSONObject().put("what", "client_forgot"), withLog = false)
        main.postDelayed({
            closeSessions()
            link.drop()
            if (address != null) pairExec.execute { RootBt.unbond(app, address) }
            openPairing(0) // ready for the next phone
            touch(StateBook.REMOTE)
        }, 500) // time for the reply to reach the phone
    }

    /**
     * This phone stops being a host (Retire): the phone gets a Bye, which tells it the host is gone for good, then the
     * host forgets it as after ForgetHost and stops advertising. [done] runs off main.
     */
    fun retire(done: () -> Unit) =
        main.post {
            byeAndForget(ByeReason.BYE_REASON_RETIRED) { address ->
                desk.close()
                shownCode = null
                if (::ble.isInitialized) runCatching { ble.stop() }
                Log.i(TAG, "RETIRED: the phone was told, pairing forgotten")
                pairExec.execute {
                    listOfNotNull(address).forEach { RootBt.unbond(app, it) }
                    done()
                }
            }
        }

    /**
     * The owner forgot the paired phone on the host's screen: the phone gets a Bye and forgets this host, the host
     * forgets it as after ForgetHost, and pairing opens for the next phone.
     */
    fun unpair() =
        main.post {
            byeAndForget(ByeReason.BYE_REASON_UNPAIRED) { address ->
                Log.i(TAG, "UNPAIRED: the phone was forgotten on the host's screen")
                Diag.event("unpaired", org.json.JSONObject().put("what", "host_forgot"), withLog = false)
                if (address != null) pairExec.execute { RootBt.unbond(app, address) }
                openPairing(0)
                touch(StateBook.REMOTE)
            }
        }

    /** Sends the phone a Bye with [reason], then drops its links and forgets its pin and keys; [then] gets its Bluetooth address. */
    private fun byeAndForget(
        reason: ByeReason,
        then: (String?) -> Unit,
    ) {
        broadcast(Packet.newBuilder().setBye(Bye.newBuilder().setReason(reason)).build())
        main.postDelayed({
            targets().forEach { it.drop() }
            val address = forgetPin()
            closeSessions()
            then(address)
        }, 1500) // time for the Bye to reach the phone
    }

    /**
     * Retire failed after [retire]: Bluetooth back as a host's (GATT service and advertising), so the phone isn't left
     * deaf until someone restarts it. The pairing stays forgotten (the phone was told): it pairs again like a new host.
     */
    fun unretire() =
        main.post {
            if (!::ble.isInitialized) return@post
            runCatching { ble.start() }.onFailure { Log.w(TAG, "unretire: $it") }
            openPairing(0)
            Log.i(TAG, "retire rolled back: advertising as an unpaired host")
        }

    // ------------------------------------------------------------- roles

    /** Role requests that didn't stick wait longer each time (1, 2, 4 ... up to 60 minutes): a phone that refuses a
     *  role must not get a root command every minute for ever. Holding the role again resets it. */
    private val roleRetryAt = HashMap<String, Long>()
    private val roleRetryGap = HashMap<String, Long>()

    @Synchronized private fun roleRequestDue(
        role: String,
        held: Boolean,
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (held) {
            roleRetryAt.remove(role)
            roleRetryGap.remove(role)
            return false
        }
        if (now < (roleRetryAt[role] ?: 0L)) return false
        val gap = ((roleRetryGap[role] ?: 30_000L) * 2).coerceAtMost(3_600_000L)
        roleRetryGap[role] = gap
        roleRetryAt[role] = now + gap
        return true
    }

    /** Self-repair's SMS role request (Onboarding.selfHeal, off main) waits on the same backoff as the guard: two
     *  schedules sent a phone that refuses the role a root command every 10 minutes (audit, 20 Oct 2026). */
    fun smsRoleRequestDue(): Boolean = roleRequestDue("sms", false)

    /**
     * The host is the phone app from the moment it runs, not only in box mode (20 Oct 2026: during setup the
     * phone's own call screen came up for the call test, as if the host weren't in charge). Its non-UI InCallService
     * then sees every call and no call screen lights the host up. The app that had the role is kept for "Stop using
     * this phone as a host" (Retire), which hands it back.
     */
    private fun guardDialerRole() {
        if (Retire.running) return
        val tm = app.getSystemService(android.telecom.TelecomManager::class.java) ?: return
        val holder = tm.defaultDialerPackage
        if (!roleRequestDue("dialer", holder == app.packageName)) return
        Retire.rememberDialer(app, holder)
        Log.w(TAG, "not the phone app (${holder ?: "none"}): taking the role")
        Daemon.role("android.app.role.DIALER", app.packageName)
    }

    /**
     * The host must stay the default SMS app, or incoming SMS go to another app and never reach the phone (Redmi,
     * 19 Oct: Google Messages had taken the role back after the SIM went in). Checked at start and every tick; taken
     * back as root when lost.
     */
    private fun guardSmsRole() {
        if (Retire.running) return // giving the phone back: the role goes to its old app
        val rm = app.getSystemService(android.app.role.RoleManager::class.java) ?: return
        if (!roleRequestDue("sms", rm.isRoleHeld(android.app.role.RoleManager.ROLE_SMS))) return
        Log.w(TAG, "not the default SMS app any more: taking the role back")
        Daemon.role(android.app.role.RoleManager.ROLE_SMS, app.packageName)
    }

    // ------------------------------------------------------------- a link without a session

    /**
     * This process may be new while the phone's link stayed up (app update or crash): the phone doesn't know the host
     * forgot its session, so the host says so (RESET, "no session") rather than wait for it to speak (seen 16 Oct).
     * Sent once the GATT service is up and again with every tick until the phone says Hello.
     */
    private fun askForHello() {
        // Only the paired phone, and not after it was told it isn't paired: the phone's other LE links (a watch, a band)
        // aren't ours to ask, and asking a rejected phone looped Hello / NOT_PAIRED every minute (29 Oct 2026, 23 times)
        val d = silentLink()
        watchSilent(d)
        if (d != null) askForHello(d)
    }

    /** The paired phone's link when it is up, unserved and not told it isn't paired; else null. */
    private fun silentLink(): BluetoothDevice? {
        val ours = prefs().getString("client_mac", null)
        if (pinned() == null || ours == null) return null
        return ble.connectedDevices().firstOrNull { it.address == ours && !serving(it) && it.address !in rejected }
    }

    /**
     * A link came up. Whatever an earlier link of this phone did, this one has said nothing yet: one whose end never
     * reached us must not pass for it. The paired phone says Hello within a second or two; still silent after
     * [SilentLinkCore.SILENT_MS], the silent link's steps start now, not at the next tick up to a minute later.
     */
    private fun linkCameUp(d: BluetoothDevice) {
        links[d.address]?.channel?.takeIf { it.serving }?.let {
            it.close()
            Log.i(TAG, "link ${d.address} is new: its phone has to say Hello again")
        }
        if (d.address != prefs().getString("client_mac", null)) return
        seenAt[d.address] = SystemClock.elapsedRealtime()
        linkNo.merge(d.address, 1, Int::plus)
        toldChanged.remove(d.address)
        WakeAlarm.set(app, "hello-wait", SilentLinkCore.SILENT_MS) { silentLink()?.let { helpSilent(it) } }
    }

    @Volatile private var noHelloSince = 0L

    /**
     * The paired phone's Bluetooth link is up and the phone doesn't say Hello, tick after tick: the phone shows
     * "connecting" meanwhile and nothing works over Bluetooth. A phone sat like that for three minutes after its host
     * updated itself, and the host's log held nothing of those minutes (11 Nov 2026). So the host says so in its log,
     * with what it knows of the link. [d]: the silent link, null when none.
     */
    private fun watchSilent(d: BluetoothDevice?) {
        val now = SystemClock.elapsedRealtime()
        val bond = d?.let { bondOf(it) }
        if (d == null || pairingOpen() || bond == BluetoothDevice.BOND_BONDING) {
            noHelloSince = 0
            return
        }
        if (noHelloSince == 0L) {
            noHelloSince = now
            return
        }
        val s = (now - noHelloSince) / 1000
        if (s < 90) return
        val subscribed = ble.subscribers().any { it.address == d.address }
        Log.w(
            TAG,
            "link ${d.address} has been up for $s s without a Hello (bond $bond, " +
                "subscribed $subscribed, dropped once ${d.address in droppedOnce})",
        )
        Diag.event(
            "link_no_hello",
            org.json
                .JSONObject()
                .put("what", "bluetooth")
                .put("seconds", s)
                .put("bond", bond)
                .put("subscribed", subscribed)
                .put("dropped_once", d.address in droppedOnce)
                // Whether our service moved in the table since this phone last used it, and what was tried
                .put("place", ble.serviceHandle)
                .put("place_at_hello", ble.handleAtHello)
                .put("tried", silentSteps[d.address]?.first?.wire ?: "nothing")
                // What Android said of this phone's links and bond in the last ten minutes
                .put("steps", org.json.JSONArray(PairWatch.steps())),
        )
    }

    private fun serving(d: BluetoothDevice): Boolean = links[d.address]?.channel?.serving == true

    private fun askForHello(d: BluetoothDevice) {
        Log.i(TAG, "link ${d.address} is up without a session: asking for a Hello")
        seenAt.putIfAbsent(d.address, SystemClock.elapsedRealtime()) // a link that outlived this app's restart
        sendNoSession(d)
        // After an app restart the phone's subscription belongs to the old process: our request may never reach it
        // (18 Oct, after a self-update: 3 min of silence). No Hello in [SilentLinkCore.SILENT_MS]: the silent link's steps.
        // By alarm, not by the main thread's timer: that one stops while the host sleeps, and a host that restarts in
        // a drawer goes back to sleep at once (11 Nov 2026).
        if (d.address in toldChanged || WakeAlarm.pending("hello-wait")) return // this connection had its steps, or they are due
        WakeAlarm.set(app, "hello-wait", SilentLinkCore.SILENT_MS) { silentLink()?.let { helpSilent(it) } }
    }

    private fun sendNoSession(d: BluetoothDevice) {
        val link = links.getOrPut(d.address) { Link.Ble(d, ble) }
        link.channel.reset(WireFault.NO_SESSION)
        link.kick()
    }

    private fun silentFor(d: BluetoothDevice): Long =
        (SystemClock.elapsedRealtime() - (seenAt[d.address] ?: SystemClock.elapsedRealtime())) / 1000

    private fun stillSilent(d: BluetoothDevice): Boolean =
        SilentLinkCore.mayHelp(silentLink()?.address == d.address, pairingOpen(), bondOf(d) == BluetoothDevice.BOND_BONDED)

    /**
     * The paired phone's link has been up for [SilentLinkCore.SILENT_MS] without a Hello. In order, each only if the
     * one before brought no Hello:
     * 1. Tell the phone our services changed ([BleLink.tellServicesChanged]), once per connection: a phone using an
     *    old copy of the table reads it again and says Hello. Nothing is disconnected.
     * 2. [SilentLinkCore.SILENT_MS] later, drop the link so it reconnects fresh.
     * 3. 3 s after that, switch Bluetooth off and on (never in a call): the phone owns the link (it's the central),
     *    cancelConnection rarely drops it, and a locked iPhone's app then hears nothing for minutes. A real disconnect
     *    is one its system always delivers.
     * 2 and 3 run once until the phone's next Hello over Bluetooth, not every minute and not once in this app's life.
     */
    private fun helpSilent(d: BluetoothDevice) {
        if (!stillSilent(d)) return
        if (toldChanged.add(d.address)) {
            sendNoSession(d) // a phone that only has to say Hello again answers this at once
            val told = ble.tellServicesChanged()
            val step = if (told) SilentLinkCore.Step.SERVICES_CHANGED else SilentLinkCore.Step.SERVICES_CHANGED_REFUSED
            silentSteps[d.address] = step to (linkNo[d.address] ?: 0)
            Log.i(
                TAG,
                "no Hello from ${d.address} ${silentFor(d)} s after its link came up: telling it our services " +
                    "changed (ours is at place ${ble.serviceHandle}, at ${ble.handleAtHello} when it last said Hello)" +
                    if (told) "" else ": Android refused",
            )
        }
        if (!droppedOnce.add(d.address)) return // once until its next Hello, not every minute
        WakeAlarm.set(app, "hello-drop", SilentLinkCore.SILENT_MS) { dropSilentLink(d) }
    }

    /**
     * The paired phone said Hello over Bluetooth: its link serves. The next silent one gets every step again, and a
     * Hello that followed a step says which (link_recovered).
     */
    private fun saidHello(address: String) {
        droppedOnce.remove(address)
        val step = silentSteps.remove(address)
        val before = ble.handleAtHello
        ble.handleAtHello = ble.serviceHandle
        val after = SilentLinkCore.recoveredBy(step?.first, step?.second ?: 0, linkNo[address] ?: 0) ?: return
        val s = (SystemClock.elapsedRealtime() - (seenAt[address] ?: SystemClock.elapsedRealtime())) / 1000
        Log.i(TAG, "Hello from $address after: ${after.wire} ($s s after its link came up)")
        Diag.event(
            "link_recovered",
            org.json
                .JSONObject()
                .put("what", after.wire)
                .put("seconds", s)
                .put("place", ble.serviceHandle)
                .put("place_at_hello", before),
            withLog = false,
        )
    }

    /** The device's bond state; -1 when it can't be read (no BLUETOOTH_CONNECT, or the stack refused). */
    private fun bondOf(d: BluetoothDevice): Int {
        if (app.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return -1
        }
        return runCatching { d.bondState }.getOrDefault(-1)
    }

    /** Never during pairing: a new phone may be in its system's pairing dialog. */
    private fun dropSilentLink(d: BluetoothDevice) {
        if (!stillSilent(d)) return
        Log.i(TAG, "still no Hello from ${d.address} after ${silentFor(d)} s: dropping the link so it reconnects fresh")
        silentSteps[d.address] = SilentLinkCore.Step.DROP to (linkNo[d.address] ?: 0)
        ble.disconnect(d)
        // The phone owns the link (it's the central): cancelConnection rarely drops it, and a locked iPhone's app then
        // hears nothing for minutes (19 Oct, after a self-update: 170 s+, reproduced). Switching our Bluetooth off and
        // on is a real disconnect, which its system always delivers: Hello within 3 s. Never in a call.
        WakeAlarm.set(app, "hello-reset", 3000) {
            if (!serving(d) && ble.connectedDevices().any { it.address == d.address } && !CallRegistry.live()) resetForSilent(d)
        }
    }

    /** The silent link's last step: a Bluetooth reset, except where a restart drops the pairing ([PairWatch.restartDropsBond]). */
    private fun resetForSilent(d: BluetoothDevice) {
        val step = SilentLinkCore.resetStep(PairWatch.restartDropsBond())
        silentSteps[d.address] = step to (linkNo[d.address] ?: 0)
        if (step == SilentLinkCore.Step.NO_RESET) {
            Log.i(TAG, "link ${d.address} still up without a Hello: no Bluetooth reset (a restart would drop this phone's pairing)")
            return
        }
        Log.i(TAG, "link ${d.address} still up without a Hello: resetting Bluetooth so the phone reconnects")
        // Detached: if this app dies in those 2 s, Bluetooth must still come back on
        Root.background("setsid sh -c 'svc bluetooth disable; sleep 2; svc bluetooth enable' </dev/null >/dev/null 2>&1 &")
    }

    // ------------------------------------------------------------- the minute's tick

    /**
     * An idle link carries one CREDIT a minute from each side, and that is all that keeps it alive (SPEC.md "CREDIT").
     * It is the phone's wake-up call too. The main thread's timer stops while the host is in deep sleep, so an alarm
     * allowed while idle runs the tick then: every minute while a phone is on Bluetooth, else every few minutes.
     */
    @Volatile private var lastTickAt = 0L
    private var ticks = 0
    private const val FULL_READ_TICKS = 10

    private fun heartbeat() {
        if (SystemClock.elapsedRealtime() - lastTickAt >= TICK_MS - 2_000L) {
            main.removeCallbacks(tick)
            tick.run()
        }
        scheduleHeartbeat()
    }

    private fun scheduleHeartbeat() = WakeAlarm.set(app, "heartbeat", if (bleNear()) TICK_MS else HEARTBEAT_IDLE_MS, ::heartbeat)

    private val tick =
        object : Runnable {
            override fun run() {
                lastTickAt = SystemClock.elapsedRealtime()
                // Each step on its own: one that throws (Android's system process dying under a role question took the
                // whole app down) must not stop the others, nor the next tick
                Bg.guard("tick: hello") { askForHello() }
                Bg.guard("tick: links") {
                    links.values.filter { it.channel.serving }.forEach(::keepOrAsk)
                    if (Link.Internet.channel.serving) Link.Internet.kick()
                    lanLinks.values.filter { it.channel.serving }.forEach { if (it.channel.silent()) it.drop() else it.kick() }
                }
                Bg.guard("tick: link signal") { if (::ble.isInitialized) ble.lookAtSignal() }
                Bg.guard("tick: Wi-Fi rule") { HostWifi.evaluate("tick") }
                Bg.guard("tick: roles") { guardSmsRole(); guardDialerRole() }
                Bg.guard("tick: self-repair") { Onboarding.selfHeal(app) }
                Bg.guard("tick: reports") { Diag.retry() } // reports queued while offline
                Bg.guard("tick: daemon") {
                    if (Box.blocksPowerKey) Daemon.powerKey(true) // the daemon's dead-man: an unconfirmed block lapses in 15 min
                    // The level Android shows, for the charge limit: the daemon goes by the lower of this and the kernel's own
                    val level =
                        app
                            .getSystemService(android.os.BatteryManager::class.java)
                            ?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
                    if (level in 0..100) Daemon.battery(level)
                }
                // A change no part reported: everything is read again now and then, and only what differs is sent
                Bg.guard("tick: full read") { if (++ticks % FULL_READ_TICKS == 0) touch(*HostState.ALL.toIntArray()) }
                main.postDelayed(this, TICK_MS)
            }
        }

    /** A served link gets its idle CREDIT; one that has been silent too long is asked for a Hello instead. */
    private fun keepOrAsk(link: Link.Ble) {
        if (!link.channel.silent()) return link.kick()
        Log.w(TAG, "link ${link.id}: no frame for ${Wire.DEAD_MS / 1000} s, asking for a Hello")
        link.channel.reset(WireFault.NO_SESSION)
        link.kick()
    }

    // ------------------------------------------------------------- the hotspot switch

    private val hotspotGroups = intArrayOf(StateBook.HOTSPOT, StateBook.HOTSPOT_CLIENTS)

    /**
     * SetHotspot from the phone. on = false with [offWhenUnusedS] > 0: the host keeps the "off once unused"
     * timer. [done] hears CODE_OK or why it didn't happen.
     */
    internal fun switchHotspot(
        on: Boolean,
        offWhenUnusedS: Int,
        done: (Code) -> Unit,
    ) {
        if (!on && offWhenUnusedS > 0) {
            Hotspot.offWhenUnused(app, offWhenUnusedS)
            return done(Code.CODE_OK)
        }
        Hotspot.cancelOffWhenUnused()
        // Starting the hotspot can take the host off Wi-Fi, which may carry this internet call (18 Oct).
        if (on && !bleNear() && CallRegistry.live()) return done(Code.CODE_IN_CALL)
        HotspotPause.userSwitched(on) // the user's switch wins over a call pause
        HostState.hotspotFailed = false
        Hotspot.set(app, on) { ok, detail ->
            if (!ok) {
                if (on) HostState.hotspotFailed = true
                Log.w(TAG, "hotspot switch: $detail")
            }
            done(if (ok) Code.CODE_OK else Code.CODE_FAILED)
            // The AP state change itself reports the hotspot (Hotspot.watch); this catches a settle without one.
            touchLater(1500, *hotspotGroups)
        }
        touch(*hotspotGroups, delayMs = 0) // "starting" / off right away, not after the AP settles
        // A start Android accepted can still die before the AP is up (no state change then): end "starting"
        // as soon as its 15 s window closes.
        if (on) touchLater(15_500, *hotspotGroups)
    }
}

object BuildConfigInfo {
    fun version(ctx: Context): String = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
}
