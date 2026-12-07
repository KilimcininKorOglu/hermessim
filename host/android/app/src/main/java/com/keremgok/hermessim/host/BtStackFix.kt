// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.os.Build
import android.util.Log
import org.json.JSONObject

/**
 * Switches "enhanced" control channels off in a Bluetooth stack that breaks on them: Qualcomm's own stack on Android 12
 * and older (Xiaomi's MIUI 14 on Android 12, among others).
 *
 * What happens there: a phone on Android 13 or newer pairs, reads that the host supports enhanced channels, and opens
 * them at once. Qualcomm's stack then marks the link as using them, but only sets up its bookkeeping for the plain
 * control channel when the phone has first announced the feature in writing, which Android never does before opening
 * them. From that moment it finds no bookkeeping for the plain channel, takes that for "a request is still being
 * answered", and throws away every request the phone sends on it ("Server Command Queue is not empty. Discard this
 * cmd."), silently, for the life of the link. The phone's next request waits 30 seconds for its answer and the phone
 * ends the link; the Hello never gets its turn. A Poco X3 NFC host and a Galaxy S25 Ultra did this through two days and
 * every reinstall (27-28 Nov 2026); the host's own record of the chip's traffic and the stack's log showed it, and the
 * stack's published source (gatt_sr.cc, gatt_main.cc) says why. iPhones don't open the channels, which is why the same
 * hosts pair with them.
 *
 * That stack reads one switch at its start, the system property [PROP] (on unless it says "false"). Off, the host no
 * longer says it supports the channels and no phone opens them; the protocol never used them. So: on a phone whose
 * Bluetooth library names that property (nothing else reads it), on Android 12 or older (a Xiaomi host on Android 13
 * pairs with the same kind of phone as it is), the host sets it to false once and, when no phone is paired, restarts
 * Bluetooth so it holds at once; a paired host gets it at its next restart, its working link is left alone.
 * [MARK] remembers that it was us, so giving the phone back ([Retire]) puts the switch back.
 */
object BtStackFix {
    private const val TAG = "HermesSimHost"
    const val PROP = "persist.vendor.btstack.enable.eatt"
    const val MARK = "/data/adb/hermessim/bt-enhanced-off"
    private const val LIBS = "/system/lib64/libbluetooth*.so /system_ext/lib64/libbluetooth*.so /system/lib/libbluetooth*.so /system_ext/lib/libbluetooth*.so"
    private const val UNSET = "unset"

    /** Whether to switch it off: the stack has the switch ([lib] names the library that reads it), it isn't off, and the Android is one that breaks. Pure. */
    fun needed(
        lib: String,
        value: String,
        sdk: Int,
    ): Boolean = lib.isNotEmpty() && value != "false" && sdk <= 32

    /** The library that reads the switch and the switch's value, from the probe's "lib=" and "val=" lines ([apply]). Pure. */
    fun parseProbe(out: String): Pair<String, String> {
        fun field(key: String) =
            out
                .lineSequence()
                .firstOrNull { it.startsWith(key) }
                ?.removePrefix(key)
                ?.trim()
                .orEmpty()
        return field("lib=") to field("val=")
    }

    /**
     * The shell lines that put the switch back as it was before the host turned it off, and drop [mark]. They do
     * nothing when [mark] is not there, so a phone the host never touched keeps what it has. Pure.
     */
    fun restoreScript(
        mark: String = MARK,
        prop: String = PROP,
    ): String =
        "if [ -f $mark ]; then " +
            "if [ \"\$(cat $mark)\" = $UNSET ]; then resetprop -p --delete $prop 2>/dev/null || setprop $prop true; " +
            "else setprop $prop \"\$(cat $mark)\"; fi; " +
            "rm -f $mark; fi"

    /**
     * Host start, background thread. [unpaired]: no phone is paired; [busy]: a Bluetooth link is up or a call is on
     * (then Bluetooth is not restarted now). Never throws.
     */
    fun apply(
        unpaired: () -> Boolean,
        busy: () -> Boolean,
    ) = runCatching {
        val r = Root.sh("l=\$(grep -l $PROP $LIBS 2>/dev/null | head -1); echo \"lib=\$l\"; echo \"val=\$(getprop $PROP)\"", 10_000)
        if (!r.ok && "lib=" !in r.out) return@runCatching
        val (lib, value) = parseProbe(r.out)
        if (needed(lib, value, Build.VERSION.SDK_INT)) switchOff(lib, value, unpaired, busy) else logLeftAlone(lib, value)
    }.onFailure { Log.w(TAG, "Bluetooth stack check failed: $it") }

    private fun logLeftAlone(
        lib: String,
        value: String,
    ) {
        if (lib.isEmpty()) return
        Log.i(
            TAG,
            "Bluetooth stack has the enhanced-channels switch (${lib.substringAfterLast(
                '/',
            )}): ${if (value == "false") "off already" else "left on (Android ${Build.VERSION.RELEASE})"}",
        )
    }

    private fun switchOff(
        lib: String,
        value: String,
        unpaired: () -> Boolean,
        busy: () -> Boolean,
    ) {
        // resetprop writes a persistent property whatever the property's own rules say; plain setprop where there is none
        val set =
            Root.sh(
                "mkdir -p /data/adb/hermessim; echo ${Root.q(value.ifEmpty { UNSET })} > $MARK; " +
                    "(resetprop -p $PROP false 2>/dev/null || setprop $PROP false); echo \"now=\$(getprop $PROP)\"",
                10_000,
            )
        val ok = "now=false" in set.out
        val restart = ok && unpaired() && !busy()
        Log.w(
            TAG,
            "Bluetooth stack breaks on enhanced control channels (${lib.substringAfterLast(
                '/',
            )}): switched them off -> ${if (ok) "ok" else "REFUSED"}" +
                if (!ok) {
                    ""
                } else if (restart) {
                    "; restarting Bluetooth so it holds now"
                } else {
                    "; it holds from Bluetooth's next start"
                },
        )
        if (!ok) Root.sh("rm -f $MARK", 5_000)
        // Detached, as the silent-link reset does it: if this app dies in those seconds Bluetooth must still come back on
        if (restart) Root.background("setsid sh -c 'svc bluetooth disable; sleep 2; svc bluetooth enable' </dev/null >/dev/null 2>&1 &")
        Diag.event(
            "bt_stack_fix",
            JSONObject()
                .put("what", if (ok) "enhanced channels off" else "refused")
                .put("restarted", restart)
                .put("lib", lib.substringAfterLast('/'))
                .put("was", value.ifEmpty { UNSET }),
            withLog = false,
        )
    }
}
