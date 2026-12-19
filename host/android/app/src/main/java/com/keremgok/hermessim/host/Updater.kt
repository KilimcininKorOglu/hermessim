// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.util.Log
import com.keremgok.hermessim.wire.Code
import com.keremgok.hermessim.wire.Update
import com.keremgok.hermessim.wire.UpdateFault
import com.keremgok.hermessim.wire.UpdateNote
import com.keremgok.hermessim.wire.UpdatePhase
import com.keremgok.hermessim.wire.UpdateText
import com.keremgok.hermessim.wire.UpdateVerb
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Calendar
import java.util.zip.ZipFile

/**
 * The host app updates itself from hermessim.keremgok.tr (protocol/README.md "Updates"): check daily. Automatic
 * updates are a setting, off by default ([UpdateCore]). Off: a newer version is only offered, and the
 * user's "Update now" downloads, verifies (sha256 + same signing key as the installed app) and installs it. On: the
 * host downloads and verifies the newest APK by itself, tells the client, then installs on the user's word or by itself
 * between 02:00 and 05:00 once the client has been told. Never during a call. "Later" = one day.
 * After an install the new version swaps in its own hermessimd if it differs (no call up).
 */
object Updater {
    private const val TAG = "HermesSimHost"
    private const val DAY_MS = 24 * 3600_000L
    private val thread = HandlerThread("updater").apply { start() }
    private val h = Bg.handler("updater", thread.looper)
    private lateinit var app: Context
    private lateinit var changed: () -> Unit

    @Volatile private var state = UpdatePhase.UPDATE_PHASE_IDLE

    @Volatile private var available: JSONObject? = null

        // newest release (from the API)
    @Volatile private var notes: List<UpdateNote> = emptyList()

    @Volatile private var fault = UpdateFault.UPDATE_FAULT_UNSPECIFIED

    @Volatile private var faultDetail = ""

    private fun prefs() = app.getSharedPreferences("updater", Context.MODE_PRIVATE)

    private val apkFile get() = File(app.filesDir, "update.apk")

    private fun auto() = prefs().getBoolean("auto_update", false)

    fun start(
        ctx: Context,
        changed: () -> Unit,
    ) {
        app = ctx.applicationContext
        this.changed = changed
        h.postDelayed({ check() }, 10_000) // soon: after an update the iPhone wants "up to date" quickly
        h.postDelayed(nightly, 10 * 60_000)
        h.post { swapDaemonIfNeeded() }
        h.post { dropInstalledApk() }
    }

    /** A downloaded update that is this version (or older) was installed: free its ~6 MB. */
    private fun dropInstalledApk() {
        if (!apkFile.exists()) return
        @Suppress("DEPRECATION")
        val code = runCatching { app.packageManager.getPackageArchiveInfo(apkFile.path, 0)?.versionCode }.getOrNull()
        if (code == null || code <= myCode()) {
            apkFile.delete()
            Log.i(TAG, "installed update package removed")
        }
    }

    fun status(): Update {
        val a = available
        val b =
            Update
                .newBuilder()
                .setCurrentVersion(BuildConfigInfo.version(app))
                .setCurrentCode(myCode())
                .setPhase(state)
                .addAllNotes(notes)
                .setFault(fault)
                .setFaultDetail(faultDetail)
                .setAutomatic(auto())
                .setLaterUntilMs(prefs().getLong("deferred_until", 0))
                .setCheckedMs(prefs().getLong("checked", 0))
        if (a != null) b.setVersion(a.optString("version")).setCode(a.optInt("code"))
        return b.build()
    }

    /** A client has seen the status with a ready update: an hour later it may install at night. */
    fun informed() {
        if (state == UpdatePhase.UPDATE_PHASE_READY && !prefs().getBoolean("informed_${available?.optInt("code")}", false)) {
            prefs()
                .edit()
                .putBoolean("informed_${available?.optInt("code")}", true)
                .putLong("informed_at_${available?.optInt("code")}", System.currentTimeMillis())
                .apply()
            Log.i(TAG, "update ${available?.optString("version")}: the phone has been told")
        }
    }

