package com.keremgok.hermessim.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The end-of-call Bluetooth look off the daemon queue. Measured on the host (19 Dec 2026): the look ran on that queue for
 * 1.24 s after CALL_END, and box mode's SCREEN_OFF waited behind it while the display was on.
 */
class CallEndLookTest {
    /** An executor that runs its tasks only when the test drains it. */
    private class Queue : Executor {
        private val tasks = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun drain() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    @Test fun aRequestQueuedAfterTheCallEndGoesOutBeforeTheLook() {
        val daemon = Queue()
        val looks = Queue()
        val end = CallEndLook<String>(looks, daemon)
        val seen = mutableListOf<String>()
        daemon.execute {
            end.ended({
                seen += "look"
                "hci"
            }) { seen += "check $it" }
        }
        daemon.execute { seen += "SCREEN_OFF" }
        daemon.drain()
        looks.drain()
        daemon.drain()
        // The check still gets the look's answer, after it
        assertEquals(listOf("SCREEN_OFF", "look", "check hci"), seen)
    }

    @Test fun aCallThatStartsBeforeTheLookIsInChecksTheEndedCallFirstAndOnce() {
        val daemon = Queue()
        val looks = Executors.newSingleThreadExecutor()
        val end = CallEndLook<String>(looks, daemon)
        val checks = mutableListOf<String?>()
        end.ended({
            Thread.sleep(200)
            "hci"
        }) { checks += it }
        // The next call's start, before it resets the call numbers: it waits for the look and checks the ended call
        end.finish()
        assertEquals(listOf<String?>("hci"), checks)
        looks.shutdown()
        assertTrue(looks.awaitTermination(5, TimeUnit.SECONDS))
        // The look's own hand-back to the daemon queue finds nothing left to check
        daemon.drain()
        assertEquals(listOf<String?>("hci"), checks)
    }
}
