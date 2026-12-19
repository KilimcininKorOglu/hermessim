// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertisingSetCallback
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.keremgok.hermessim.host.SetupStyle.BODY_SP
import com.keremgok.hermessim.host.SetupStyle.BUTTON_DP
import com.keremgok.hermessim.host.SetupStyle.CAPTION_SP
import com.keremgok.hermessim.host.SetupStyle.CARD_TITLE_SP
import com.keremgok.hermessim.host.SetupStyle.CODE_SP
import com.keremgok.hermessim.host.SetupStyle.L
import com.keremgok.hermessim.host.SetupStyle.LOGO_DP
import com.keremgok.hermessim.host.SetupStyle.M
import com.keremgok.hermessim.host.SetupStyle.S
import com.keremgok.hermessim.host.SetupStyle.TITLE_SP
import com.keremgok.hermessim.host.SetupStyle.XL
import com.keremgok.hermessim.host.SetupStyle.XS
import com.keremgok.hermessim.wire.LineLock
import java.util.concurrent.Executors

/** Builds the model of one step from its card: the step number and the checks are already bound. */
private typealias SetupAt = (Int, SetupActivity.Card) -> SetupActivity.Model

/** What the steps before root read from the phone, gathered once per build so every step rule takes one argument. */
private class SetupFacts(
    val module: Onboarding.Module,
    val verdict: Compat.Verdict,
    val unlocked: Boolean,
    val unlockSupported: Boolean?,
    val magisk: Boolean,
    val ble: Boolean?,
    val root: Onboarding.Root,
) {
    val rooted get() = root == Onboarding.Root.OK
}

/** What the host steps read from the phone, gathered once per build. [other]: the button that lets another phone take over. */
private class HostFacts(
    val daemon: DaemonHealth.Verdict,
    val privMissing: List<String>,
    val runtimeMissing: List<String>,
    val sms: Boolean,
    val dialer: Boolean,
    val battery: Boolean,
    val silent: Boolean,
    val bt: android.bluetooth.BluetoothAdapter?,
    val paired: String?,
    val sims: List<SimLine>,
    val locked: Boolean,
    val fixing: Boolean,
    val pairing: Boolean,
    val other: SetupActivity.Btn?,
) {
    val btOn get() = bt?.isEnabled == true
    val permsOk get() = runtimeMissing.isEmpty() && sms && dialer && battery && silent
    val daemonOk get() = daemon == DaemonHealth.Verdict.UP
}

/**
 * The host app's only screen: the setup journey, one step at a time. Two modes, one APK:
 *  - before root (installed as a normal app): can this phone be a host, unlock, root, install the module, restart;
 *  - host (installed by the module as a system app): health (fixed in place as root), pairing, then "continue on
 *    your iPhone" (call test, box mode), and done. Also shown after the box-mode escape gesture.
 * The journey's state lives in [Onboarding] (process-level); this screen gathers facts off the main thread every 2 s
 * while visible, derives one [Model] and redraws only when it changes (no flicker, TalkBack focus kept).
 */
class SetupActivity : Activity() {
    // Internal, not private: the debug build's SetupDemo builds every state from them.
    internal enum class Mark { OK, WARN, FAIL, WAIT }

    internal data class Check(
        val title: String,
        val mark: Mark,
        val detail: String,
    )

    internal enum class Act {
        CHECK_ROOT,
        INSTALL,
        RESTART,
        REINSTALL,
        DEV_OPTIONS,
        MAGISK_GUIDE,
        FIX,
        OPEN_PAIRING,
        FORGET_PHONE,
        LOCK_SETTINGS,
        OPEN_MAGISK,
        RETIRE,
        RETIRE_DISMISS,
        INTRO_START,
    }

    internal data class Btn(
        val label: String,
        val act: Act?,
        val enabled: Boolean = true,
    )

    internal data class Card(
        val title: String,
        val body: String,
        val mark: Mark,
        val primary: Btn? = null,
        val secondary: Btn? = null,
        val countdown: Boolean = false,
    )

    // [report]: part of the model so its progress redraws the screen, also after a rotation
    // [btName]: the host's Bluetooth name (null before root), so a rename redraws its card
    internal data class Model(
        val subtitle: String,
        val step: Int,
        val steps: Int,
        val card: Card,
        val checks: List<Check>,
        val report: Diag.Report = Diag.report,
        val btName: String? = null,
    )

