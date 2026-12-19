// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import com.google.protobuf.ByteString
import com.keremgok.hermessim.host.wire.StateBook
import com.keremgok.hermessim.wire.Code
import com.keremgok.hermessim.wire.HotspotSecret
import com.keremgok.hermessim.wire.LanKey
import com.keremgok.hermessim.wire.LineLockNow
import com.keremgok.hermessim.wire.LogPart
import com.keremgok.hermessim.wire.Request
import com.keremgok.hermessim.wire.SetHotspotSetup
import com.keremgok.hermessim.wire.SetLine
import com.keremgok.hermessim.wire.TextQueued
import com.keremgok.hermessim.wire.UssdAnswer

/**
 * The requests of the phone that is served (protocol/v2/SPEC.md "Requests"). Each request has
 * one handler, and each handler answers exactly once (GetLog: once per part), at once or when the phone system has
 * answered. Main thread.
 */
object Requests {
    private const val TAG = "HermesSimHost"
    private lateinit var app: Context
    private lateinit var main: Handler

    private val lineGroups = intArrayOf(StateBook.LINES, StateBook.SIGNAL, StateBook.NETWORK)

    private val handlers: Map<Request.OpCase, (Ask) -> Unit> =
        mapOf(
            Request.OpCase.GET_STATE to ::getState,
            Request.OpCase.DIAL to ::dial,
            Request.OpCase.CALL_CONTROL to ::callControl,
            Request.OpCase.SEND_TONES to ::sendTones,
            Request.OpCase.SEND_TEXT to ::sendText,
            Request.OpCase.SCHEDULE_TEXT to ::scheduleText,
            Request.OpCase.CANCEL_SCHEDULED to ::cancelScheduled,
            Request.OpCase.RUN_USSD to ::runUssd,
            Request.OpCase.SET_LINE to ::setLine,
            Request.OpCase.UNLOCK_LINE to ::unlockLine,
            Request.OpCase.SET_DATA_LINE to ::setDataLine,
            Request.OpCase.SET_HOTSPOT to ::setHotspot,
            Request.OpCase.SET_HOTSPOT_SETUP to ::setHotspotSetup,
            Request.OpCase.SET_HOTSPOT_CLIENT to ::setHotspotClient,
            Request.OpCase.GET_HOTSPOT_SECRET to ::getHotspotSecret,
            Request.OpCase.SET_MOBILE_DATA to ::setMobileData,
            Request.OpCase.SET_HOST_WIFI to ::setHostWifi,
            Request.OpCase.SAVE_WIFI to ::saveWifi,
            Request.OpCase.FORGET_WIFI to ::forgetWifi,
            Request.OpCase.SCAN_WIFI to ::scanWifi,
            Request.OpCase.SET_BOX to ::setBox,
            Request.OpCase.SET_CALL_RULES to ::setCallRules,
            Request.OpCase.HOST_ACTION to ::hostAction,
            Request.OpCase.UPDATE_CONTROL to ::updateControl,
            Request.OpCase.GET_LOG to ::getLog,
            Request.OpCase.SET_REMOTE to ::setRemote,
            Request.OpCase.SET_PUSH_KEY to ::setPushKey,
            Request.OpCase.GET_LAN_KEY to ::getLanKey,
            Request.OpCase.OPEN_AUDIO_PATH to ::openAudioPath,
            Request.OpCase.CLOSE_AUDIO_PATH to ::closeAudioPath,
            Request.OpCase.AUDIO_REPORT to ::audioReport,
            Request.OpCase.CALL_TEST_CHECK to ::callTestCheck,
            Request.OpCase.CALL_TEST_VERDICT to ::callTestVerdict,
            Request.OpCase.FORGET_HOST to ::forgetHost,
        )

