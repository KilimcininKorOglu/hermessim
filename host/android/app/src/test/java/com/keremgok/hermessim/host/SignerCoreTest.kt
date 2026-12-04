// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** A report names its signer by the SHA-256 of the signing certificate, in lower-case hex (FIPS 180-4 vectors). */
class SignerCoreTest {
    @Test fun theDigestOfAbcIsTheStandardOne() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            SignerCore.fingerprint("abc".toByteArray()),
        )
    }

    @Test fun theDigestOfNothingIsTheStandardOne() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            SignerCore.fingerprint(ByteArray(0)),
        )
    }

    @Test fun everyDigestIs64LowerCaseHexCharactersAndDiffersPerCertificate() {
        for (n in 0..255) {
            val hex = SignerCore.fingerprint(byteArrayOf(n.toByte()))
            assertEquals(64, hex.length)
            assertEquals(hex.lowercase(), hex)
        }
        assertNotEquals(SignerCore.fingerprint(byteArrayOf(1)), SignerCore.fingerprint(byteArrayOf(2)))
    }
}
