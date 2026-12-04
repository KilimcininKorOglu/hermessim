// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BtStackFixTest {
    private val qti = "/system_ext/lib64/libbluetooth_qti.so"

    @Test fun onlyWhereTheStackHasTheSwitchAndBreaks() {
        assertTrue(BtStackFix.needed(qti, "", 31))                                         // never set: on by default
        assertTrue(BtStackFix.needed("/system/lib64/libbluetooth.so", "true", 30))
        assertTrue(BtStackFix.needed(qti, "true", 32))                                     // Android 12L is the last that breaks
        assertFalse(BtStackFix.needed(qti, "false", 31))                                   // off already
        assertFalse(BtStackFix.needed("", "", 31))                                         // another stack: nothing reads the switch
        assertFalse(BtStackFix.needed(qti, "", 33))                                        // Android 13 pairs as it is
    }

    @Test fun theProbeAnswerIsReadByItsLines() {
        assertEquals(qti to "false", BtStackFix.parseProbe("lib=$qti\nval=false\n"))
        assertEquals(qti to "", BtStackFix.parseProbe("lib=$qti\nval=\n"))
        // Noise around the lines, and no library found
        assertEquals("" to "true", BtStackFix.parseProbe("warning: x\nlib=\nval=true\n"))
    }

    @Test fun anAnswerWithoutTheLinesReadsAsNothingFound() {
        assertEquals("" to "", BtStackFix.parseProbe(""))
        assertEquals("" to "", BtStackFix.parseProbe("garbage\ntimeout"))
        // A line that only looks like one does not count, so the host does not switch a stack off on a guess
        assertEquals("" to "", BtStackFix.parseProbe("  lib=$qti\nxval=false"))
    }

    /** Runs [BtStackFix.restoreScript] in sh with stub property tools; returns what they were asked, one call per line. */
    private fun runRestore(mark: String?, resetpropWorks: Boolean = true): Pair<List<String>, Boolean> {
        val dir = Files.createTempDirectory("btfix").toFile()
        val log = File(dir, "calls.log")
        val markFile = File(dir, "mark")
        if (mark != null) markFile.writeText(mark)
        fun stub(name: String, exit: Int) = File(dir, name).apply {
            writeText("#!/bin/sh\necho \"$name \$*\" >> ${log.path}\nexit $exit\n"); setExecutable(true)
        }
        stub("resetprop", if (resetpropWorks) 0 else 1)
        stub("setprop", 0)
        val p = ProcessBuilder("/bin/sh", "-c", BtStackFix.restoreScript(markFile.path, BtStackFix.PROP))
            .redirectErrorStream(true).also { it.environment()["PATH"] = "${dir.path}:/usr/bin:/bin" }.start()
        assertTrue(p.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, p.exitValue())
        return (if (log.exists()) log.readLines() else emptyList()) to markFile.exists()
    }

    @Test fun aSwitchThatWasNeverSetIsDeletedAgain() {
        val (calls, markLeft) = runRestore("unset")
        assertEquals(listOf("resetprop -p --delete ${BtStackFix.PROP}"), calls)
        assertFalse(markLeft)
    }

    @Test fun aSwitchThatHadAValueGetsItBack() {
        val (calls, markLeft) = runRestore("true")
        assertEquals(listOf("setprop ${BtStackFix.PROP} true"), calls)
        assertFalse(markLeft)
    }

    @Test fun whereTheSwitchCannotBeDeletedItIsSetBackOn() {
        val (calls, markLeft) = runRestore("unset", resetpropWorks = false)
        assertEquals(listOf("resetprop -p --delete ${BtStackFix.PROP}", "setprop ${BtStackFix.PROP} true"), calls)
        assertFalse(markLeft)
    }

    @Test fun aPhoneTheHostNeverTouchedKeepsItsSwitch() {
        val (calls, markLeft) = runRestore(null)
        assertEquals(emptyList<String>(), calls)
        assertFalse(markLeft)
    }
}