    /** A peer's UpdateControl. [done] hears CODE_OK or why not; with CODE_UPDATE_FAILED the fault too. Off main. */
    fun action(
        verb: UpdateVerb,
        done: (Code, UpdateFault) -> Unit,
    ) = h.post {
        val code =
            when (verb) {
                UpdateVerb.UPDATE_VERB_CHECK -> {
                    check()
                    Code.CODE_OK
                }

                UpdateVerb.UPDATE_VERB_LATER -> {
                    later()
                }

                UpdateVerb.UPDATE_VERB_INSTALL -> {
                    installNow()
                }

                UpdateVerb.UPDATE_VERB_AUTO_ON -> {
                    setAuto(true)
                    Code.CODE_OK
                }

                UpdateVerb.UPDATE_VERB_AUTO_OFF -> {
                    setAuto(false)
                    Code.CODE_OK
                }

                else -> {
                    Code.CODE_BAD_VALUE
                }
            }
        done(code, fault)
    }

    private fun later(): Code {
        prefs().edit().putLong("deferred_until", System.currentTimeMillis() + DAY_MS).apply()
        Log.i(TAG, "update postponed by a day")
        changed()
        return Code.CODE_OK
    }

    /** Turning automatic updates on downloads a version that was only offered; turning them off keeps a download. */
    private fun setAuto(on: Boolean) {
        prefs().edit().putBoolean("auto_update", on).apply()
        Log.i(TAG, "automatic updates ${if (on) "on" else "off"}")
        val offered = available
        if (on && state == UpdatePhase.UPDATE_PHASE_AVAILABLE && offered != null) download(offered) else changed()
    }

    /** "Update now": an offered version is downloaded and verified first. CODE_OK = started, else why not. */
    private fun installNow(): Code {
        val offered = available
        if (UpdateCore.installNow(state) == UpdateCore.Install.DOWNLOAD_THEN_INSTALL && offered != null) {
            download(offered)
            if (state != UpdatePhase.UPDATE_PHASE_READY) return notReady()
        }
        return install()
    }

    /** No update can be installed: because the last step failed, or because there is none. */
    private fun notReady(): Code = if (fault == UpdateFault.UPDATE_FAULT_UNSPECIFIED) Code.CODE_UPDATE_NONE else Code.CODE_UPDATE_FAILED

    private fun myCode(): Int =
        runCatching {
            @Suppress("DEPRECATION")
            app.packageManager.getPackageInfo(app.packageName, 0).versionCode
        }.getOrDefault(0)

    /** The new phase; with a [why] the fault a peer shows its own text for, and [detail], the failed step's own text,
     *  for this host's log and under the fault on the phone. */
    private fun set(
        s: UpdatePhase,
        why: UpdateFault = UpdateFault.UPDATE_FAULT_UNSPECIFIED,
        detail: String = "",
    ) {
        if (why != UpdateFault.UPDATE_FAULT_UNSPECIFIED) Log.w(TAG, "update: $why $detail")
        state = s
        fault = why
        faultDetail = UpdateCore.faultDetail(why, detail)
        changed()
    }