    /** A fixed state from the debug build's SetupDemo (`--es demo <state>`); always null in a release build. */
    private val demo: String? by lazy { SetupDemo.key(intent) }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "setup-facts").apply { isDaemon = true } }

    @Volatile private var resumed = false

    @Volatile private var health = DaemonHealth.UNKNOWN

    @Volatile private var module = Onboarding.Module.UNKNOWN

    @Volatile private var moduleAt = 0L // module() is a root call: at most every MODULE_MS
    private val building =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    @Volatile private var buildFails = 0
    private val createdAt = android.os.SystemClock.elapsedRealtime()
    private var host = false
    private var shown: Model? = null
    private var countdown: TextView? = null
    private var pairCode: TextView? = null // the large code above the countdown, while a code is shown
    private var pairLabel: TextView? = null
    private var retireStatus: TextView? = null // the removal's progress screen, while it is up
    private var batteryCare: LinearLayout? = null // created once; re-added after every model redraw
    private var batteryTarget: TextView? = null
    private var batteryBand: TextView? = null
    private var batterySeek: SeekBar? = null
    private lateinit var root: LinearLayout
    private lateinit var c: Palette

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        host = Compat.isHostInstalled(this)
        Diag.milestone("setup_opened", org.json.JSONObject().put("host_installed", host))
        if (host) startForegroundService(Intent(this, HostService::class.java)) // normally started by the module
        Api.refreshSupportTable(this)
        // Shown straight after the escape gesture: over the lock screen, which is dismissed if it has no PIN.
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        getSystemService(KeyguardManager::class.java).requestDismissKeyguard(this, null)
        c = Palette.of(resources.configuration)
        window.statusBarColor = c.bg
        window.navigationBarColor = c.bg
        root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(XL), dp(XL), dp(XL), dp(XL))
            }
        // No focus highlight on the scroller itself: with a keyboard it greyed the whole screen (the buttons keep theirs)
        setContentView(
            ScrollView(this).apply {
                setBackgroundColor(c.bg)
                defaultFocusHighlightEnabled = false
                addView(root)
            },
        )
        // after setContentView: the window has no decor (and no insets controller) before it
        val light = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES
        window.insetsController?.setSystemBarsAppearance(
            if (light) {
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            } else {
                0
            },
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
        // And the flags from before Android 11's controller: MIUI 12 on Android 11 does not act on the call above, and
        // the clock and icons stayed white on this screen's light background (a Redmi Note 8, 7 Dec 2026)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility.let { v ->
            val f = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            if (light) v or f else v and f.inv()
        }
        // Same header as the built screen, so nothing jumps when the first build replaces it
        root.addView(header(getString(R.string.checking)))
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Retire.changed = {
            if (resumed) {
                shown = null
                if (Retire.running) showRetire() else tick.run()
            }
        }
        tick.run()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        Retire.changed = null
        main.removeCallbacks(tick)
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
    }

    private val tick =
        object : Runnable {
            override fun run() {
                main.removeCallbacks(this)
                if (!resumed) return
                // One value for the reply and its verdict: the screen built on another thread reads both at once (DaemonHealth).
                if (host && Daemon.isStarted()) {
                    Daemon.probe { r ->
                        health = health.after(r, android.os.SystemClock.elapsedRealtime() - createdAt)
                    }
                }
                // One build at a time: a slow root call must not queue builds up behind it.
                if (building.compareAndSet(false, true)) {
                    worker.execute {
                        val m =
                            try {
                                buildModel()
                            } finally {
                                building.set(false)
                            }
                        main.post { if (resumed && m != null) show(m) }
                    }
                }
                main.postDelayed(this, 2000)
            }
        }

    /** The model, built off the main thread; a failing build is logged, and from the third failure on shown as an error card. */
    private fun buildModel(): Model? =
        try {
            model().also { buildFails = 0 }
        } catch (e: Exception) {
            Log.w("HermesSimHost", "setup screen: ${Log.getStackTraceString(e).take(600)}")
            if (++buildFails == 3) Diag.event("setup_screen_error", org.json.JSONObject().put("what", e.javaClass.simpleName))
            if (buildFails >= 3) errorModel() else null
        }

    private fun errorModel() =
        Model(
            getString(R.string.subtitle_setup),
            0,
            0,
            Card(getString(R.string.error_title), getString(R.string.error_body), Mark.FAIL),
            emptyList(),
        )

    /** The module's state, asked as root at most every 10 s (and at once after an action resets [moduleAt]). */
    private fun moduleNow(): Onboarding.Module {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - moduleAt > 10_000) {
            module = Onboarding.module()
            moduleAt = now
        }
        return module
    }

    // ------------------------------------------------------------------ the journey

    private fun model(): Model {
        demo?.let { SetupDemo.model(this, it) }?.let { return it }
        if (host && Retire.givenBack(this)) return givenBackModel()
        if (SetupIntro.shows(Onboarding.introSeen(this), Onboarding.root == Onboarding.Root.OK, host)) return introModel()
        val m = if (host) hostModel().copy(btName = btName(getSystemService(BluetoothManager::class.java).adapter)) else setupModel()
        if (Retire.failed == 0) return m
        // The removal stopped (nothing changed, or rolled back to a working host): say why, offer it again
        val body = listOfNotNull(rs(Retire.failed), if (Retire.unpaired) getString(R.string.retire_unpaired) else null)
        return m.copy(
            step = 0,
            steps = 0,
            card =
                Card(
                    getString(R.string.retire_failed_title),
                    body.joinToString("\n\n"),
                    Mark.FAIL,
                    Btn(getString(R.string.btn_retry), Act.RETIRE),
                    Btn(getString(R.string.btn_close), Act.RETIRE_DISMISS),
                ),
        )
    }

    /** The card before the steps: what this phone becomes and what root costs, until Start is pressed. */
    internal fun introModel(): Model =
        Model(
            getString(R.string.subtitle_setup),
            0,
            0,
            Card(
                getString(R.string.intro_title),
                getString(R.string.intro_body),
                Mark.OK,
                Btn(getString(R.string.btn_start), Act.INTRO_START),
            ),
            emptyList(),
        )

    /** The removal ran ([Retire.givenBack]): a restart finishes it, or, if one didn't, the root manager. No root calls. */
    private fun givenBackModel(): Model {
        val after = Retire.givenBackState(this) == Retire.Mark.State.STILL_INSTALLED
        val restart = Btn(getString(R.string.btn_restart), Act.RESTART)
        val card =
            if (after) {
                Card(
                    rs(R.string.given_back_after_title),
                    rs(R.string.given_back_after_body),
                    Mark.WARN,
                    magiskBtn() ?: restart,
                    if (magiskBtn() != null) restart else null,
                )
            } else {
                Card(getString(R.string.given_back_title), rs(R.string.given_back_body), Mark.WARN, restart, magiskBtn())
            }
        return Model(getString(R.string.subtitle_given_back), 0, 0, card, emptyList())
    }

    /** Strings that name the root manager and its menus: Magisk, APatch or KernelSU ([Compat.rootKind]). */
    internal fun rs(id: Int): String = Compat.rootKind(this).let { k -> getString(id, k.label, getString(k.modulesTab)) }

    /** The root manager's own app, when it can be opened (a hidden Magisk has another package name). */
    private fun magiskIntent(): Intent? = Compat.rootManagerIntent(this)

    private fun magiskBtn() = if (magiskIntent() != null) Btn(rs(R.string.btn_open_magisk), Act.OPEN_MAGISK) else null

    /** Before root: 1 unlock, 2 root, 3 install, 4 restart; then the host steps. The first rule that answers wins, in this order. */
    private fun setupModel(): Model {
        val rooted = Onboarding.root == Onboarding.Root.OK
        val module = if (rooted) moduleNow() else Onboarding.Module.UNKNOWN
        val boot = Compat.bootloader()
        val f =
            SetupFacts(
                module,
                Compat.verdict(this),
                boot.unlocked,
                boot.unlockSupported,
                Compat.magiskInstalled(this),
                Compat.bluetoothLe(this),
                Onboarding.root,
            )
        val checks = setupChecks(f)
        val at: SetupAt = { step, card -> Model(getString(R.string.subtitle_setup), step, 6, card, checks) }
        // Installed from the Magisk app after a failed install here: the failure no longer applies
        if (module in listOf(Onboarding.Module.PENDING_RESTART, Onboarding.Module.ENABLED_NEEDS_RESTART, Onboarding.Module.ACTIVE)) {
            Onboarding.clearInstallFailure()
        }
        return setupBlocked(f, at) ?: setupInstall(f, at) ?: setupRooted(f, at) ?: setupRootCheck(f, at) ?: setupUnlock(f, at)
    }

    private fun setupChecks(f: SetupFacts) =
        listOf(
            Check(
                getString(R.string.c_phone),
                Mark.OK,
                getString(R.string.c_phone_detail, f.verdict.name, Build.VERSION.RELEASE, Compat.soc()),
            ),
            Check(getString(R.string.c_support), tierMark(f.verdict.tier), tierText(f.verdict)),
            bootCheck(f),
            Check(rs(R.string.c_root), rootMark(f.root), rootText(f.root)),
            bluetoothLeCheck(f.ble),
        )

    private fun bootCheck(f: SetupFacts): Check {
        val text =
            when {
                f.rooted -> R.string.boot_rooted
                f.unlocked -> R.string.boot_unlocked
                else -> R.string.boot_locked
            }
        return Check(getString(R.string.c_boot), if (f.rooted || f.unlocked) Mark.OK else Mark.WARN, getString(text))
    }

    private fun rootMark(r: Onboarding.Root) =
        when (r) {
            Onboarding.Root.OK -> Mark.OK
            Onboarding.Root.CHECKING -> Mark.WAIT
            Onboarding.Root.UNKNOWN -> Mark.WARN
            else -> Mark.FAIL
        }

    private fun bluetoothLeCheck(ble: Boolean?) =
        Check(
            getString(R.string.c_bluetooth),
            when (ble) {
                true -> Mark.OK
                false -> Mark.FAIL
                null -> Mark.WARN
            },
            getString(
                when (ble) {
                    true -> R.string.ble_present
                    false -> R.string.ble_none
                    null -> R.string.ble_off
                },
            ),
        )

    /** A phone that cannot be a host at all (step 0). */
    private fun setupBlocked(
        f: SetupFacts,
        at: SetupAt,
    ): Model? =
        when {
            Onboarding.daemonAbi == null -> {
                at(0, cant(getString(R.string.cant_cpu)))
            }

            f.verdict.tier == Compat.Tier.UNSUPPORTED && !f.rooted -> {
                at(0, cant(f.verdict.note.ifEmpty { getString(R.string.cant_unsupported_generic) }))
            }

            f.ble == false -> {
                at(0, cant(getString(R.string.ble_none)))
            }

            else -> {
                null
            }
        }

    /** A module install that is running, failed, or waits for a restart (steps 3 and 4). */
    private fun setupInstall(
        f: SetupFacts,
        at: SetupAt,
    ): Model? =
        when (Onboarding.install) {
            Onboarding.Install.RESTART_PENDING -> {
                if (Onboarding.restartedSinceInstall(this)) at(4, inactive()) else at(4, restartCard())
            }

            Onboarding.Install.BUSY -> {
                at(3, installBusyCard())
            }

            Onboarding.Install.FAILED -> {
                at(
                    3,
                    if (f.rooted) {
                        installFailedCard(
                            Btn(getString(R.string.btn_retry), Act.INSTALL),
                            Btn(getString(R.string.btn_check_root), Act.CHECK_ROOT),
                        )
                    } else {
                        installFailedCard(Btn(getString(R.string.btn_check_root), Act.CHECK_ROOT), null)
                    },
                )
            }

            else -> {
                null
            }
        }

    /** Root works: restart if the module waits for one, show why it is off, or install it (steps 3 and 4). */
    private fun setupRooted(
        f: SetupFacts,
        at: SetupAt,
    ): Model? =
        when {
            !f.rooted -> {
                null
            }

            // On in Magisk but not mounted this boot (turned back on, or installed from the Magisk app): restart.
            f.module in listOf(Onboarding.Module.PENDING_RESTART, Onboarding.Module.ENABLED_NEEDS_RESTART) -> {
                at(4, restartCard(Btn(getString(R.string.btn_reinstall), Act.REINSTALL)))
            }

            f.module in listOf(Onboarding.Module.DISABLED, Onboarding.Module.REMOVING, Onboarding.Module.ACTIVE) -> {
                at(4, inactive())
            }

            else -> {
                at(3, installCard())
            }
        }

    // Root checks first: a running check, or su that answered "no" / not at all, proves more than the bootloader flag
    // (which some phones spoof).
    private fun setupRootCheck(
        f: SetupFacts,
        at: SetupAt,
    ): Model? =
        when {
            f.root == Onboarding.Root.CHECKING -> {
                at(
                    2,
                    Card(
                        getString(R.string.root_title),
                        getString(R.string.root_checking),
                        Mark.WAIT,
                        Btn(getString(R.string.btn_check_root), null, false),
                    ),
                )
            }

            f.root == Onboarding.Root.TIMEOUT || f.root == Onboarding.Root.DENIED -> {
                at(
                    2,
                    Card(
                        getString(R.string.root_title),
                        listOf(getString(R.string.root_body), rootText(f.root)).joinToString("\n\n"),
                        Mark.FAIL,
                        Btn(getString(R.string.btn_check_root), Act.CHECK_ROOT),
                        Btn(getString(R.string.btn_magisk_guide), Act.MAGISK_GUIDE),
                    ),
                )
            }

            else -> {
                null
            }
        }

    /** Not rooted yet: unlock the bootloader (step 1), or get root (step 2). */
    private fun setupUnlock(
        f: SetupFacts,
        at: SetupAt,
    ): Model =
        when {
            !f.unlocked && !f.magisk && f.unlockSupported == false -> {
                at(1, cant(getString(R.string.unlock_cant)).copy(secondary = Btn(getString(R.string.btn_check_root), Act.CHECK_ROOT)))
            }

            !f.unlocked && !f.magisk -> {
                at(
                    1,
                    Card(
                        getString(R.string.unlock_title),
                        listOf(
                            getString(R.string.unlock_body),
                            getString(unlockHint()),
                            getString(R.string.unlock_erase),
                        ).joinToString("\n\n"),
                        Mark.WARN,
                        Btn(getString(R.string.btn_dev_options), Act.DEV_OPTIONS),
                        Btn(getString(R.string.btn_check_root), Act.CHECK_ROOT),
                    ),
                )
            }

            else -> {
                at(2, rootCard(f.root))
            }
        }

    private fun rootCard(r: Onboarding.Root) =
        Card(
            getString(R.string.root_title),
            listOf(
                getString(R.string.root_body),
                if (r ==
                    Onboarding.Root.UNKNOWN
                ) {
                    ""
                } else {
                    rootText(r)
                },
            ).filter { it.isNotEmpty() }.joinToString("\n\n"),
            if (r == Onboarding.Root.UNKNOWN) Mark.WARN else Mark.FAIL,
            Btn(getString(R.string.btn_check_root), Act.CHECK_ROOT),
            Btn(getString(R.string.btn_magisk_guide), Act.MAGISK_GUIDE),
        )

    // The Magisk zip is the way to install (20 Oct 2026); this app's own copy of the module stays as a second way
    private fun installCard() =
        Card(
            getString(R.string.install_title),
            getString(R.string.install_body),
            Mark.OK,
            magiskBtn() ?: Btn(getString(R.string.btn_install_here), Act.INSTALL),
            if (magiskBtn() != null) Btn(getString(R.string.btn_install_here), Act.INSTALL) else null,
        )

    private fun installBusyCard() =
        Card(
            getString(R.string.install_title),
            getString(R.string.install_busy_body),
            Mark.WAIT,
            Btn(getString(R.string.btn_installing), null, false),
        )

    private fun installFailedCard(
        primary: Btn,
        secondary: Btn?,
    ) = Card(
        getString(R.string.install_failed_title),
        getString(R.string.install_failed_body, Onboarding.installError),
        Mark.FAIL,
        primary,
        secondary,
    )

    private fun restartCard(secondary: Btn? = null) =
        Card(
            getString(R.string.restart_title),
            getString(R.string.restart_body),
            Mark.OK,
            Btn(getString(R.string.btn_restart), Act.RESTART),
            secondary,
        )

    /** Running as the host: 5 health and pairing, 6 continue on the iPhone, then done. The first rule that answers wins. */
    private fun hostModel(): Model {
        Onboarding.hostRunning(this)
        val bt = getSystemService(BluetoothManager::class.java).adapter
        val pairing = Relay.pairingOpen()
        // A PIN/pattern/password: after a restart or power cut HermesSIM can't start until someone unlocks the phone
        // (credential-encrypted storage), which nobody can on a phone without a screen (audit, 19 Oct).
        val locked = getSystemService(KeyguardManager::class.java).isDeviceSecure
        // Paired: the owner can forget the phone and pair again (a phone passed on, a new iPhone).
        val other = if (pairing) null else Btn(getString(R.string.btn_forget_phone), Act.FORGET_PHONE)
        val f =
            HostFacts(
                health.verdict,
                Onboarding.missing(this, Onboarding.PRIVILEGED),
                Onboarding.missing(this, Onboarding.RUNTIME),
                Onboarding.smsRole(this),
                Onboarding.dialerRole(this),
                Onboarding.batteryExempt(this),
                Onboarding.silent(this),
                bt,
                pairedName(),
                runCatching { Sims.status(this) }.getOrDefault(emptyList()),
                locked,
                Onboarding.fixing,
                pairing,
                other,
            )
        val checks = hostChecks(f)
        val sub = getString(R.string.subtitle_host)
        val at: SetupAt = { step, card -> Model(sub, step, 6, card, checks) }
        // A failed reinstall matters while the host is still broken; a healthy host (fixed by a restart, or installed
        // from Magisk) drops it, or it outranked every card for the rest of the process (audit, 20 Oct 2026)
        if (f.daemonOk && f.privMissing.isEmpty()) Onboarding.clearInstallFailure()
        return hostInstall(at) ?: hostBroken(f, at) ?: hostUnpaired(f, at) ?: hostSim(f, at) ?: hostNext(f, at, sub, checks)
    }

    private fun hostChecks(f: HostFacts) =
        listOf(
            phoneCheck(),
            serviceCheck(f.daemon),
            moduleCheck(f),
            permissionsCheck(f),
            bluetoothCheck(f.btOn),
            lockCheck(f),
            clientCheck(f),
            simCheck(f.sims),
            audioCheck(),
            boxCheck(),
        )

    private fun phoneCheck(): Check {
        val v = Compat.onThisPhone(Compat.verdict(this), Daemon.profile())
        return Check(getString(R.string.c_phone), Mark.OK, getString(R.string.c_phone_detail, v.name, Build.VERSION.RELEASE, Compat.soc()))
    }

    private fun moduleCheck(f: HostFacts): Check {
        val ok = f.privMissing.isEmpty()
        return Check(
            getString(R.string.c_module),
            if (ok) Mark.OK else Mark.FAIL,
            if (ok) getString(R.string.module_active) else getString(R.string.fix_privileged, names(f.privMissing)),
        )
    }

    private fun permissionsCheck(f: HostFacts) =
        Check(
            getString(R.string.c_permissions),
            if (f.permsOk) Mark.OK else Mark.WARN,
            if (f.permsOk) {
                getString(R.string.perm_ok)
            } else {
                problems(f.runtimeMissing, f.sms, f.dialer, f.battery, f.silent, true).joinToString(" ")
            },
        )

    private fun lockCheck(f: HostFacts) =
        Check(
            getString(R.string.c_lock),
            if (f.locked) Mark.WARN else Mark.OK,
            getString(if (f.locked) R.string.lock_on else R.string.lock_off),
        )

    private fun clientCheck(f: HostFacts): Check {
        val connected = Relay.clientConnected()
        val text =
            when {
                f.paired == null -> getString(R.string.client_none)
                connected -> sentence(getString(R.string.client_connected, f.paired))
                else -> sentence(getString(R.string.client_away, f.paired))
            }
        return Check(getString(R.string.c_client), if (f.paired != null && connected) Mark.OK else Mark.WARN, text)
    }

    // A switched-off SIM isn't fine either (it showed as OK; audit, 20 Oct 2026)
    private fun simCheck(sims: List<SimLine>) =
        Check(
            getString(R.string.c_sim),
            when {
                sims.isEmpty() -> Mark.FAIL
                sims.any { it.lock != LineLock.LINE_LOCK_OPEN || !it.enabled } -> Mark.WARN
                else -> Mark.OK
            },
            if (sims.isEmpty()) getString(R.string.sim_none) else sims.joinToString("\n") { simLine(it) },
        )

    private fun audioCheck() =
        Check(
            getString(R.string.c_audio),
            if (VoiceGate.fullVoice) Mark.OK else Mark.WARN,
            getString(
                when {
                    VoiceGate.fullVoice -> R.string.audio_full
                    Daemon.hasProfile() -> R.string.audio_untested
                    else -> R.string.audio_basic
                },
            ),
        )

    private fun boxCheck() =
        Check(
            getString(R.string.c_box),
            when {
                !Box.on -> Mark.WARN
                Box.suspended -> Mark.WAIT
                else -> Mark.OK
            },
            boxText(),
        )

    private fun boxText() =
        when {
            !Box.on -> {
                getString(R.string.box_off)
            }

            // Paused by the button gesture: say until when (it said "On" while the screen was usable)
            Box.suspended -> {
                getString(
                    R.string.box_paused,
                    android.text.format.DateFormat
                        .getTimeFormat(this)
                        .format(java.util.Date(Box.suspendedUntil)),
                )
            }

            // The charge limit only where this phone has one (it promised 80 % on phones that charge to 100)
            Box.chargeSupported -> {
                getString(R.string.box_on, Box.chargeLimit)
            }

            else -> {
                getString(R.string.box_on_plain)
            }
        }

    /** A reinstall from this screen: its progress and result before anything else (a restart finishes it). */
    private fun hostInstall(at: SetupAt): Model? =
        when (Onboarding.install) {
            Onboarding.Install.BUSY -> {
                at(5, installBusyCard())
            }

            Onboarding.Install.FAILED -> {
                at(
                    5,
                    installFailedCard(
                        Btn(getString(R.string.btn_retry), Act.REINSTALL),
                        Btn(getString(R.string.btn_restart), Act.RESTART),
                    ),
                )
            }

            Onboarding.Install.RESTART_PENDING -> {
                at(5, restartCard())
            }

            else -> {
                null
            }
        }

    /** The host cannot run as it is: service down, privileged permissions missing, or something Fix now can repair. */
    private fun hostBroken(
        f: HostFacts,
        at: SetupAt,
    ): Model? =
        when {
            f.daemon == DaemonHealth.Verdict.DOWN -> {
                at(
                    5,
                    Card(
                        getString(R.string.fix_title),
                        getString(R.string.fix_daemon),
                        Mark.FAIL,
                        Btn(getString(R.string.btn_restart), Act.RESTART),
                        Btn(getString(R.string.btn_reinstall), Act.REINSTALL),
                    ),
                )
            }

            f.privMissing.isNotEmpty() -> {
                at(
                    5,
                    Card(
                        getString(R.string.fix_title),
                        getString(R.string.fix_privileged, names(f.privMissing)),
                        Mark.FAIL,
                        Btn(getString(R.string.btn_reinstall), Act.REINSTALL),
                        Btn(getString(R.string.btn_restart), Act.RESTART),
                    ),
                )
            }

            !f.permsOk || !f.btOn -> {
                at(5, fixCard(f))
            }

            else -> {
                null
            }
        }

    private fun fixCard(f: HostFacts) =
        Card(
            getString(R.string.fix_title),
            fixBody(
                problems(f.runtimeMissing, f.sms, f.dialer, f.battery, f.silent, f.btOn),
                rs(if (Onboarding.fixRootRefused) R.string.fix_root_refused else R.string.fix_hint),
            ),
            Mark.WARN,
            Btn(getString(if (f.fixing) R.string.btn_fixing else R.string.btn_fix), if (f.fixing) null else Act.FIX, !f.fixing),
        )

    /** Unpaired: ready for the first iPhone, nothing to open. */
    private fun hostUnpaired(
        f: HostFacts,
        at: SetupAt,
    ): Model? =
        when {
            f.locked -> {
                at(
                    5,
                    Card(
                        getString(R.string.lock_title),
                        getString(R.string.lock_body),
                        Mark.WARN,
                        Btn(getString(R.string.btn_lock_settings), Act.LOCK_SETTINGS),
                    ),
                )
            }

            f.paired == null -> {
                at(5, Card(getString(R.string.pair_title), getString(R.string.pair_body, btName(f.bt)), Mark.WARN, countdown = true))
            }

            else -> {
                null
            }
        }

    private fun hostSim(
        f: HostFacts,
        at: SetupAt,
    ): Model? {
        val lockedSim = f.sims.firstOrNull { it.lock != LineLock.LINE_LOCK_OPEN }
        return when {
            f.sims.isEmpty() -> {
                at(6, Card(getString(R.string.sim_title), getString(R.string.sim_body), Mark.FAIL))
            }

            lockedSim != null -> {
                at(
                    6,
                    Card(getString(R.string.sim_locked_title), getString(simLockedBody(lockedSim), lockedSim.slot + 1), Mark.WARN),
                )
            }

            f.sims.none { it.enabled } -> {
                at(6, Card(getString(R.string.sim_off_title), getString(R.string.sim_switched_off), Mark.WARN))
            }

            else -> {
                null
            }
        }
    }

    // What unlocks it: a PIN or the PUK on the iPhone; a carrier lock or a dead SIM only the operator
    // (every lock said "enter its PIN"; audit, 20 Oct 2026)
    private fun simLockedBody(s: SimLine) =
        when (s.lock) {
            LineLock.LINE_LOCK_PIN -> R.string.sim_locked
            LineLock.LINE_LOCK_PUK -> R.string.sim_locked_puk
            LineLock.LINE_LOCK_DEAD -> R.string.sim_locked_perm
            else -> R.string.sim_locked_carrier
        }

    /** Everything works: the call test, then box mode, then done. A different iPhone may pair while the window is open. */
    private fun hostNext(
        f: HostFacts,
        at: SetupAt,
        sub: String,
        checks: List<Check>,
    ): Model {
        val who = f.paired.orEmpty()
        return when {
            Daemon.hasProfile() && !VoiceGate.fullVoice -> {
                at(6, nextCard(f, sentence(getString(if (VoiceGate.passedBeforeUpdate) R.string.next_retest else R.string.next_test, who))))
            }

            !Daemon.hasProfile() && !Box.on -> {
                at(6, nextCard(f, sentence(getString(R.string.next_basic, who))))
            }

            !Box.on -> {
                at(6, nextCard(f, sentence(getString(R.string.next_box, who))))
            }

            else -> {
                Model(
                    sub,
                    0,
                    0,
                    Card(
                        getString(R.string.done_title),
                        getString(R.string.done_body),
                        Mark.OK,
                        secondary = f.other,
                        countdown = f.pairing,
                    ),
                    checks,
                )
            }
        }
    }

    private fun nextCard(
        f: HostFacts,
        body: String,
    ) = Card(
        getString(R.string.next_title),
        body,
        Mark.WARN,
        secondary = f.other,
        countdown = f.pairing,
    )

    internal fun cant(why: String) = Card(getString(R.string.cant_title), "$why\n\n${getString(R.string.cant_alt)}", Mark.FAIL)

    /** The background service row: still being checked reads as starting, never as not running. */
    private fun serviceCheck(v: DaemonHealth.Verdict): Check {
        val (mark, text) =
            when (v) {
                DaemonHealth.Verdict.UP -> Mark.OK to R.string.service_ok
                DaemonHealth.Verdict.WAIT -> Mark.WAIT to R.string.service_starting
                DaemonHealth.Verdict.DOWN -> Mark.FAIL to R.string.service_down
            }
        return Check(getString(R.string.c_service), mark, getString(text))
    }

    /** Host running: what Android answered when we advertised (a connected iPhone proves it too). Only "unsupported"
     *  is final; a busy slot or another refusal is retried by BleLink. */
    private fun bluetoothCheck(btOn: Boolean): Check {
        val s = Relay.advertisingStatus()
        val (mark, text) =
            when {
                !btOn -> Mark.FAIL to getString(R.string.ble_off)
                s == AdvertisingSetCallback.ADVERTISE_SUCCESS || Relay.clientConnected() -> Mark.OK to getString(R.string.ble_ok)
                s == null -> Mark.WAIT to getString(R.string.ble_starting)
                s == AdvertisingSetCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> Mark.FAIL to getString(R.string.ble_no)
                s == AdvertisingSetCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> Mark.WARN to getString(R.string.ble_busy)
                else -> Mark.WARN to getString(R.string.ble_retrying, s)
            }
        return Check(getString(R.string.c_bluetooth), mark, text)
    }

    private fun inactive(): Card {
        val m = moduleNow()
        Diag.event("module_inactive", org.json.JSONObject().put("what", m.name.lowercase()))
        val (primary, secondary) = inactiveButtons(m)
        return Card(getString(R.string.inactive_title), rs(inactiveText(m)), Mark.FAIL, primary, secondary)
    }

    private fun inactiveText(m: Onboarding.Module) =
        when (m) {
            Onboarding.Module.DISABLED -> R.string.inactive_disabled
            Onboarding.Module.REMOVING -> R.string.inactive_removing
            Onboarding.Module.NONE -> R.string.inactive_none
            Onboarding.Module.PENDING_RESTART, Onboarding.Module.ENABLED_NEEDS_RESTART -> R.string.inactive_pending
            else -> R.string.inactive_other
        }

    // The buttons do what the text says: turned off -> Magisk, then restart; gone -> the zip in Magisk (or this
    // app's copy); pending -> restart (a disabled module was offered "Reinstall"; audit, 20 Oct 2026)
    private fun inactiveButtons(m: Onboarding.Module): Pair<Btn, Btn?> {
        val restart = Btn(getString(R.string.btn_restart), Act.RESTART)
        val reinstall = Btn(getString(R.string.btn_install_here), Act.REINSTALL)
        return when (m) {
            Onboarding.Module.PENDING_RESTART, Onboarding.Module.ENABLED_NEEDS_RESTART -> {
                restart to null
            }

            Onboarding.Module.DISABLED -> {
                (magiskBtn() ?: restart) to (if (magiskBtn() != null) restart else null)
            }

            Onboarding.Module.REMOVING, Onboarding.Module.NONE -> {
                (magiskBtn() ?: reinstall) to
                    (if (magiskBtn() != null) reinstall else restart)
            }

            else -> {
                reinstall to restart
            }
        }
    }

    internal fun problems(
        runtime: List<String>,
        sms: Boolean,
        dialer: Boolean,
        battery: Boolean,
        silent: Boolean,
        bt: Boolean,
    ) = listOfNotNull(
        if (!bt) getString(R.string.fix_bluetooth) else null,
        if (runtime.isNotEmpty()) getString(R.string.fix_permissions, names(runtime)) else null,
        if (!sms) getString(R.string.fix_sms) else null,
        if (!dialer) getString(R.string.fix_dialer) else null,
        if (!battery) getString(R.string.fix_battery) else null,
        if (!silent) getString(R.string.fix_silence) else null,
    )

    /** One bullet per problem, then what Fix now does as its own paragraph (it read as one more problem). */
    internal fun fixBody(
        problems: List<String>,
        hint: String,
    ) = problems.joinToString("\n") { "$BULLET$it" } + "\n\n" + hint

    /** [body] with each bullet line's wrapped lines indented under its text, not under the bullet. */
    private fun hangingBullets(
        body: String,
        indent: Int,
    ): CharSequence {
        if (BULLET !in body) return body
        val out = android.text.SpannableString(body)
        var start = 0
        for (line in body.split('\n')) {
            if (line.startsWith(BULLET)) {
                out.setSpan(
                    android.text.style.LeadingMarginSpan
                        .Standard(0, indent),
                    start,
                    start + line.length,
                    android.text.Spanned.SPAN_INCLUSIVE_EXCLUSIVE,
                )
            }
            start += line.length + 1
        }
        return out
    }

    /** What a missing permission is for, in words (not "READ_PHONE_STATE"). */
    internal fun names(perms: List<String>) =
        perms
            .map {
                when (it.substringAfterLast('.')) {
                    "READ_PHONE_STATE", "CALL_PHONE" -> R.string.perm_phone
                    "RECEIVE_SMS", "SEND_SMS", "READ_SMS" -> R.string.perm_sms
                    "BLUETOOTH_ADVERTISE", "BLUETOOTH_CONNECT" -> R.string.perm_bluetooth
                    "POST_NOTIFICATIONS" -> R.string.perm_notifications
                    "MODIFY_PHONE_STATE" -> R.string.perm_phone_control
                    "WRITE_SECURE_SETTINGS" -> R.string.perm_settings
                    "CONTROL_INCALL_EXPERIENCE" -> R.string.perm_call_screen
                    "TETHER_PRIVILEGED" -> R.string.perm_hotspot
                    else -> R.string.perm_other
                }
            }.distinct()
            .joinToString { getString(it) }

    private fun unlockHint() =
        when (Build.MANUFACTURER.lowercase()) {
            "samsung" -> R.string.unlock_samsung
            "xiaomi", "redmi", "poco" -> R.string.unlock_xiaomi
            "google" -> R.string.unlock_pixel
            "motorola", "sony" -> R.string.unlock_code
            else -> R.string.unlock_other
        }

    @Suppress("MissingPermission")
    private fun btName(bt: android.bluetooth.BluetoothAdapter?) = runCatching { bt?.name }.getOrNull() ?: Build.MODEL

    private fun tierMark(t: Compat.Tier) =
        when (t) {
            Compat.Tier.VERIFIED, Compat.Tier.EXPECTED -> Mark.OK
            Compat.Tier.UNSUPPORTED -> Mark.FAIL
            else -> Mark.WARN
        }

    private fun tierText(v: Compat.Verdict): String {
        val t =
            getString(
                when (v.tier) {
                    Compat.Tier.VERIFIED -> R.string.tier_verified
                    Compat.Tier.EXPECTED -> R.string.tier_expected
                    Compat.Tier.EXPERIMENTAL -> R.string.tier_experimental
                    Compat.Tier.NOT_YET -> R.string.tier_not_yet
                    Compat.Tier.UNKNOWN -> R.string.tier_unknown
                    Compat.Tier.UNSUPPORTED -> R.string.tier_unsupported
                },
            )
        return listOf(t, v.note).filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun rootText(r: Onboarding.Root) =
        rs(
            when (r) {
                Onboarding.Root.OK -> R.string.root_ok
                Onboarding.Root.CHECKING -> R.string.root_checking
                Onboarding.Root.NO_SU -> R.string.root_no_su
                Onboarding.Root.TIMEOUT -> R.string.root_timeout
                Onboarding.Root.DENIED -> R.string.root_denied
                Onboarding.Root.UNKNOWN -> R.string.root_unknown
            },
        )

    internal fun simLine(s: SimLine) =
        getString(
            R.string.sim_line,
            s.slot + 1,
            when {
                s.lock == LineLock.LINE_LOCK_PIN -> getString(R.string.sim_pin)
                s.lock == LineLock.LINE_LOCK_PUK -> getString(R.string.sim_puk)
                s.lock == LineLock.LINE_LOCK_DEAD -> getString(R.string.sim_perm_disabled)
                s.lock != LineLock.LINE_LOCK_OPEN -> getString(R.string.sim_network_lock)
                !s.enabled -> getString(R.string.sim_off)
                else -> getString(R.string.sim_ok, s.carrier, s.signal, getString(if (s.volte) R.string.yes else R.string.no))
            },
        )

    // ------------------------------------------------------------------ actions

    private fun act(a: Act) {
        val again = {
            main.post {
                shown = null
                tick.run()
            }
            Unit
        }
        when (a) {
            Act.CHECK_ROOT, Act.INSTALL, Act.REINSTALL, Act.RESTART, Act.FIX -> actRoot(a, again)
            Act.OPEN_PAIRING, Act.FORGET_PHONE, Act.RETIRE, Act.RETIRE_DISMISS, Act.INTRO_START -> actJourney(a, again)
            Act.OPEN_MAGISK, Act.DEV_OPTIONS, Act.LOCK_SETTINGS, Act.MAGISK_GUIDE -> actOpen(a)
        }
    }

    /** The actions that run as root: checking it, installing the module, restarting, fixing the host. */
    private fun actRoot(
        a: Act,
        again: () -> Unit,
    ) {
        when (a) {
            Act.CHECK_ROOT -> {
                Onboarding.checkRoot(this) {
                    moduleAt = 0
                    again()
                }
                again()
            }

            Act.INSTALL, Act.REINSTALL -> {
                Onboarding.installModule(this) {
                    moduleAt = 0
                    again()
                }
                again()
            }

            Act.RESTART -> {
                Installer.reboot()
            }

            Act.FIX -> {
                Onboarding.fixAll(this) {
                    again()
                    // Root normally whitelists us already. If it did not (root refused), ask the system directly;
                    // the setup screen is in the foreground, so the dialog is allowed here.
                    if (!Onboarding.batteryExempt(this)) runOnUiThread { requestBatteryExemption() }
                }
                again()
            }

            else -> {
                Unit
            }
        }
    }

    /** The actions that move the journey: pairing, giving the phone back, the first card's Start. */
    private fun actJourney(
        a: Act,
        again: () -> Unit,
    ) {
        when (a) {
            Act.OPEN_PAIRING -> {
                Relay.openPairing()
                again()
            }

            Act.FORGET_PHONE -> {
                AlertDialog
                    .Builder(this)
                    .setMessage(getString(R.string.forget_phone_confirm, pairedName().orEmpty()))
                    .setPositiveButton(R.string.btn_forget) { _, _ -> unlocked { forgetPhone(again) } }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }

            Act.RETIRE -> {
                unlocked { retire() }
            }

            Act.RETIRE_DISMISS -> {
                Retire.dismiss()
                again()
            }

            Act.INTRO_START -> {
                Onboarding.markIntroSeen(this)
                again()
            }

            else -> {
                Unit
            }
        }
    }

    /** The actions that open another app or a system screen. */
    private fun actOpen(a: Act) {
        when (a) {
            Act.OPEN_MAGISK -> {
                magiskIntent()?.let { i -> runCatching { startActivity(i) } }
            }

            Act.DEV_OPTIONS -> {
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                    .onFailure { runCatching { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) } }
            }

            Act.LOCK_SETTINGS -> {
                runCatching { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                    .onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
            }

            Act.MAGISK_GUIDE -> {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://topjohnwu.github.io/Magisk/install.html"))) }
            }

            else -> {
                Unit
            }
        }
    }

    /** Ask Android for the battery exemption (the root whitelist is the primary path). */
    private fun requestBatteryExemption() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        runCatching { startActivity(direct) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    /**
     * A destructive action (giving the phone back, letting another iPhone take it) only from someone who could unlock
     * the phone: this screen also shows over a secure lock screen, after the escape gesture (audit, 20 Oct 2026).
     */
    /** Forgets the paired phone and opens pairing; a call on the phone leaves everything as it is. */
    private fun forgetPhone(again: () -> Unit) {
        if (Retire.inCall(this)) {
            AlertDialog
                .Builder(this)
                .setMessage(R.string.retire_in_call)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        Relay.unpair()
        again()
    }

    private fun unlocked(then: () -> Unit) {
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isKeyguardLocked) return then()
        km.requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    main.post(then)
                }
            },
        )
    }

    // ------------------------------------------------------------------ views

    private companion object {
        const val CHARGE_STEP = 5 // the charge limit moves in steps of 5 (as in the clients)
        const val BULLET = "•  " // starts each problem line of the fix card
        const val CARD_RADIUS = 16
        const val BUTTON_RADIUS = 14
        const val CARD_BADGE = 32 // the badge of the step card, and of a check row below it
        const val ROW_BADGE = 24
    }

    /** Battery-care control on the host itself; the client app has the same target slider. */
    private fun batteryCareCard(): View {
        val card =
            batteryCare ?: LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(c.card, CARD_RADIUS)
                setPadding(dp(L), dp(L), dp(L), dp(L))
                addView(text(getString(R.string.battery_care), BODY_SP, c.text, bold = true))
                batteryTarget = text("", BODY_SP, c.accent, bold = true).apply { setPadding(0, dp(XS), 0, 0) }
                addView(batteryTarget)
                batterySeek =
                    SeekBar(this@SetupActivity).apply {
                        // The app's green, not the system's blue; no side padding, so the track lines up with the text
                        progressTintList = ColorStateList.valueOf(c.accent)
                        thumbTintList = ColorStateList.valueOf(c.accent)
                        progressBackgroundTintList = ColorStateList.valueOf(c.track)
                        setPadding(0, dp(M), 0, dp(M))
                        max = (100 - 50) / CHARGE_STEP // 50..100 in steps of 5: 100 turns the limit off
                        setOnSeekBarChangeListener(
                            object : SeekBar.OnSeekBarChangeListener {
                                override fun onProgressChanged(
                                    seek: SeekBar,
                                    progress: Int,
                                    fromUser: Boolean,
                                ) {
                                    if (fromUser) updateBatteryLabels()
                                }

                                override fun onStartTrackingTouch(seek: SeekBar) = Unit

                                override fun onStopTrackingTouch(seek: SeekBar) {
                                    Box.setChargeLimit(seek.progress * CHARGE_STEP + 50)
                                }
                            },
                        )
                    }
                addView(batterySeek)
                batteryBand = text("", CAPTION_SP, c.secondary).apply { setPadding(0, 0, 0, dp(XS)) }
                addView(batteryBand)
            }
        // A limit set before the steps (62) shows on its nearest step until the slider is moved
        if (batterySeek?.isPressed != true) batterySeek?.progress = ((Box.chargeLimit - 50 + CHARGE_STEP / 2) / CHARGE_STEP).coerceIn(0, 10)
        updateBatteryLabels()
        batteryCare = card
        return card
    }

    private fun updateBatteryLabels() {
        val target = batterySeek?.let { it.progress * CHARGE_STEP + 50 } ?: Box.chargeLimit
        batteryTarget?.text = getString(R.string.battery_care_target, target)
        batteryBand?.text =
            if (target >= 100) {
                getString(R.string.battery_care_off)
            } else {
                getString(R.string.battery_care_band, (target - 3).coerceAtLeast(30), (target + 2).coerceAtMost(95))
            }
    }

    private fun show(m: Model) {
        if (Retire.running) {
            showRetire()
            return
        } // the removal's own progress screen, also after a rotation
        SetupDemo.retireStep(demo)?.let {
            showRetire(it)
            return
        }
        retireStatus = null
        if (m != shown) {
            shown = m
            draw(m)
        }
        updateCountdown()
    }

    private fun draw(m: Model) {
        root.removeAllViews()
        root.addView(header(m.subtitle))
        // No bar before the first step (a phone that can't be a host): an empty bar with no label says nothing
        if (m.steps > 0 && m.step > 0) root.addView(progress(m.step, m.steps))
        root.addView(card(m.card))
        if (m.checks.isNotEmpty()) addChecks(m.checks)
        addExtraCards(m)
    }

    private fun addChecks(checks: List<Check>) {
        root.addView(
            text(getString(R.string.checks_title), CAPTION_SP, c.secondary, bold = true).apply { setPadding(dp(XS), dp(XL), 0, dp(S)) },
        )
        root.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(c.card, CARD_RADIUS)
                setPadding(dp(L), dp(XS), dp(L), dp(XS))
                checks.forEach { addView(row(it)) }
            },
        )
    }

    private fun addExtraCards(m: Model) {
        if ((host && Box.chargeSupported) || SetupDemo.isHost(demo)) root.addView(batteryCareCard(), lp(top = L))
        m.btName?.let { root.addView(btNameCard(it), lp(top = L)) }
        root.addView(diagnostics(), lp(top = L))
        // Whenever root works, a broken host too (module turned off, service down): it must be removable. Not once
        // the removal ran: only its restart is left.
        if ((host || SetupDemo.isHost(demo) || Onboarding.root == Onboarding.Root.OK) && !Retire.givenBack(this)) {
            root.addView(retireCard(), lp(top = L))
        }
        root.addView(
            text(getString(R.string.host_version, BuildConfigInfo.version(this)), CAPTION_SP, c.secondary).apply {
                setPadding(dp(XS), dp(L), 0, 0)
            },
        )
    }

    /** The logo, the app's name and, below it, [subtitle]: the same top on every screen of the journey. */
    private fun header(subtitle: String?) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(L))
            addView(logo(), LinearLayout.LayoutParams(dp(LOGO_DP), dp(LOGO_DP)).apply { marginEnd = dp(M) })
            addView(
                LinearLayout(this@SetupActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(getString(R.string.app_name), TITLE_SP, c.text, bold = true))
                    subtitle?.let { addView(text(it, BODY_SP, c.secondary)) }
                },
            )
        }

    /** The launcher icon in a rounded tile; its art is drawn larger than the tile and clipped, as a launcher does. */
    private fun logo() =
        FrameLayout(this).apply {
            background = rounded(getColor(R.color.ic_launcher_background), M)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(
                ImageView(this@SetupActivity).apply { setImageResource(R.mipmap.ic_launcher_foreground) },
                FrameLayout.LayoutParams(dp(LOGO_DP * 3 / 2), dp(LOGO_DP * 3 / 2), Gravity.CENTER),
            )
        }

    private fun progress(
        step: Int,
        steps: Int,
    ) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(XS), 0, 0, dp(M))
        addView(text(getString(R.string.progress, step, steps), CAPTION_SP, c.secondary))
        addView(
            LinearLayout(this@SetupActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(S), 0, 0)
                for (i in 1..steps) {
                    addView(
                        View(this@SetupActivity).apply {
                            background =
                                rounded(
                                    if (i <=
                                        step
                                    ) {
                                        c.accent
                                    } else {
                                        c.track
                                    },
                                    XS / 2,
                                )
                        },
                        LinearLayout.LayoutParams(0, dp(XS), 1f).apply { if (i > 1) marginStart = dp(XS) },
                    )
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
        )
    }

    private fun card(k: Card) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c.card, CARD_RADIUS)
            setPadding(dp(L), dp(L), dp(L), dp(L))
            // The next step changes by itself (root granted, the iPhone paired): TalkBack users hear it
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            addView(
                LinearLayout(this@SetupActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        badge(k.mark, CARD_BADGE).apply {
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                            contentDescription =
                                markName(k.mark)
                        },
                    )
                    addView(
                        text(k.title, CARD_TITLE_SP, c.text, bold = true).apply {
                            setPadding(dp(M), 0, 0, 0)
                            isFocusable = true
                        },
                    )
                },
            )
            addView(
                text(k.body, BODY_SP, c.text).apply {
                    setPadding(0, dp(M), 0, 0)
                    setLineSpacing(0f, 1.15f)
                    text = hangingBullets(k.body, paint.measureText(BULLET).toInt())
                },
            )
            if (k.countdown) {
                addView(pairingBlock(), lp(top = L))
            } else {
                countdown = null
                pairCode = null
                pairLabel = null
            }
            k.primary?.let { addView(button(it, primary = true), lp(top = L)) }
            k.secondary?.let { addView(button(it, primary = false), lp(top = S)) }
        }

    /** The code a phone types, large and centred: its label, the six digits, then how long the window stays open. */
    private fun pairingBlock() =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(c.bg, BUTTON_RADIUS)
            setPadding(dp(M), dp(L), dp(M), dp(L))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            val label = text(getString(R.string.pair_code_label), BODY_SP, c.secondary).apply { gravity = Gravity.CENTER }
            val code =
                text("", CODE_SP, c.accent, bold = true).apply {
                    gravity = Gravity.CENTER
                    letterSpacing = 0.12f
                }
            val left =
                text("", CAPTION_SP, c.secondary).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(XS), 0, 0)
                }
            addView(label)
            addView(code)
            addView(left)
            pairLabel = label
            pairCode = code
            countdown = left
        }

    private fun updateCountdown() {
        val t = countdown ?: return
        val shownDemo = SetupDemo.pairing(demo)
        val left = shownDemo?.second ?: Relay.pairingSecondsLeft()
        // The code is on this screen only: a phone pairs by typing it. Without a paired phone it stays until one pairs.
        val code = if (shownDemo != null) shownDemo.first else Relay.pairingCode()
        val open = pairWindowText(code, left)
        pairCode?.let { v -> if (v.text.toString() != code.orEmpty()) v.text = code.orEmpty() }
        pairCodeShown(code != null)
        if (t.text.toString() != open) t.text = open
        t.visibility = if (open.isEmpty()) View.GONE else View.VISIBLE
    }

    /** How long the pairing window stays open; with TalkBack on, whole minutes (a live region that changes every 2 s would
     *  talk over everything else). */
    private fun pairWindowText(
        code: String?,
        left: Int,
    ): String {
        val spoken = getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
        return when {
            code == null -> getString(R.string.pair_closed)
            left > 0 && spoken -> getString(R.string.pair_open_minutes, (left + 59) / 60)
            left > 0 -> getString(R.string.pair_open_left, "%d:%02d".format(left / 60, left % 60))
            else -> ""
        }
    }

    /** The label and the digits show only while a code is up; the countdown line keeps its own rule. */
    private fun pairCodeShown(on: Boolean) {
        val v = if (on) View.VISIBLE else View.GONE
        pairLabel?.visibility = v
        pairCode?.visibility = v
    }

    private fun row(k: Check) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(M), 0, dp(M))
            addView(badge(k.mark, ROW_BADGE))
            addView(
                LinearLayout(this@SetupActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(M), 0, 0, 0)
                    addView(text(k.title, BODY_SP, c.text, bold = true))
                    addView(text(k.detail, CAPTION_SP, c.secondary))
                },
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
            contentDescription = "${k.title}: ${markName(k.mark)}. ${k.detail}"
        }

    private fun diagnostics() =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c.card, CARD_RADIUS)
            setPadding(dp(L), dp(L), dp(L), dp(L))
            addView(text(getString(R.string.diag_title), BODY_SP, c.text, bold = true))
            addView(diagSwitch(), lp(top = S))
            addView(text(getString(R.string.diag_note), CAPTION_SP, c.secondary).apply { setPadding(0, dp(XS), 0, 0) })
            // What really happened: sending, sent, queued (offline) or refused; it said "sent" while nothing left the phone
            addView(reportButton(Diag.report), lp(top = M))
            reportNote(Diag.report)?.let { addView(it) }
        }

    /** What really happened: sending, sent, queued (offline) or refused; it said "sent" while nothing left the phone. */
    private fun reportButton(r: Diag.Report): Button {
        val label =
            when (r) {
                Diag.Report.SENDING -> R.string.btn_sending
                Diag.Report.SENT -> R.string.report_sent
                else -> R.string.btn_send_report
            }
        val can = r == Diag.Report.IDLE || r == Diag.Report.REFUSED
        return button(Btn(getString(label), null, can), primary = false).apply { if (can) setOnClickListener { sendReport() } }
    }

    private fun reportNote(r: Diag.Report): TextView? {
        val id =
            when (r) {
                Diag.Report.QUEUED -> R.string.report_failed
                Diag.Report.REFUSED -> R.string.report_refused
                else -> null
            }
                ?: return null
        return text(getString(id), CAPTION_SP, c.secondary).apply {
            setPadding(0, dp(S), 0, 0)
            accessibilityLiveRegion =
                View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
    }

    private fun diagSwitch() =
        Switch(this).apply {
            text = getString(R.string.diag_switch)
            setTextColor(c.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, BODY_SP)
            isChecked = Diag.enabled
            // The app's green when on, a visible grey track when off (the system's blue track faded into the card)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(c.accent, c.secondary))
            trackTintList =
                ColorStateList(
                    states,
                    intArrayOf(Color.argb(110, Color.red(c.accent), Color.green(c.accent), Color.blue(c.accent)), c.track),
                )
            setOnCheckedChangeListener { _, on -> Diag.enabled = on }
        }

    private fun sendReport() {
        Diag.userReport(
            org.json
                .JSONObject()
                .put("what", if (host) "host" else "setup")
                .put("screen", shown?.card?.title ?: ""),
        ) {
            main.post {
                if (resumed) {
                    shown = null
                    tick.run()
                }
            }
        }
        shown = null
        tick.run()
    }

    /** The name phones see when they add this host: Android's own Bluetooth name, changed here. */
    private fun btNameCard(name: String) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c.card, CARD_RADIUS)
            setPadding(dp(L), dp(L), dp(L), dp(L))
            addView(text(getString(R.string.bt_name_title), BODY_SP, c.text, bold = true))
            addView(text(name, BODY_SP, c.accent, bold = true).apply { setPadding(0, dp(XS), 0, 0) })
            addView(text(getString(R.string.bt_name_note), CAPTION_SP, c.secondary).apply { setPadding(0, dp(XS), 0, 0) })
            addView(
                button(Btn(getString(R.string.bt_name_btn), null), primary = false).apply {
                    setOnClickListener { unlocked { renameBluetooth() } }
                },
                lp(top = M),
            )
        }

    /** Asks for the new name; the dialog stays open until Android takes a valid one. */
    private fun renameBluetooth() {
        val bt = getSystemService(BluetoothManager::class.java).adapter ?: return
        val field =
            android.widget.EditText(this).apply {
                setText(btName(bt))
                setSingleLine()
                selectAll()
            }
        val counter =
            android.widget.TextView(this).apply {
                textSize = CAPTION_SP
                setPadding(dp(XS), dp(XS), 0, 0)
            }
        val frame =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(XL), dp(S), dp(XL), 0)
                addView(field)
                addView(counter)
            }
        val dialog =
            AlertDialog
                .Builder(this)
                .setTitle(R.string.bt_name_title)
                .setView(frame)
                .setPositiveButton(R.string.btn_save, null)
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        // Updated on every keystroke: how many characters still fit, or how many are too many
        val count = {
            val left = BtName.left(field.text.toString())
            counter.text = btNameLeftText(left)
            counter.setTextColor(if (left < 0) c.fail else c.secondary)
            save.isEnabled = left >= 0
        }
        field.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    n: Int,
                ) = Unit

                override fun afterTextChanged(s: android.text.Editable?) = count()
            },
        )
        count()
        save.setOnClickListener {
            val error = applyBtName(field.text.toString())
            if (error == null) {
                dialog.dismiss()
                shown = null
                tick.run()
            } else {
                field.error = error
            }
        }
    }

    /** The paired phone's model, or a translated "your phone" when the model is unknown; null when none is paired. */
    private fun pairedName(): String? = Relay.pairedClient()?.ifEmpty { getString(R.string.paired_phone_unnamed) }

    /** [text] with its first letter capitalised, for lines that start with the paired phone's name. */
    private fun sentence(text: String): String = text.replaceFirstChar { it.titlecase(resources.configuration.locales[0]) }

    /** The counter under the name field, in characters (nobody counts bytes). */
    private fun btNameLeftText(left: Int): String =
        when {
            left > 0 -> resources.getQuantityString(R.plurals.bt_name_left, left, left)
            left == 0 -> getString(R.string.bt_name_full)
            else -> resources.getQuantityString(R.plurals.bt_name_over, -left, -left)
        }

    /** Sets a valid name (Bluetooth, then the hotspot); returns why it was not set, or null once Android took it. */
    private fun applyBtName(input: String): String? =
        when (val check = BtName.check(input)) {
            BtName.Check.Empty -> getString(R.string.bt_name_empty)
            BtName.Check.TooLong -> btNameLeftText(BtName.left(input))
            is BtName.Check.Ok -> if (HostName.set(this, check.name)) null else getString(R.string.bt_name_failed)
        }

    /** "Stop using this phone as a host": the phone back as an ordinary phone, HermesSIM removed (Retire). */
    private fun retireCard() =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c.card, CARD_RADIUS)
            setPadding(dp(L), dp(L), dp(L), dp(L))
            addView(text(getString(R.string.retire_title), BODY_SP, c.text, bold = true))
            addView(text(rs(R.string.retire_note), CAPTION_SP, c.secondary).apply { setPadding(0, dp(XS), 0, 0) })
            addView(
                button(Btn(getString(R.string.retire_btn), null), primary = false, danger = true).apply {
                    setOnClickListener {
                        AlertDialog
                            .Builder(this@SetupActivity)
                            .setTitle(R.string.retire_confirm_title)
                            .setMessage(rs(R.string.retire_confirm_body))
                            .setPositiveButton(R.string.retire_confirm_yes) { _, _ -> unlocked { retire() } }
                            .setNegativeButton(R.string.btn_cancel, null)
                            .show()
                    }
                },
                lp(top = M),
            )
        }

    private fun retire() {
        Retire.start(this)
        shown = null
        showRetire()
    }

    /** The removal's progress, from [Retire.step] (process-level: a rotation finds it again). */
    private fun showRetire(step: Int = Retire.step) {
        val status =
            retireStatus ?: text("", BODY_SP, c.text)
                .apply {
                    setPadding(0, dp(L), 0, 0)
                    setLineSpacing(0f, 1.15f)
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }.also { t ->
                    root.removeAllViews()
                    root.addView(header(null))
                    // A spinner next to the step, so the screen shows the removal is still running
                    root.addView(
                        LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            addView(
                                android.widget.ProgressBar(this@SetupActivity).apply {
                                    isIndeterminate = true
                                    indeterminateTintList = ColorStateList.valueOf(c.accent)
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                },
                                LinearLayout.LayoutParams(dp(XL), dp(XL)).apply {
                                    marginEnd = dp(M)
                                    topMargin = dp(L)
                                },
                            )
                            addView(t, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                        },
                    )
                    retireStatus = t
                }
        val s = step.takeIf { it != 0 }?.let { getString(it) }.orEmpty()
        if (status.text.toString() != s) status.text = s
    }

    /** A round badge with the mark's icon: the colour comes from the mark's role, the icon from [SetupStyle.icon]. */
    private fun badge(
        m: Mark,
        size: Int,
    ) = ImageView(this).apply {
        setImageResource(SetupStyle.icon(m))
        imageTintList = ColorStateList.valueOf(c.onBadge)
        setPadding(dp(size / 5), dp(size / 5), dp(size / 5), dp(size / 5))
        background =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(roleColor(SetupStyle.role(m)))
            }
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun roleColor(r: SetupStyle.Role) =
        when (r) {
            SetupStyle.Role.ACCENT -> c.accent
            SetupStyle.Role.WARN -> c.warn
            SetupStyle.Role.FAIL -> c.fail
            SetupStyle.Role.SECONDARY -> c.secondary
        }

    /** The main button is filled, the others are outlined; [danger] makes the label red (a removal). */
    private fun button(
        b: Btn,
        primary: Boolean,
        danger: Boolean = false,
    ) = Button(this).apply {
        text = b.label
        isAllCaps = false
        isEnabled = b.enabled
        setTextSize(TypedValue.COMPLEX_UNIT_SP, BODY_SP)
        // A disabled button reads as disabled in both modes: grey text on the grey fill, never white
        setTextColor(
            when {
                !b.enabled -> c.secondary
                danger -> c.fail
                primary -> Color.WHITE
                else -> c.accent
            },
        )
        minHeight = dp(BUTTON_DP)
        stateListAnimator = null
        val shape =
            if (primary) {
                rounded(if (b.enabled) c.button else c.track, BUTTON_RADIUS)
            } else {
                GradientDrawable().apply {
                    cornerRadius = dp(BUTTON_RADIUS).toFloat()
                    setStroke(dp(1), c.track)
                    setColor(Color.TRANSPARENT)
                }
            }
        background = RippleDrawable(ColorStateList.valueOf(c.ripple), shape, null)
        b.act?.let { a -> setOnClickListener { act(a) } }
    }

    private fun markName(m: Mark) =
        getString(
            when (m) {
                Mark.OK -> R.string.mark_done
                Mark.WARN -> R.string.mark_todo
                Mark.FAIL -> R.string.mark_problem
                Mark.WAIT -> R.string.mark_wait
            },
        )

    private fun rounded(
        color: Int,
        r: Int,
    ) = GradientDrawable().apply {
        cornerRadius = dp(r).toFloat()
        setColor(color)
    }

    private fun lp(top: Int) =
        LinearLayout
            .LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(top) }

    private fun text(
        s: String,
        sp: Float,
        color: Int,
        bold: Boolean = false,
    ) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Light and dark, following the system. [button]: the primary button's fill under white text, at least 4.5:1
     *  (dark mode's bright green gave about 2:1; audit, 20 Oct 2026). [onBadge]: the icon on a badge; dark mode's
     *  bright fills take a dark icon (white on its green was 2:1). */
    private data class Palette(
        val bg: Int,
        val card: Int,
        val text: Int,
        val secondary: Int,
        val accent: Int,
        val warn: Int,
        val fail: Int,
        val track: Int,
        val ripple: Int,
        val button: Int,
        val onBadge: Int,
    ) {
        companion object {
            fun of(cfg: Configuration) =
                if ((cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES) {
                    Palette(
                        Color.rgb(12, 12, 14),
                        Color.rgb(28, 28, 32),
                        Color.rgb(242, 242, 247),
                        Color.rgb(160, 160, 168),
                        Color.rgb(48, 209, 88),
                        Color.rgb(255, 159, 10),
                        Color.rgb(255, 69, 58),
                        Color.rgb(58, 58, 64),
                        Color.argb(60, 255, 255, 255),
                        Color.rgb(26, 127, 55),
                        Color.rgb(12, 12, 14),
                    ) // 5.1:1
                } else {
                    Palette(
                        Color.rgb(242, 242, 247),
                        Color.WHITE,
                        Color.rgb(20, 20, 24),
                        Color.rgb(98, 98, 108),
                        Color.rgb(36, 138, 61),
                        Color.rgb(199, 110, 0),
                        Color.rgb(215, 0, 21),
                        Color.rgb(222, 222, 228),
                        Color.argb(40, 0, 0, 0),
                        Color.rgb(30, 126, 52),
                        Color.WHITE,
                    ) // 5.2:1 (the accent is 4.4:1)
                }
        }
    }
}
