// HermesSIM host. Copyright (C) 2026 Kerem Gök. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.content.Context
import android.util.Log

/**
 * What an older host stored for its Macs: entries of the form `id|address|name` in the "mac" preferences. The Mac
 * service is gone, so the host drops those bonds and the file ([RemovedMacs]). Pure (RemovedMacsTest).
 */
object RemovedMacsCore {
    private val ADDRESS = Regex("^[0-9A-F:]{17}$")

    /** The Bluetooth addresses of the stored Mac entries, each once; an entry without a valid address is skipped. */
    fun addresses(stored: Collection<String>): List<String> =
        stored
            .mapNotNull { entry -> entry.split('|', limit = 3).takeIf { it.size == 3 }?.get(1) }
            .filter { ADDRESS.matches(it) }
            .distinct()
}

/** The one-time cleanup of the Macs an older host knew. */
object RemovedMacs {
    private const val TAG = "HermesSimHost"
    private const val FILE = "mac"

    /**
     * Removes the Bluetooth bond of every stored Mac, then the preferences file. The file stays when one bond could
     * not be removed (Bluetooth off, root not ready), so the next start tries again. Off main: it runs root commands.
     * The log holds counts only, never an address or a name.
     */
    fun cleanup(ctx: Context) {
        val prefs = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (prefs.all.isEmpty()) return
        val addresses = RemovedMacsCore.addresses(prefs.getStringSet("peers", emptySet()).orEmpty())
        val failed = addresses.count { !RootBt.unbond(ctx, it) }
        if (failed > 0) {
            Log.w(TAG, "removed Macs: $failed of ${addresses.size} bonds could not be removed, trying again at the next start")
            return
        }
        if (!ctx.deleteSharedPreferences(FILE)) {
            Log.e(TAG, "removed Macs: the Mac list could not be deleted, trying again at the next start")
            return
        }
        Log.i(TAG, "removed Macs: ${addresses.size} bonds and the Mac list are gone")
    }
}