    /** Keeps the CPU up for [block]: the phone suspends with its screen off even on the charger, and 30 Oct 2026 an
     *  install sat 44 s in suspend (5 s otherwise) while Play Protect's check ran. A successful install ends this
     *  process, which releases the lock. */
    private fun <T> awake(
        why: String,
        block: () -> T,
    ): T {
        val wl =
            (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hermessim:update-$why")
                .apply { setReferenceCounted(false) }
        wl.acquire(4 * 60_000L)
        try {
            return block()
        } finally {
            wl.release()
        }
    }

    private fun check() {
        if (state == UpdatePhase.UPDATE_PHASE_DOWNLOADING || state == UpdatePhase.UPDATE_PHASE_INSTALLING) return
        set(UpdatePhase.UPDATE_PHASE_CHECKING)
        // The check also tells the server which version this install runs (admin Fleet page; hashed id).
        val r =
            Api.postJson(
                "/releases/host/check",
                JSONObject()
                    .put("install_id", Api.installId(app))
                    .put("version", BuildConfigInfo.version(app))
                    .put("code", myCode())
                    .put("manufacturer", android.os.Build.MANUFACTURER)
                    .put("model", android.os.Build.MODEL)
                    .put("sdk", android.os.Build.VERSION.SDK_INT),
            )
        if (r == null) return checkFailed()
        prefs().edit().putLong("checked", System.currentTimeMillis()).apply()
        checked(r)
    }

    private fun checkFailed() {
        // A failed check must not throw away an update already downloaded and verified (it would block the
        // night install and "Update now" for a day).
        if (available != null && apkFile.exists()) {
            set(UpdatePhase.UPDATE_PHASE_READY)
            return
        }
        set(UpdatePhase.UPDATE_PHASE_FAILED, UpdateFault.UPDATE_FAULT_UNREACHABLE)
    }

    /** The server's answer [r] to a check: the newest releases' notes, then the newest one offered or downloaded. */
    private fun checked(r: JSONObject) {
        val list = r.optJSONArray("releases")
        // The notes ride in the Update group: the newest 3 versions, each text capped.
        notes = (0 until minOf(list?.length() ?: 0, 3)).mapNotNull { list?.optJSONObject(it) }.map(::note)
        val latest = list?.optJSONObject(0)
        if (latest == null || latest.optInt("code") <= myCode()) {
            available = null
            set(UpdatePhase.UPDATE_PHASE_IDLE)
            return
        }
        available = latest
        when (UpdateCore.afterCheck(auto(), downloaded(latest))) {
            UpdateCore.Next.DOWNLOAD -> download(latest)
            UpdateCore.Next.OFFER -> set(UpdatePhase.UPDATE_PHASE_AVAILABLE)
        }
    }

    /** A release's notes in every language the server has them, each cut to 600 characters. */
    private fun note(release: JSONObject): UpdateNote {
        val texts = release.optJSONObject("notes")
        val note = UpdateNote.newBuilder().setVersion(release.optString("version"))
        for (language in texts
            ?.keys()
            ?.asSequence()
            .orEmpty()
            .sorted()) {
            note.addTexts(UpdateText.newBuilder().setLanguage(language).setText(texts?.optString(language).orEmpty().take(600)))
        }
        return note.build()
    }

    /** [r]'s APK is already here (the download is kept when automatic updates are turned off). */
    private fun downloaded(r: JSONObject): Boolean {
        val sha = r.optJSONObject("apk")?.optString("sha256").orEmpty()
        return sha.isNotEmpty() && apkFile.exists() && sha256(apkFile) == sha
    }

    private fun download(r: JSONObject) {
        val apk = r.optJSONObject("apk") ?: return set(UpdatePhase.UPDATE_PHASE_FAILED, UpdateFault.UPDATE_FAULT_NO_PACKAGE)
        val sha = apk.optString("sha256")
        if (apkFile.exists() && sha256(apkFile) == sha) return verified()
        set(UpdatePhase.UPDATE_PHASE_DOWNLOADING)
        val tmp = File(app.filesDir, "update.part")
        val ok =
            awake("download") {
                runCatching {
                    val c = URL(apk.getString("url")).openConnection() as HttpURLConnection
                    c.connectTimeout = 15_000
                    c.readTimeout = 30_000
                    check(c.responseCode == 200) { "HTTP ${c.responseCode}" }
                    c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                    check(sha256(tmp) == sha) { "checksum mismatch" }
                    tmp.renameTo(apkFile)
                }
            }
        ok.exceptionOrNull()?.let {
            tmp.delete()
            return set(UpdatePhase.UPDATE_PHASE_FAILED, UpdateFault.UPDATE_FAULT_DOWNLOAD, it.message.orEmpty())
        }
        verified()
    }

    /** Same package, newer, and signed with the installed app's key (Android would refuse anything else). */
    private fun verified() {
        val pm = app.packageManager
        val info = pm.getPackageArchiveInfo(apkFile.path, PackageManager.GET_SIGNING_CERTIFICATES)
        val code = info?.longVersionCode ?: 0L
        val mine = pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val theirs =
            info
                ?.signingInfo
                ?.apkContentsSigners
                ?.map { it.toCharsString() }
                ?.toSet()
        val ours =
            mine.signingInfo
                ?.apkContentsSigners
                ?.map { it.toCharsString() }
                ?.toSet()
        // The APK itself must be the advertised, newer version (else it would "install" the same version nightly).
        val wrong = info?.packageName != app.packageName || code <= myCode() || code != (available?.optLong("code") ?: -1L)
        when {
            wrong -> {
                apkFile.delete()
                set(UpdatePhase.UPDATE_PHASE_FAILED, UpdateFault.UPDATE_FAULT_WRONG_PACKAGE, "${info?.packageName} code $code")
            }

            theirs == null || theirs != ours -> {
                set(UpdatePhase.UPDATE_PHASE_FAILED, UpdateFault.UPDATE_FAULT_WRONG_KEY)
            }

            else -> {
                Log.i(TAG, "update ${available?.optString("version")} downloaded and verified")
                set(UpdatePhase.UPDATE_PHASE_READY)
            }
        }
    }

    /** CODE_OK = started (the app is replaced and restarts), else why not. */
    private fun install(): Code = awake("install") { installAwake() }

    private fun installAwake(): Code {
        if (state != UpdatePhase.UPDATE_PHASE_READY) return Code.CODE_UPDATE_NONE
        if (CallRegistry.live()) return Code.CODE_IN_CALL
        set(UpdatePhase.UPDATE_PHASE_INSTALLING)
        Log.i(TAG, "installing update ${available?.optString("version")}")
        // The install replaces this process within a second or two: let "Installing" reach the phone first.
        Thread.sleep(1500)
        if (CallRegistry.live()) {
            set(UpdatePhase.UPDATE_PHASE_READY)
            return Code.CODE_IN_CALL // a call started during the pause
        }
        // A persistent system app can't be replaced with pm install: the module's APK is, and the phone restarts.
        Log.i(TAG, "update: replacing the module's app and restarting the phone")
        val out = Root.sh(UpdateCore.moduleInstall(apkFile.path, Root::q), 180_000).out.trim()
        // Success restarts the phone before we get here, usually; if we're still alive, it failed.
        val refused = out.contains("Permission denied", true) || out.contains("not allowed", true)
        // Still downloaded and verified: "Update now" can retry
        set(
            UpdatePhase.UPDATE_PHASE_READY,
            if (refused) UpdateFault.UPDATE_FAULT_ROOT_REFUSED else UpdateFault.UPDATE_FAULT_INSTALL,
            out.take(120),
        )
        return Code.CODE_UPDATE_FAILED
    }

    /** Daily check; night window: with automatic updates on, install a ready update the client has been told about
     *  (an hour ago at least: 18 Oct it installed 4 min after telling), unless postponed, never mid-call. */
    private val nightly =
        object : Runnable {
            override fun run() {
                h.postDelayed(this, 10 * 60_000)
                val now = System.currentTimeMillis()
                if (now - prefs().getLong("checked", 0) > DAY_MS) check()
                val code = available?.optInt("code") ?: return
                val night =
                    UpdateCore.Night(
                        auto = auto(),
                        ready = state == UpdatePhase.UPDATE_PHASE_READY,
                        hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
                        nowMs = now,
                        deferredUntilMs = prefs().getLong("deferred_until", 0),
                        toldAtMs = if (prefs().getBoolean("informed_$code", false)) prefs().getLong("informed_at_$code", 0) else 0,
                    )
                if (UpdateCore.nightInstall(night)) {
                    Log.i(TAG, "night window: installing the update")
                    install()
                }
            }
        }

    /** After an update: the embedded module's hermessimd replaces the running one if they differ (no call up). */
    private fun swapDaemonIfNeeded() {
        if (CallRegistry.live()) {
            h.postDelayed({ swapDaemonIfNeeded() }, 60_000)
            return
        }
        val abi = Onboarding.daemonAbi ?: return // no build for this phone: the module never installed
        runCatching { swapDaemon(abi) }.onFailure { Log.w(TAG, "hermessimd update check: $it") }
    }

    private fun swapDaemon(abi: String) {
        val zip = File(app.cacheDir, "module.zip")
        val fresh = File(app.cacheDir, "hermessimd")
        unpack(abi, zip, fresh)
        val installedSha = installedDaemonSha()
        when (UpdateCore.daemonSwap(installedSha, rolledBackSha(), sha256(fresh))) {
            UpdateCore.DaemonSwap.UNREADABLE -> {
                Log.w(TAG, "hermessimd: the installed build can't be read (no root?): left as it is")
            }

            UpdateCore.DaemonSwap.ROLLED_BACK -> {
                Log.w(TAG, "hermessimd: this app's build was rolled back by the module after failing; keeping the running one")
            }

            UpdateCore.DaemonSwap.REPLACE -> {
                replaceDaemon(fresh)
            }

            UpdateCore.DaemonSwap.KEEP -> {
                Unit
            }
        }
        if (installedSha != null) refreshModuleFiles(zip) // root calls too: not without root
        fresh.delete()
        zip.delete()
    }

    /** Copies the embedded module to [zip] and this phone's hermessimd out of it to [fresh]. */
    private fun unpack(
        abi: String,
        zip: File,
        fresh: File,
    ) {
        app.assets.open("module/hermessim-host-module.zip").use { i -> zip.outputStream().use { o -> i.copyTo(o) } }
        // The build customize.sh kept at install (bin/<abi>/hermessimd): a 32-bit phone must never get the 64-bit one
        ZipFile(zip).use { z ->
            z.getInputStream(z.getEntry("bin/$abi/hermessimd")).use { i -> fresh.outputStream().use { o -> i.copyTo(o) } }
        }
    }

    /**
     * The module's hermessimd sha256, null when it can't be read. Only a real checksum: with root refused this was su's
     * error text, so every app start "updated" a daemon it couldn't touch (APatch before its root switch, 4 Nov 2026).
     */
    private fun installedDaemonSha(): String? =
        Root
            .sh("sha256sum /data/adb/modules/hermessim-host/hermessimd")
            .out
            .substringBefore(' ')
            .trim()
            .takeIf { it.matches(Regex("[0-9a-f]{64}")) }

    /**
     * The build service.sh went back from to hermessimd.prev because it kept failing to start (it wrote its sha256
     * here): installing it again would only repeat that, at every app start (audit, 20 Oct 2026).
     */
    private fun rolledBackSha(): String =
        Root
            .sh("cat /data/adb/hermessim/daemon-rolled-back 2>/dev/null")
            .out
            .trim()
            .substringBefore(' ')
            .substringBefore('\n')
            .lowercase()

    private fun replaceDaemon(fresh: File) {
        val m = "/data/adb/modules/hermessim-host"
        // The running build is kept as hermessimd.prev: service.sh goes back to it if the new one won't start
        val r =
            Root.sh(
                "cp $m/hermessimd $m/hermessimd.prev; cp ${Root.q(fresh.path)} $m/hermessimd.tmp && chmod 755 $m/hermessimd.tmp && " +
                    "mv -f $m/hermessimd.tmp $m/hermessimd && kill -USR1 \$(pidof hermessimd)",
            )
        // USR1: the old daemon leaves the host silenced; the new one announces itself (DAEMON_UP -> reconnect)
        if (r.ok) {
            Log.i(TAG, "hermessimd updated from this app version (restarts in 2 s)")
        } else {
            Log.w(TAG, "hermessimd update FAILED: ${r.out.takeLast(120).trim()}")
        }
    }

    /**
     * The module's other files come from the version that installed the module, not from updates: the S20 FE kept a
     * 0.9.x service.sh after self-updating to 0.10 (no DND access for the volume fix, 18 Oct). Refresh them from this
     * version's embedded module when they differ; they take effect at the next boot, like a fresh install. The privapp
     * whitelist is only ever added to by new versions, so replacing it can't drop a permission this APK requests.
     */
    private fun refreshModuleFiles(zip: File) {
        val m = "/data/adb/modules/hermessim-host"
        val files =
            listOf(
                "service.sh",
                "sepolicy.rule",
                "module.prop",
                "system/etc/permissions/privapp-permissions-com.keremgok.hermessim.host.xml",
                // The call-end wake guard (Zygisk); modules installed before it have no zygisk/ folder yet
                "zygisk/arm64-v8a.so",
                "zygisk/armeabi-v7a.so",
                "hermessim-guard.dex",
            )
        ZipFile(zip).use { z ->
            for (name in files) {
                val e = z.getEntry(name) ?: continue
                val tmp = File(app.cacheDir, name.substringAfterLast('/'))
                z.getInputStream(e).use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                val have = Root.sh("sha256sum ${Root.q("$m/$name")} 2>/dev/null").out.substringBefore(' ')
                if (have != sha256(tmp)) {
                    val mode = if (name == "service.sh") "755" else "644"
                    val dst = "$m/$name"
                    val ok =
                        Root
                            .sh(
                                "mkdir -p ${Root.q(dst.substringBeforeLast('/'))} && cp ${Root.q(
                                    tmp.path,
                                )} ${Root.q(
                                    "$dst.tmp",
                                )} && chmod $mode ${Root.q("$dst.tmp")} && mv -f ${Root.q("$dst.tmp")} ${Root.q(dst)}",
                            ).ok
                    Log.i(TAG, "module $name ${if (ok) "updated (next boot)" else "update FAILED"}")
                }
                tmp.delete()
            }
        }
    }

    private fun sha256(f: File): String =
        MessageDigest.getInstance("SHA-256").let { md ->
            f.inputStream().use { i ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = i.read(buf)
                    if (n <
                        0
                    ) {
                        break
                    }
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }
}