    fun handle(
        ctx: Context,
        handler: Handler,
        link: Link,
        req: Request,
    ) {
        app = ctx
        main = handler
        // Asked again after a resume: the same reply, and nothing runs twice.
        link.channel.replies
            .find(req.id)
            ?.let { return Relay.resend(link, it, req.opCase) }
        if (!link.running.add(req.id)) return // still running: its reply follows
        val ask = Ask(link, req, link.channel.sessionId)
        val refusal = refusal(link, req)
        if (refusal != null) return ask.answer(refusal)
        (handlers[req.opCase] ?: ::unknown)(ask)
    }

    private fun refusal(
        link: Link,
        req: Request,
    ): Code? =
        RequestRules.refusal(req, link.kind)
            ?: RequestRules.voiceRefusal(req, VoiceGate.fullVoice, Daemon.hasProfile())
            // Test rig running (adb override): the real phone's switches would fight the scenario.
            ?: Code.CODE_NOT_ALLOWED.takeIf { HostWifi.clientOverride != null && req.opCase in RequestRules.heldByRig }

    private fun unknown(a: Ask) = a.answer(Code.CODE_UNKNOWN_REQUEST)

    private fun getState(a: Ask) {
        Relay.sendState(a.link, a.req.getState.groupsList)
        a.ok()
    }

    // ------------------------------------------------------------- calls and texts

    private fun dial(a: Ask) =
        with(a.req.dial) {
            a.answer(CallRegistry.dial(number, if (hasLine()) line else -1, CallCore.refText(clientRef), test))
        }

    private fun callControl(a: Ask) = with(a.req.callControl) { a.answer(CallRegistry.control(call, verb, clientRef)) }

    private fun sendTones(a: Ask) = with(a.req.sendTones) { a.answer(CallRegistry.tones(call, digits)) }

    private fun sendText(a: Ask) =
        with(a.req.sendText) {
            val (code, seq) = SmsSender.sendFromPeer(app, CallCore.refText(clientRef), to, body, if (hasLine()) line else -1)
            a.answer(code) { reply -> if (code == Code.CODE_OK) reply.setText(TextQueued.newBuilder().setText(seq)) }
        }

    private fun scheduleText(a: Ask) {
        val refusal = ScheduledTexts.add(a.req.scheduleText) ?: return a.ok()
        if (refusal.arg != 0L) a.answer(refusal.code, refusal.arg) else a.answer(refusal.code)
    }

    /** An unknown ref is CODE_OK too: that text already went out. */
    private fun cancelScheduled(a: Ask) = a.answer(ScheduledTexts.cancel(a.req.cancelScheduled))

    private fun runUssd(a: Ask) =
        with(a.req.runUssd) {
            Ussd.run(app, if (hasLine()) line else -1, code, main) { result, text ->
                a.answer(result) { reply -> reply.setUssd(UssdAnswer.newBuilder().setText(text)) }
            }
        }

    // ------------------------------------------------------------- lines

    private fun setLine(a: Ask) {
        val s = a.req.setLine
        val code =
            when (s.settingCase) {
                SetLine.SettingCase.ENABLED -> Sims.setEnabled(app, s.line, s.enabled)
                SetLine.SettingCase.ROAMING -> Sims.setRoaming(app, s.line, s.roaming)
                SetLine.SettingCase.CEILING -> Sims.setCeiling(app, s.line, s.ceiling, CallRegistry.anyCall())
                else -> Code.CODE_BAD_VALUE
            }
        a.answer(code)
        settle(1500, 6000) // a SIM switched on or off takes a few seconds to settle
    }

    private fun unlockLine(a: Ask) =
        with(a.req.unlockLine) {
            Sims.unlock(app, line, pin, puk) { r ->
                val lock = LineLockNow.newBuilder().setLock(r.lock)
                if (r.attemptsLeft >= 0) lock.triesLeft = r.attemptsLeft
                if (r.ok) {
                    a.answer(Code.CODE_OK) { it.setLineLock(lock) }
                } else {
                    a.answer(Code.CODE_WRONG_PIN, r.attemptsLeft.toLong()) { it.setLineLock(lock) }
                }
                settle(2000, 8000) // the SIM loads, then registers
            }
        }

    private fun setDataLine(a: Ask) {
        a.answer(Sims.setDataLine(app, a.req.setDataLine.line))
        settle(1500, 6000)
    }

