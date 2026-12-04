// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import java.security.MessageDigest

/** Names the signer of this app by the digest of its certificate (see [Compat.signer]). Pure. */
object SignerCore {
    /** The SHA-256 of the certificate as lower-case hex, 64 characters. */
    fun fingerprint(cert: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(cert).joinToString("") { "%02x".format(it) }
}
