// HermesSIM host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package com.keremgok.hermessim.host

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Caller audio waiting for the Bluetooth link ([AudioBridge]): the router adds packets, the sender takes them in batches. */
internal class AudioBacklog {
    private companion object {
        const val SIZE = 10 // 100 ms of caller audio waiting for the link, then the oldest goes
    }

    private val q = ArrayDeque<ByteArray>()
    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val st = IntArray(7) // frames in, frames out, writes, dropped, slowest write (ms), bytes out, ms blocked
    private var nextLog = SystemClock.elapsedRealtime() + 5000

    /** Lean ([LeanAudio]): two frames a write, never more than two radio packets' worth. */
    @Volatile var lean = false

    /** Queue one packet; true if the oldest had to go. */
    fun add(frame: ByteArray): Boolean =
        lock.withLock {
            q.addLast(frame)
            st[0]++
            CallAudioCheck.frameIn()
            var dropped = false
            while (q.size > SIZE) {
                q.removeFirst()
                st[3]++
                dropped = true
                CallAudioCheck.dropped()
            }
            ready.signal()
            dropped
        }

    /**
     * Wait for packets, then copy them into [buf]: (bytes, packets). Lean, a write holds two frames in
     * [LeanAudio.WRITE] bytes; a non-small link puts [SmallPackets.pack] frames (two) in each write, one long radio
     * packet's worth, and waits a little for the pair, up to [max] bytes; a backlog still shares a write. A link that
     * sends one frame a write keeps doing so.
     */
    fun take(
        buf: ByteArray,
        max: Int,
        alive: AtomicBoolean,
    ): Pair<Int, Int> =
        lock.withLock {
            while (q.isEmpty() && alive.get()) ready.await(200, TimeUnit.MILLISECONDS)
            val small = lean
            val pack = if (small) 2 else SmallPackets.pack
            val pairs = !small && pack > 1
            if (small || pairs) awaitPack(pack, alive)
            fillWrite(buf, if (small) LeanAudio.WRITE else max, pairs, pack)
        }

    /** Under the lock: copy frames into [buf] up to [room] bytes; in [pairs] mode stop at [pack] unless a backlog waits. */
    private fun fillWrite(
        buf: ByteArray,
        room: Int,
        pairs: Boolean,
        pack: Int,
    ): Pair<Int, Int> {
        val take = SmallPackets.framesForWrite(q.map { it.size }, room, pairs, pack)
        var n = 0
        repeat(take) {
            val f = q.removeFirst()
            System.arraycopy(f, 0, buf, n, f.size)
            n += f.size
        }
        return n to take
    }

    /** Under the lock: wait up to [LeanAudio.PAIR_WAIT_MS] (plus 10 ms per frame over two) for [target] frames. */
    private fun awaitPack(
        target: Int,
        alive: AtomicBoolean,
    ) {
        var left = TimeUnit.MILLISECONDS.toNanos(LeanAudio.PAIR_WAIT_MS + (target - 2) * 10L)
        while (q.size < target && alive.get() && left > 0) left = ready.awaitNanos(left)
    }

    /** Wake a sender waiting in [take] (the bridge is closing). */
    fun wake() = lock.withLock { ready.signalAll() }

    /**
     * Count one write of [bytes] that took [ms]. Every 5 s, the window's numbers if the link lagged (packets shared a
     * write, a drop, a slow write), else null: healthy calls already log every 5 s in the daemon's line.
     */
    fun wrote(
        frames: Int,
        bytes: Int,
        ms: Int,
        now: Long,
    ): String? =
        lock.withLock {
            st[1] += frames
            st[2]++
            if (ms > st[4]) st[4] = ms
            st[5] += bytes
            if (ms >= CallAudioCheck.BLOCKED_MS) st[6] += ms
            CallAudioCheck.wrote(frames, bytes, ms.toLong())
            if (now <= nextLog) return@withLock null
            nextLog = now + 5000
            val lagged = st[3] > 0 || st[2] < st[1] || st[4] >= 40
            val line =
                if (lagged) {
                    "frames=${st[1]}/${st[0]} writes=${st[2]} dropped=${st[3]} slowest write=${st[4]} ms " +
                        "bytes=${st[5]} blocked=${st[6]} ms"
                } else {
                    null
                }
            st.fill(0)
            line
        }
}

/**
 * Asks the daemon for lean frames on a Bluetooth channel whose host sends in small radio packets ([LeanAudio]); fed every
 * caller frame on the router thread. It asks at the first frame (the daemon has its audio client by then), then once a
 * second until it has asked: the host may learn what its link is during a call. When the daemon drops the cap by itself
 * ([AudioRouter.capEpoch]: the call moved to the internet, or a new daemon connection), the channel is no longer lean,
 * and its next frame asks again.
 */
internal class LeanAsk(
    private val backlog: AudioBacklog,
    private val alive: AtomicBoolean,
) {
    private companion object {
        const val TAG = "HermesSimHost"
        const val LOOK_MS = 1000L
    }

    private var lookedAt = 0L
    private var epoch = AudioRouter.capEpoch
    private var pending = false

    /** The daemon was asked on this channel: the cap is lifted when the channel ends. */
    @Volatile var asked = false
        private set

    fun frame(now: Long) {
        if (AudioRouter.capEpoch != epoch) restart()
        if (pending || now - lookedAt < LOOK_MS) return
        lookedAt = now
        LeanAudio.why(SmallPackets.small)?.let(::ask)
    }

    private fun restart() {
        epoch = AudioRouter.capEpoch
        if (pending) Log.i(TAG, "audio to the phone: the daemon dropped the frame cap, no longer lean")
        backlog.lean = false
        pending = false
        lookedAt = 0L
    }

    private fun ask(why: String) {
        pending = true
        asked = true
        val at = epoch
        Log.w(TAG, "audio to the phone: $why: asking the daemon for ${LeanAudio.FRAME}-byte frames, two a write")
        Daemon.frameMax(LeanAudio.FRAME) { ok ->
            if (!ok) Log.w(TAG, "audio to the phone: the daemon doesn't cap frames, staying as it is")
            if (ok && alive.get() && AudioRouter.capEpoch == at) {
                backlog.lean = true
                CallAudioCheck.leanOn()
            }
        }
    }
}