    private fun settle(vararg afterMs: Long) = afterMs.forEach { Relay.touchLater(it, *lineGroups) }

    // ------------------------------------------------------------- hotspot

    private fun setHotspot(a: Ask) =
        with(a.req.setHotspot) {
            Log.i(TAG, "hotspot ${if (on) "on" else "off"} asked by the phone's app (${a.how()})")
            Relay.switchHotspot(on, offWhenUnusedS, a::answer)
        }

    /**
     * The month limit and the call pause are the host's own settings; the rest is saved in the phone's hotspot. The
     * name is the host's name: Bluetooth takes it too ([HostName]).
     */
    private fun setHotspotSetup(a: Ask) {
        val name = HostNameCore.requested(a.req.setHotspotSetup)
        if (name != null && name !is BtName.Check.Ok) return a.answer(Code.CODE_BAD_VALUE, SetHotspotSetup.NAME_FIELD_NUMBER.toLong())
        val s = withName(a.req.setHotspotSetup, name)
        hostRefusal(s)?.let { (code, args) -> return a.answer(code, *args) }
        val (wanted, radio) = radioChange(s)
        if (radio) HotspotCore.refusal(wanted)?.let { (code, field) -> return a.answer(code, field.toLong()) }
        // Checked whole: now the name goes to Bluetooth; the hotspot takes it below, in the same save as the rest
        if (name is BtName.Check.Ok && !rename(name.name, hotspotSaved = radio)) return a.answer(Code.CODE_FAILED)
        saveHostSettings(s)
        Relay.touch(StateBook.HOTSPOT)
        if (!radio) return a.ok() // a running hotspot is not started again for these
        Hotspot.configure(app, wanted) { code ->
            a.answer(code)
            Relay.touchLater(1500, StateBook.HOTSPOT)
        }
    }

    /** [s] with the checked host [name] in place of the one asked for. */
    private fun withName(
        s: SetHotspotSetup,
        name: BtName.Check?,
    ): SetHotspotSetup = (name as? BtName.Check.Ok)?.let { s.toBuilder().setName(it.name).build() } ?: s

    /** The hotspot settings [s] leads to, and whether they change the phone's own hotspot. */
    private fun radioChange(s: SetHotspotSetup): Pair<ApWanted, Boolean> {
        val now = Hotspot.info(app)
        val wanted = HotspotCore.wanted(now, s)
        return wanted to (HotspotCore.touchesRadio(s) && wanted != HotspotCore.wanted(now, SetHotspotSetup.getDefaultInstance()))
    }

    /** Why the host's own settings in [s] are refused (the code and its arguments), or null. */
    private fun hostRefusal(s: SetHotspotSetup): Pair<Code, LongArray>? =
        when {
            // Pausing during calls is only for hosts whose hotspot can only use 2.4 GHz
            s.hasPauseInCalls() && s.pauseInCalls && !Hotspot.callPauseOffered(app) -> Code.CODE_NOT_OFFERED to LongArray(0)

            s.hasWatch() && !WatchSettings.valid(s.watch) -> Code.CODE_BAD_VALUE to longArrayOf(SetHotspotSetup.WATCH_FIELD_NUMBER.toLong())

            else -> null
        }

    /** The month limit, the call pause and the watch: the host's own settings, not the phone's hotspot. */
    private fun saveHostSettings(s: SetHotspotSetup) {
        if (s.hasMonthLimitBytes() &&
            DataLimit.set(s.monthLimitBytes)
        ) {
            Log.i(TAG, "hotspot month limit ${s.monthLimitBytes / 1_000_000} MB")
        }
        if (s.hasPauseInCalls()) HotspotPause.setSetting(s.pauseInCalls)
        if (s.hasWatch()) HotspotWatch.setSetting(s.watch)
    }

    /**
     * Gives Bluetooth the host's [name]; false when Android refused it. [hotspotSaved]: the request saves the hotspot
     * with the name itself. Otherwise the hotspot follows the Bluetooth name ([HostName.changed]), also when only the
     * hotspot still carried another one.
     */
    private fun rename(
        name: String,
        hotspotSaved: Boolean,
    ): Boolean {
        if (name != HostName.current(app)) return HostName.set(app, name)
        if (!hotspotSaved) HostName.changed(app)
        return true
    }

    private fun setHotspotClient(a: Ask) =
        with(a.req.setHotspotClient) {
            val address = ApClient.text(mac.toByteArray())
            when {
                address.isEmpty() -> a.answer(Code.CODE_BAD_VALUE, 1)
                HotspotGuard.set(address, blocked, name) -> a.ok()
                else -> a.answer(Code.CODE_LIMIT_REACHED, HotspotGuardCore.MAX_BLOCKED.toLong())
            }
        }

    private fun getHotspotSecret(a: Ask) =
        a.answer(Code.CODE_OK) { reply ->
            reply.setHotspotSecret(HotspotSecret.newBuilder().setPassphrase(Hotspot.info(app).passphrase))
        }

    // ------------------------------------------------------------- host settings

    private fun setMobileData(a: Ask) {
        Log.i(TAG, "mobile data ${if (a.req.setMobileData.on) "on" else "off"} asked by the phone's app (${a.how()})")
        a.answer(if (MobileData.set(app, a.req.setMobileData.on)) Code.CODE_OK else Code.CODE_FAILED)
        Relay.touchLater(1500, StateBook.NETWORK)
    }

    private fun setHostWifi(a: Ask) {
        HostWifi.setUseWhenAway(a.req.setHostWifi.useWhenAway, remote = a.link.kind == LinkKind.INTERNET)
        a.ok()
    }

    private fun scanWifi(a: Ask) = HostWifi.scan { list, code -> a.answer(code) { reply -> list?.let(reply::setWifiList) } }

    private fun saveWifi(a: Ask) =
        HostWifi.add(a.req.saveWifi.name, a.req.saveWifi.passphrase) { code ->
            a.answer(code)
            Relay.touch(StateBook.WIFI, StateBook.NETWORK)
        }

    private fun forgetWifi(a: Ask) =
        HostWifi.forget(a.req.forgetWifi.id) {
            a.ok()
            Relay.touch(StateBook.WIFI)
        }

    private fun setBox(a: Ask) {
        val s = a.req.setBox
        if (s.hasChargeLimit()) Box.setChargeLimit(s.chargeLimit)
        if (s.hasBoxMode()) {
            Log.i(TAG, "box mode ${if (s.boxMode) "on" else "off"} asked by the phone's app (${a.how()})")
            Box.set(s.boxMode)
        }
        a.ok()
        Relay.touchLater(1500, StateBook.POWER, *lineGroups)
    }

    private fun setCallRules(a: Ask) =
        a.req.setCallRules.rules.let(CallRuleStore::set).also {
            a.ok()
            Relay.touch(StateBook.RULES)
        }

    private fun hostAction(a: Ask) {
        Log.i(TAG, "${a.req.hostAction.verb} asked by the phone's app (${a.how()})")
        HostActions.run(app, a.req.hostAction.verb, main) { code -> a.answer(code) }
    }

    /**
     * The link a request came over, for the log lines of the switches a phone flips: a host whose box mode went off and
     * on every five minutes, and one whose hotspot restarted by hand, had no line that said who asked.
     */
    private fun Ask.how(): String =
        when (link.kind) {
            LinkKind.BLUETOOTH -> "Bluetooth"
            LinkKind.LAN -> "the local network"
            else -> "internet"
        }

    private fun updateControl(a: Ask) {
        Updater.action(a.req.updateControl.verb) { code, fault ->
            if (code == Code.CODE_UPDATE_FAILED) a.answer(code, fault.number.toLong()) else a.answer(code)
            Relay.touch(StateBook.UPDATE)
        }
    }

    /**
     * The host's scrubbed log and facts, in parts. The phone waits a limited time for it, so the log is read with
     * the short root timeouts ([Diag.recentLog] fast).
     */
    private fun getLog(a: Ask) =
        Thread {
            val t0 = SystemClock.elapsedRealtime()
            val max = a.req.getLog.maxBytes
            val log = Diag.recentLog(if (max in 1..32_000) max else 16_000, fast = true)
            val facts =
                Diag
                    .facts("event")
                    .apply {
                        remove("install_id")
                        remove("kind")
                        Compat.bleCaps(app)?.let { put("ble", it) }
                        CallAudioCheck.lastForReport()?.let { put("last_call", it) } // the last call's audio numbers, poor or not
                    }.toString()
            val parts = utf8Chunks(log, 2_800).ifEmpty { listOf("") }
            parts.forEachIndexed { i, chunk ->
                val part = LogPart.newBuilder().setText(chunk).setLast(i == parts.lastIndex)
                if (i == 0) part.factsJson = facts
                a.answer(Code.CODE_OK) { it.setLog(part) }
            }
            Log.i(
                TAG,
                "log sent to the phone: ${log.length} chars in ${parts.size} parts, ready after ${SystemClock.elapsedRealtime() - t0} ms",
            )
        }.start()

    // ------------------------------------------------------------- internet mode

    private fun setRemote(a: Ask) =
        with(a.req.setRemote) {
            if (on && roomKey.size() != 32) return@with a.answer(Code.CODE_BAD_VALUE, 2)
            RemoteLink.configure(on, roomKey.toByteArray())
            a.ok()
            Relay.touchLater(500, StateBook.REMOTE)
        }

    private fun setPushKey(a: Ask) {
        val key =
            a.req.setPushKey.key
                .toByteArray()
        if (key.isNotEmpty() && key.size != 32) return a.answer(Code.CODE_BAD_VALUE, 1)
        Push.setKey(key)
        a.ok()
        Relay.touchLater(300, StateBook.REMOTE)
    }

    private fun getLanKey(a: Ask) {
        val (key, service) = Relay.lanKey(a.link) ?: return a.answer(Code.CODE_NOT_PAIRED)
        a.answer(
            Code.CODE_OK,
        ) {
            it.setLanKey(
                LanKey
                    .newBuilder()
                    .setKey(ByteString.copyFrom(key))
                    .setService(service)
                    .setPort(LanLink.port),
            )
        }
    }

    private fun openAudioPath(a: Ask) {
        val o = a.req.openAudioPath
        AudioPathCore.refusal(o)?.let { (code, field) -> return a.answer(code, field.toLong()) }
        InternetPath.open(
            app,
            o,
            standby = StandbyCore.phoneFollows(a.link.features),
            opened = { code, path -> a.answer(code) { reply -> path?.let(reply::setAudioPath) } },
            closed = { Relay.audioPathClosed() },
        )
    }

    private fun closeAudioPath(a: Ask) {
        InternetPath.close("the phone closed it")
        a.ok()
    }

    /** The phone's numbers set the daemon's expected loss; the answer is the host's numbers since the last report. */
    private fun audioReport(a: Ask) {
        AudioPathCore.loss(a.req.audioReport)?.let(Daemon::loss)
        Daemon.query("AUDIO?") { reply -> a.answer(Code.CODE_OK) { it.setAudioReport(AudioRouter.report(reply)) } }
    }

    // ------------------------------------------------------------- the call test

    private fun callTestCheck(a: Ask) {
        VoiceGate.check { reading -> a.answer(Code.CODE_OK) { it.setCallTest(reading) } }
    }

    private fun callTestVerdict(a: Ask) {
        val verdict = a.req.callTestVerdict
        val fault = VoiceGate.verdict(verdict)
        VoiceGate.report(verdict, fault)
        if (fault == null) a.ok() else a.answer(Code.CODE_CALL_TEST_FAILED, fault.number.toLong())
        Relay.touch(StateBook.VOICE, StateBook.HOTSPOT_LIMITS)
    }

    // ------------------------------------------------------------- the end of the pairing

    private fun forgetHost(a: Ask) {
        a.ok() // the phone waits for this
        Relay.forgetPhone(a.link)
    }
}
