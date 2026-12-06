// The stepped route: call audio on MediaTek's older audio driver, opened in steps around its uplink selector.
// GPL-3.0-or-later. Builds on the Mac: the decisions, the order of the steps and the threads' hand-over are tested
// here against a model of that driver; audio.rs gives them the real PCMs and the main loop the real mixer.
//
// MediaTek's older driver ("common_int": MT6765, 6761, 6762, 6771, 6739, 6763) has no mixer control for a single link
// of the call's path: the phone's own call stream wires microphone -> modem and modem -> DAC inside the kernel as it
// starts. The same kernels carry MediaTek's "USB phone call" stream, one PCM with both directions: its capture side
// reads the modem's downlink, its playback side is put on the modem's uplink, and the uplink selector, set from
// "primary" to "usb" while that capture side is prepared, takes the phone's own microphone off the uplink. So this
// route is steps in an order, not a set of held controls:
//   1. wait until the phone's own call stream is up and take its rate: the kernel sets the modem's interface up anew
//      from the rate of OUR capture, so another rate than the call's would break the call
//   2. selector at "primary", open our capture and prepare it (the kernel links it to the modem's downlink there)
//   3. selector to "usb": the microphone leaves the uplink, our playback memory takes its place
//   4. open the playback side
// and all of it again when the phone's own stream was closed and started anew (its start links the microphone again).
// The selector is the main loop's to write (it owns the mixer and its crash breadcrumb): the capture thread asks for
// a step and waits for the answer. Built from the kernel's source and one such phone's inventory, with no such phone
// at hand: the call test decides.
#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::{Condvar, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use crate::protocol::{c_atoi, opus_rate_ok};

/// Set-ups tried for one call before it goes on without our audio: an open/close storm on a phone's audio hardware is
/// worse than a call without it.
pub const STEP_TRIES: u32 = 20;
/// The selector's items: the phone's own microphone on the uplink, or our stream's playback memory.
pub const AT_MICROPHONE: u8 = 0;
pub const AT_OUR_STREAM: u8 = 1;

/// The Opus rate for a stream of this rate: its own, or half of it for 32 kHz (which Opus has not: two samples become
/// one on the way in, one becomes two on the way out); 0 = a rate we can't run.
pub fn opus_rate_for(pcm_rate: i32) -> i32 {
    if opus_rate_ok(pcm_rate) {
        pcm_rate
    } else if pcm_rate == 32000 {
        16000
    } else {
        0
    }
}

/// The phone's own call stream as one look tells it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Voice {
    /// The kernel tells nothing of it.
    Unknown,
    /// Closed, or opened and not set up yet.
    Down,
    /// Set up or running, at this rate (0: not known); `started` is the time of its start in ns (0: not running yet,
    /// or not told).
    Up { rate: i32, started: i64 },
}

/// What the `status` proc file of the phone's call stream (its playback side) says.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ProcStatus {
    /// "closed", or opened and not set up yet (OPEN, SETUP, DISCONNECTED).
    Down,
    /// Set up or running; `started` is the time of its start in ns while it runs, else 0.
    SetUp { started: i64 },
}

/// The `status` proc file's text.
pub fn proc_status(text: &str) -> ProcStatus {
    let Some(at) = text.find("state:") else {
        return ProcStatus::Down;
    };
    let state = text[at + 6..].trim_start_matches(' ');
    if ["OPEN", "SETUP", "DISCONNECTED"]
        .iter()
        .any(|s| state.starts_with(s))
    {
        return ProcStatus::Down;
    }
    let started = if state.starts_with("RUNNING") {
        trigger_ns(text)
    } else {
        0
    };
    ProcStatus::SetUp { started }
}

/// "trigger_time: <sec>.<ns>" as ns, 0 when it can't be read.
fn trigger_ns(text: &str) -> i64 {
    let Some(at) = text.find("trigger_time:") else {
        return 0;
    };
    let Some((sec, rest)) = decimal_prefix(text[at + 13..].trim_start()) else {
        return 0;
    };
    let ns = rest
        .strip_prefix('.')
        .and_then(decimal_prefix)
        .map_or(0, |(ns, _)| ns);
    sec.saturating_mul(1_000_000_000).saturating_add(ns)
}

/// The leading decimal digits of `s` and what follows them; None without a digit.
fn decimal_prefix(s: &str) -> Option<(i64, &str)> {
    let end = s.find(|c: char| !c.is_ascii_digit()).unwrap_or(s.len());
    let value = s[..end].parse::<i64>().ok()?;
    Some((value, &s[end..]))
}

/// The rate in the `hw_params` proc file's text ("rate: 16000 (16000/1)"), 0 when it has none ("closed").
pub fn proc_rate(text: &str) -> i32 {
    text.find("rate:").map_or(0, |at| c_atoi(&text[at + 5..]))
}

/// The rate the codec was last set up for, from its playback and recording rate controls: the phone's call stream
/// sets both at the call's rate as it is prepared. Where they agree that is the rate; where another stream has changed
/// one since, the one that is a telephone rate; else 0.
pub fn codec_rate(play: i64, rec: i64) -> i32 {
    let phone = |r: i64| matches!(r, 8000 | 16000 | 32000);
    let rate = if (play > 0 && play == rec) || phone(play) {
        play
    } else if phone(rec) {
        rec
    } else {
        0
    };
    i32::try_from(rate).unwrap_or(0)
}

/// While our streams run: whether they close and the steps are taken again, and why. Gone, at another rate (only
/// where the stream itself tells its rate: the codec's last one is any stream's by now), or started anew (the kernel
/// has put the microphone back on the uplink then). `vstart` is the start ours was set up on, filled in by the first
/// look that tells it.
pub fn redo(look: Voice, by_proc: bool, pcm_rate: i32, vstart: &mut i64) -> Option<&'static str> {
    match look {
        Voice::Unknown => None,
        Voice::Down => Some("is gone"),
        Voice::Up { rate, started } => {
            if *vstart == 0 {
                *vstart = started;
            }
            if by_proc && rate != pcm_rate {
                Some("changed its rate")
            } else if started != 0 && started != *vstart {
                Some("was started anew")
            } else {
                None
            }
        }
    }
}

/// Both channels of the capture carry the modem's one downlink channel: the left one, in place, for `frames` frames.
pub fn take_left(buf: &mut [i16], frames: usize) {
    for i in 0..frames {
        buf[i] = buf[2 * i];
    }
}

/// 32 kHz to the encoder's 16, in place: `out` samples from twice as many, each kept with half of its two neighbours.
/// `before` is the sample ahead of this read's first, carried from the read before.
pub fn halve_rate(buf: &mut [i16], out: usize, before: &mut i32) {
    if out == 0 {
        return;
    }
    let last = i32::from(buf[2 * out - 1]);
    for i in 0..out {
        let prev = if i == 0 {
            *before
        } else {
            i32::from(buf[2 * i - 1])
        };
        let sum = prev + 2 * i32::from(buf[2 * i]) + i32::from(buf[2 * i + 1]);
        buf[i] = (sum / 4) as i16;
    }
    *before = last;
}

/// The decoder's 16 kHz to the stream's 32, both channels: each sample, and before it the one halfway from the sample
/// before (`prev`, carried from frame to frame). `out` holds 4 values per sample of `mono`.
pub fn double_rate(mono: &[i16], out: &mut [i16], prev: &mut i16) {
    for (i, &s) in mono.iter().enumerate() {
        let half = ((i32::from(*prev) + i32::from(s)) / 2) as i16;
        out[4 * i..4 * i + 4].copy_from_slice(&[half, half, s, s]);
        *prev = s;
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Level {
    Info,
    Warn,
    Error,
}

/// The capture side's view of the kernel and the main loop. audio.rs gives the real one, the tests a model.
pub trait StepPort {
    /// The call still runs.
    fn running(&self) -> bool;
    /// The phone's own call PCM and our stream's.
    fn pcms(&self) -> (i32, i32);
    /// A proc file of the phone's call stream ("status", "hw_params"); None when the kernel has none.
    fn read_proc(&mut self, file: &str) -> Option<String>;
    /// The phone's call stream asked through itself (a second opener): open and set up, and its start (ns, 0 when not
    /// running); None when it can't be asked this way.
    fn attach(&mut self) -> Option<(bool, i64)>;
    /// The mixer's view: is the phone's call PCM open (1 / 0, -1 = can't be told), and the codec's last rate (0 = not
    /// known, see [codec_rate]).
    fn mixer_look(&mut self) -> (i32, i32);
    /// The uplink selector at this item ([AT_MICROPHONE], [AT_OUR_STREAM]), by the main loop; true when written.
    fn select(&mut self, item: u8) -> bool;
    fn open_capture(&mut self, rate: i32) -> bool;
    fn prepare_capture(&mut self) -> bool;
    fn close_capture(&mut self);
    fn sleep_ms(&mut self, ms: u64);
    fn now_sec(&self) -> i64;
    fn log(&mut self, level: Level, line: &str);
}

/// How the phone's own call stream is told apart across looks, and which start our last set-up was for.
#[derive(Default)]
pub struct VoiceTracker {
    by_proc: bool,
    held_before: bool,
    at: i64,
    rate: i32,
}

impl VoiceTracker {
    /// Is the phone's own call stream up, at which rate, and which of its starts is this?
    ///   - kernels up to 4.14 have a status and a hw_params file per stream: both answers, and the start's time
    ///   - newer ones (Android 11 on) are asked through the stream itself; where even that fails, a stream found open
    ///     at two looks in a row counts as up: the phone's audio software opens and starts it in one go. The rate
    ///     then is what the codec was last set up for: right at the stream's start, and whatever is set up after it
    ///     changes it, so a set-up for a start we set up before keeps that one's rate.
    pub fn up(&mut self, p: &mut impl StepPort) -> Voice {
        if let Some(v) = voice_proc(p) {
            self.by_proc = true;
            return v;
        }
        self.by_proc = false;
        let (held, codec) = p.mixer_look();
        let (up, started) = match p.attach() {
            Some(told) => told,
            None if held < 0 => return Voice::Unknown,
            None => {
                let up = held == 1 && self.held_before;
                self.held_before = held == 1;
                (up, 0)
            }
        };
        if !up {
            return Voice::Down;
        }
        let rate = if started != 0 && started == self.at && self.rate != 0 {
            self.rate
        } else {
            codec
        };
        Voice::Up { rate, started }
    }

    /// The last look's rate was the stream's own word (its proc files), not the codec's last.
    pub fn by_proc(&self) -> bool {
        self.by_proc
    }

    fn set_up_for(&mut self, started: i64, rate: i32) {
        self.at = started;
        self.rate = rate;
    }
}

/// The phone's call stream from its proc files; None when the kernel has none.
fn voice_proc(p: &mut impl StepPort) -> Option<Voice> {
    let status = p.read_proc("status")?;
    let ProcStatus::SetUp { started } = proc_status(&status) else {
        return Some(Voice::Down);
    };
    let rate = proc_rate(&p.read_proc("hw_params")?);
    Some(if rate > 0 {
        Voice::Up { rate, started }
    } else {
        Voice::Down
    })
}

/// A look whose stream is up at a rate we can run: (rate, start).
fn usable(look: Voice) -> Option<(i32, i64)> {
    match look {
        Voice::Up { rate, started } if opus_rate_for(rate) != 0 => Some((rate, started)),
        _ => None,
    }
}

/// Steps 1 to 3: waits for the phone's own call stream, then selector at the microphone, our capture opened and
/// prepared, selector at our stream. The rate and the start of the phone's stream it was set up on; None when the call
/// ended while waiting, or after [STEP_TRIES] set-ups that failed. A failed set-up closes what it opened.
pub fn set_up(
    p: &mut impl StepPort,
    v: &mut VoiceTracker,
    shared: &StepShared,
) -> Option<(i32, i64)> {
    let mut said = None;
    let mut tries = 0u32;
    while p.running() {
        let look = v.up(p);
        let Some((rate, started)) = usable(look) else {
            note_waiting(p, look, &mut said);
            p.sleep_ms(50);
            continue;
        };
        tries += 1;
        if tries > STEP_TRIES {
            let line =
                format!("stepped route: {STEP_TRIES} set-ups failed, giving up for this call");
            p.log(Level::Error, &line);
            return None;
        }
        if let Err(why) = steps(p, rate) {
            let line = format!("stepped route: {why} (try {tries} of {STEP_TRIES})");
            p.log(Level::Warn, &line);
            if p.running() {
                p.sleep_ms(500);
            }
            continue;
        }
        v.set_up_for(started, rate);
        shared.publish(rate);
        say_up(p, v, shared, rate);
        return Some((rate, started));
    }
    None
}

/// The steps themselves; a failed one closes the capture it opened.
fn steps(p: &mut impl StepPort, rate: i32) -> Result<(), &'static str> {
    if !p.select(AT_MICROPHONE) {
        return Err("the uplink selector was not put at the phone's microphone");
    }
    if !p.open_capture(rate) {
        return Err("the capture side did not open");
    }
    let failed = if !p.prepare_capture() {
        "the capture side did not prepare"
    } else if !p.select(AT_OUR_STREAM) {
        "the uplink selector was not put at our stream"
    } else {
        return Ok(());
    };
    p.close_capture();
    Err(failed)
}

fn say_up(p: &mut impl StepPort, v: &VoiceTracker, shared: &StepShared, rate: i32) {
    let (steps, _) = shared.totals();
    let whose = if v.by_proc() {
        "its own word"
    } else {
        "the codec's"
    };
    let line = format!(
        "stepped route up (set-up {} of this call): pcm {} at the call stream's {} Hz ({}), microphone off the uplink",
        steps,
        p.pcms().1,
        rate,
        whose
    );
    p.log(Level::Info, &line);
}

/// Why nothing is set up yet, every 10 s at most.
fn note_waiting(p: &mut impl StepPort, look: Voice, said: &mut Option<i64>) {
    let now = p.now_sec();
    if said.is_some_and(|at| now - at < 10) {
        return;
    }
    *said = Some(now);
    let pcm = p.pcms().0;
    let (level, line) = match look {
        Voice::Unknown => (
            Level::Warn,
            format!("stepped route: the kernel doesn't tell of the phone's call stream (pcm {pcm}): waiting"),
        ),
        Voice::Down => (
            Level::Info,
            format!("stepped route: waiting for the phone's own call stream (pcm {pcm})"),
        ),
        Voice::Up { rate: 0, .. } => (
            Level::Warn,
            "stepped route: the phone's call stream is up, its rate is not known: waiting".to_string(),
        ),
        Voice::Up { rate, .. } => (
            Level::Warn,
            format!("stepped route: the phone's call stream runs at {rate} Hz, a rate we can't run: waiting"),
        ),
    };
    p.log(level, &line);
}

/// The playback side's view of the kernel.
pub trait PlayPort {
    fn running(&self) -> bool;
    fn open_playback(&mut self, rate: i32) -> bool;
    fn close_playback(&mut self);
    fn sleep_ms(&mut self, ms: u64);
}

/// Step 4: once the capture side has the route up, the playback side at its rate. The rate and the set-up it was opened
/// for; None when the call ended. A route taken down while this opened is let go again.
pub fn play_open(p: &mut impl PlayPort, shared: &StepShared) -> Option<(i32, u32)> {
    while p.running() {
        let Some((rate, gen)) = shared.claim_ready(Duration::from_millis(100)) else {
            continue;
        };
        let opened = p.open_playback(rate);
        if opened && shared.current(gen) {
            return Some((rate, gen));
        }
        if opened {
            p.close_playback();
        }
        shared.set_play_open(false);
        if !opened && p.running() {
            p.sleep_ms(500);
        }
    }
    None
}

/// What the capture thread, the playback thread and the main loop hand each other for one call.
struct Hand {
    /// The selector item the capture thread asks for, and the main loop's answer.
    want: Option<u8>,
    answered: bool,
    ok: bool,
    /// The call ended: nobody waits any longer.
    ended: bool,
    /// The route is up, at this rate, for this set-up (a number that grows with every set-up).
    ready: bool,
    rate: i32,
    gen: u32,
    /// The playback side has its stream open (the capture side closes after it).
    play_open: bool,
    /// Set-ups this call.
    steps: u32,
}

const NEW_HAND: Hand = Hand {
    want: None,
    answered: false,
    ok: false,
    ended: false,
    ready: false,
    rate: 0,
    gen: 0,
    play_open: false,
    steps: 0,
};

pub struct StepShared {
    hand: Mutex<Hand>,
    cond: Condvar,
    /// Written to when a step is asked, so the main loop's poll wakes, and read by the main loop: one eventfd on the
    /// phone (both the same), a pipe's two ends in the tests; -1 = none.
    wake_fd: AtomicI32,
    poll_fd: AtomicI32,
}

impl StepShared {
    pub const fn new() -> Self {
        Self {
            hand: Mutex::new(NEW_HAND),
            cond: Condvar::new(),
            wake_fd: AtomicI32::new(-1),
            poll_fd: AtomicI32::new(-1),
        }
    }

    /// Take the lock even when a thread panicked while holding it: the values stay valid.
    fn lock(&self) -> MutexGuard<'_, Hand> {
        self.hand.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// The fd the main loop polls and reads, and the one an ask writes to.
    pub fn set_fds(&self, poll: i32, wake: i32) {
        self.poll_fd.store(poll, Ordering::Relaxed);
        self.wake_fd.store(wake, Ordering::Relaxed);
    }

    pub fn poll_fd(&self) -> i32 {
        self.poll_fd.load(Ordering::Relaxed)
    }

    /// A call starts: nothing set up, nothing asked.
    pub fn begin(&self) {
        *self.lock() = NEW_HAND;
    }

    /// The call ends: whoever waits for a step or for the route lets go now. Its totals stay.
    pub fn end(&self) {
        let mut h = self.lock();
        h.ended = true;
        h.ready = false;
        self.cond.notify_all();
    }

    /// Main loop: the step asked and not answered yet, if any. The poll fd is drained first; a read that finds
    /// nothing (EAGAIN) is no error, any other is, and the ask is still looked at (it is kept apart from the fd).
    pub fn take(&self) -> (Option<u8>, std::io::Result<()>) {
        let drained = self.drain();
        let h = self.lock();
        let want = if h.ended || h.answered { None } else { h.want };
        (want, drained)
    }

    fn drain(&self) -> std::io::Result<()> {
        let fd = self.poll_fd();
        if fd < 0 {
            return Ok(());
        }
        let mut n = [0u8; 8];
        if unsafe { libc::read(fd, n.as_mut_ptr().cast(), n.len()) } >= 0 {
            return Ok(());
        }
        let e = std::io::Error::last_os_error();
        if e.kind() == std::io::ErrorKind::WouldBlock {
            Ok(())
        } else {
            Err(e)
        }
    }

    /// Main loop: the answer to the step asked.
    pub fn done(&self, ok: bool) {
        let mut h = self.lock();
        h.ok = ok;
        h.answered = true;
        self.cond.notify_all();
    }

    /// Capture thread: ask the main loop for the selector at `item` and wait for its answer, `timeout` at the longest;
    /// a call that ends lets go at once. Without a wake-up nobody would hear the ask: false at once.
    pub fn ask(&self, item: u8, timeout: Duration) -> bool {
        let fd = self.wake_fd.load(Ordering::Relaxed);
        if fd < 0 {
            return false;
        }
        let until = Instant::now() + timeout;
        let mut h = self.lock();
        h.want = Some(item);
        h.answered = false;
        h.ok = false;
        let one = 1u64.to_ne_bytes();
        if unsafe { libc::write(fd, one.as_ptr().cast(), one.len()) } != one.len() as isize {
            h.want = None;
            return false;
        }
        while !h.answered && !h.ended {
            let Some(left) = until.checked_duration_since(Instant::now()) else {
                break;
            };
            h = self
                .cond
                .wait_timeout(h, left)
                .unwrap_or_else(PoisonError::into_inner)
                .0;
        }
        let ok = h.answered && h.ok;
        h.want = None;
        ok
    }

    /// Capture thread: the route is up at this rate (a new set-up: the playback side opens anew).
    pub fn publish(&self, rate: i32) {
        let mut h = self.lock();
        h.rate = rate;
        h.gen = h.gen.wrapping_add(1);
        h.ready = true;
        h.steps += 1;
        self.cond.notify_all();
    }

    /// Capture thread, before it closes its capture: the playback side goes first (its memory is what the kernel has
    /// on the modem's uplink), a quarter of a second at the longest (the playback loop looks every 10 ms).
    pub fn down(&self) {
        self.lock().ready = false;
        for _ in 0..50 {
            if !self.lock().play_open {
                return;
            }
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    /// Playback thread: the route's rate and set-up once it is up, and the playback side marked open in the same hold
    /// of the lock (a [StepShared::down] after this waits for it); None when the call ended or `timeout` passed.
    pub fn claim_ready(&self, timeout: Duration) -> Option<(i32, u32)> {
        let until = Instant::now() + timeout;
        let mut h = self.lock();
        while !h.ready && !h.ended {
            let left = until.checked_duration_since(Instant::now())?;
            h = self
                .cond
                .wait_timeout(h, left)
                .unwrap_or_else(PoisonError::into_inner)
                .0;
        }
        h.play_open = h.ready;
        h.ready.then_some((h.rate, h.gen))
    }

    /// Playback thread: the route it opened for is still up.
    pub fn current(&self, gen: u32) -> bool {
        let h = self.lock();
        h.ready && h.gen == gen
    }

    pub fn set_play_open(&self, open: bool) {
        self.lock().play_open = open;
    }

    /// Set-ups this call and the rate of the last one.
    pub fn totals(&self) -> (u32, i32) {
        let h = self.lock();
        (h.steps, h.rate)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicBool;
    use std::sync::Arc;

    #[test]
    fn a_rate_opus_lacks_is_run_at_half_or_not_at_all() {
        for r in [8000, 12000, 16000, 24000, 48000] {
            assert_eq!(opus_rate_for(r), r);
        }
        assert_eq!(opus_rate_for(32000), 16000);
        for r in [0, 11025, 22050, 44100, 96000] {
            assert_eq!(opus_rate_for(r), 0);
        }
    }

    /// The kernel's proc files of a stream (sound/core/pcm.c: snd_pcm_substream_proc_status_read, ..._hw_params_read).
    #[test]
    fn the_proc_files_tell_whether_the_stream_is_set_up_its_start_and_its_rate() {
        let running = "state: RUNNING\nowner_pid   : 612\ntrigger_time: 101.000123456\ntstamp      : 0.000000000\n";
        assert_eq!(
            proc_status(running),
            ProcStatus::SetUp {
                started: 101_000_123_456
            }
        );
        assert_eq!(
            proc_status("state: PREPARED\nowner_pid   : 612\n"),
            ProcStatus::SetUp { started: 0 }
        );
        assert_eq!(
            proc_status("state: XRUN\n"),
            ProcStatus::SetUp { started: 0 }
        );
        for down in [
            "closed\n",
            "state: OPEN\n",
            "state: SETUP\n",
            "state: DISCONNECTED\n",
            "",
        ] {
            assert_eq!(proc_status(down), ProcStatus::Down, "{down:?}");
        }
        // A running stream whose start can't be read is still up
        assert_eq!(
            proc_status("state: RUNNING\n"),
            ProcStatus::SetUp { started: 0 }
        );
        let hw = "access: RW_INTERLEAVED\nformat: S16_LE\nsubformat: STD\nchannels: 2\nrate: 16000 (16000/1)\n";
        assert_eq!(proc_rate(hw), 16000);
        assert_eq!(proc_rate("closed\n"), 0);
    }

    /// The codec's two rate controls: the rate both agree on, else a telephone rate one of them still has.
    #[test]
    fn the_codecs_rate_is_the_one_both_agree_on_or_a_telephone_rate() {
        assert_eq!(codec_rate(16000, 16000), 16000);
        assert_eq!(codec_rate(48000, 48000), 48000);
        assert_eq!(codec_rate(44100, 44100), 44100);
        assert_eq!(codec_rate(48000, 16000), 16000);
        assert_eq!(codec_rate(8000, 48000), 8000);
        assert_eq!(codec_rate(32000, 44100), 32000);
        assert_eq!(codec_rate(48000, 44100), 0);
        assert_eq!(codec_rate(0, 0), 0);
        assert_eq!(codec_rate(-1, -1), 0);
    }

    #[test]
    fn our_streams_are_set_up_again_when_the_phones_stream_is_gone_changes_or_restarts() {
        let up = |rate, started| Voice::Up { rate, started };
        let mut vstart = 0;
        // The first look that tells the start fills it in
        assert_eq!(redo(up(16000, 5), true, 16000, &mut vstart), None);
        assert_eq!(vstart, 5);
        assert_eq!(redo(up(16000, 5), true, 16000, &mut vstart), None);
        assert_eq!(redo(Voice::Down, true, 16000, &mut vstart), Some("is gone"));
        assert_eq!(redo(Voice::Unknown, false, 16000, &mut vstart), None);
        assert_eq!(
            redo(up(8000, 5), true, 16000, &mut vstart),
            Some("changed its rate")
        );
        // The codec's rate is any stream's by now: only the stream's own word counts
        assert_eq!(redo(up(48000, 5), false, 16000, &mut vstart), None);
        assert_eq!(
            redo(up(16000, 6), true, 16000, &mut vstart),
            Some("was started anew")
        );
        // A look that does not tell the start says nothing about one
        assert_eq!(redo(up(16000, 0), false, 16000, &mut vstart), None);
    }

    #[test]
    fn the_left_channel_is_kept() {
        let mut buf = [1, -1, 2, -2, 3, -3];
        take_left(&mut buf, 3);
        assert_eq!(buf[..3], [1, 2, 3]);
    }

    /// 32 kHz to 16: each kept sample with half of its two neighbours, (before + 2 x + after) / 4.
    #[test]
    fn halving_the_rate_keeps_each_sample_with_half_its_neighbours() {
        let mut buf = [400, 800, 1200, 1600, -400, -800];
        let mut before = 0;
        halve_rate(&mut buf, 3, &mut before);
        // (0 + 800 + 800) / 4, (800 + 2400 + 1600) / 4, (1600 - 800 - 800) / 4
        assert_eq!(buf[..3], [400, 1200, 0]);
        assert_eq!(before, -800);
        // The next read starts from the last sample of this one
        let mut next = [4000, 0];
        halve_rate(&mut next, 1, &mut before);
        assert_eq!(next[0], (-800 + 8000) / 4);
    }

    /// 16 kHz to 32, stereo: each sample is preceded by the one halfway from the sample before.
    #[test]
    fn doubling_the_rate_puts_a_halfway_sample_before_each() {
        let mut out = [0i16; 8];
        let mut prev = 100;
        double_rate(&[300, -300], &mut out, &mut prev);
        assert_eq!(out, [200, 200, 300, 300, 0, 0, -300, -300]);
        assert_eq!(prev, -300);
    }

    // ------------------------------------------------------------------ a model of the driver
    //
    // What the kernel source says ("common_int": mtk-soc-pcm-voice-md1.c, mtk-soc-pcm-voice-usb.c,
    // mtk-soc-afe-control.c, the MT6357 codec):
    //   - the phone's own call stream, as it starts, links microphone -> modem and modem -> DAC, takes one user of the
    //     microphone path and sets the modem's interface to its rate; its close undoes each and switches the interface
    //     off
    //   - the USB-call stream's capture, as it is prepared, links the modem to its memory, sets the modem's interface
    //     up from ITS rate, and puts on the uplink what the selector names: the microphone (one more user of its path)
    //     or the stream's playback memory; its close takes off what the selector names then and switches the interface
    //     off
    //   - the selector, written from "primary" to "usb" while that capture is prepared, takes the microphone off the
    //     uplink (one user less) and puts the playback memory there; any other write only stores the value
    //   - the microphone path's user count never goes below zero (the driver says "user count < 0" and carries on)
    //   - the codec keeps the rate of the last stream prepared, playback and recording apart
    // A kernel up to 4.14 tells of each stream in proc files; a newer one does not, and is asked through the stream.

    #[derive(Default)]
    struct Model {
        mic_to_modem: bool,
        dl2_to_modem: bool,
        modem_to_awb: bool,
        modem_on: bool,
        modem_rate: i32,
        mic_users: i32,
        below_zero: u32,
        select: u8,
        cap_open: bool,
        cap_prepared: bool,
        cap_rate: i32,
        play_open: bool,
        voice_open: bool,
        voice_rate: i32,
        trigger: i64,
        dac: i64,
        adc: i64,
        /// The kernel has the per-stream proc files / a stream can be asked through itself / the mixer can tell
        /// whether the phone's call PCM is open.
        proc_files: bool,
        attach_works: bool,
        held_known: bool,
        opened_early: u32,
        capture_closed_before_playback: u32,
        fail_prepare: u32,
        /// Selector writes that fail, once each, by the item written.
        fail_select: Vec<u8>,
        looks_since_on: u32,
        events: Vec<String>,
        // The script: the call runs until `stop_at` ms; the phone starts its stream at `voice_at` ms
        running: bool,
        slept: u64,
        stop_at: Option<u64>,
        voice_at: Option<(u64, i32)>,
    }

    impl Model {
        /// A kernel up to 4.14 (proc files), the call running, the phone's stream down.
        fn new() -> Self {
            Self {
                proc_files: true,
                running: true,
                stop_at: Some(60_000),
                ..Self::default()
            }
        }

        fn mic_user(&mut self, more: bool) {
            if more {
                self.mic_users += 1;
            } else {
                self.mic_users -= 1;
                if self.mic_users < 0 {
                    self.mic_users = 0;
                    self.below_zero += 1;
                }
            }
        }

        /// The phone's own audio software starts the call's stream / closes it.
        fn phone_stream(&mut self, on: bool, rate: i32) {
            self.voice_open = on;
            self.mic_to_modem = on;
            self.modem_on = on;
            self.mic_user(on);
            if on {
                self.voice_rate = rate;
                self.modem_rate = rate;
                self.dac = i64::from(rate);
                self.adc = i64::from(rate);
                self.trigger += 1;
                self.looks_since_on = 0;
            }
        }

        fn links_as_wanted(&self) -> bool {
            !self.mic_to_modem && self.dl2_to_modem && self.modem_to_awb && self.modem_on
        }

        fn count(&self, event: &str) -> usize {
            self.events.iter().filter(|e| e.starts_with(event)).count()
        }
    }

    impl StepPort for Model {
        fn running(&self) -> bool {
            self.running
        }
        fn pcms(&self) -> (i32, i32) {
            (2, 26)
        }
        fn read_proc(&mut self, file: &str) -> Option<String> {
            if !self.proc_files {
                return None;
            }
            Some(match (file, self.voice_open) {
                (_, false) => "closed\n".to_string(),
                ("status", true) => format!(
                    "state: RUNNING\nowner_pid   : 612\ntrigger_time: {}.000123456\n",
                    self.trigger
                ),
                _ => format!(
                    "access: RW_INTERLEAVED\nchannels: 2\nrate: {} ({}/1)\n",
                    self.voice_rate, self.voice_rate
                ),
            })
        }
        fn attach(&mut self) -> Option<(bool, i64)> {
            if !self.attach_works {
                return None;
            }
            let started = if self.voice_open {
                self.trigger * 1_000_000_000 + 123_456
            } else {
                0
            };
            Some((self.voice_open, started))
        }
        fn mixer_look(&mut self) -> (i32, i32) {
            if self.voice_open {
                self.looks_since_on += 1;
            }
            let held = if self.held_known {
                i32::from(self.voice_open)
            } else {
                -1
            };
            (held, codec_rate(self.dac, self.adc))
        }
        fn select(&mut self, item: u8) -> bool {
            if let Some(i) = self.fail_select.iter().position(|&f| f == item) {
                self.fail_select.remove(i);
                return false;
            }
            self.events.push(format!("select {item}"));
            if self.cap_prepared && self.select == AT_MICROPHONE && item == AT_OUR_STREAM {
                self.mic_to_modem = false;
                self.mic_user(false);
                self.dl2_to_modem = true;
            }
            self.select = item;
            true
        }
        fn open_capture(&mut self, rate: i32) -> bool {
            if !self.voice_open {
                self.opened_early += 1;
            }
            self.events.push(format!("open capture {rate}"));
            self.cap_open = true;
            self.cap_rate = rate;
            true
        }
        fn prepare_capture(&mut self) -> bool {
            if self.fail_prepare > 0 {
                self.fail_prepare -= 1;
                return false;
            }
            self.events.push("prepare capture".to_string());
            if self.select == AT_MICROPHONE {
                self.mic_user(true);
                self.mic_to_modem = true;
            } else {
                self.dl2_to_modem = true;
            }
            self.modem_to_awb = true;
            self.modem_rate = self.cap_rate;
            self.modem_on = true;
            self.adc = i64::from(self.cap_rate);
            self.cap_prepared = true;
            true
        }
        fn close_capture(&mut self) {
            self.events.push("close capture".to_string());
            if self.play_open {
                self.capture_closed_before_playback += 1;
            }
            if self.cap_prepared {
                if self.select == AT_MICROPHONE {
                    self.mic_user(false);
                    self.mic_to_modem = false;
                } else {
                    self.dl2_to_modem = false;
                }
                self.modem_to_awb = false;
                self.modem_on = false;
            }
            self.cap_prepared = false;
            self.cap_open = false;
        }
        fn sleep_ms(&mut self, ms: u64) {
            self.slept += ms;
            if let Some((at, rate)) = self.voice_at {
                if self.slept >= at {
                    self.voice_at = None;
                    self.phone_stream(true, rate);
                }
            }
            if self.stop_at.is_some_and(|at| self.slept >= at) {
                self.running = false;
            }
        }
        fn now_sec(&self) -> i64 {
            (self.slept / 1000) as i64
        }
        fn log(&mut self, _level: Level, line: &str) {
            self.events.push(format!("log {line}"));
        }
    }

    fn opens(m: &Model) -> Vec<&str> {
        m.events
            .iter()
            .filter(|e| !e.starts_with("log"))
            .map(String::as_str)
            .collect()
    }

    /// An incoming call, answered: CALL_START comes before the phone's own stream. Nothing of ours is opened before
    /// it; then the steps in their order, at the call's rate.
    #[test]
    fn nothing_opens_before_the_phones_stream_then_the_steps_run_in_order() {
        let mut m = Model::new();
        m.voice_at = Some((300, 16000));
        let shared = StepShared::new();
        let mut v = VoiceTracker::default();
        let got = set_up(&mut m, &mut v, &shared);
        assert_eq!(got, Some((16000, 1_000_123_456)));
        assert_eq!(m.opened_early, 0);
        assert!(m.slept >= 300);
        assert_eq!(
            opens(&m),
            [
                "select 0",
                "open capture 16000",
                "prepare capture",
                "select 1"
            ]
        );
        assert!(
            m.links_as_wanted(),
            "microphone off the uplink, our playback on it"
        );
        assert_eq!(m.modem_rate, 16000);
        assert_eq!((m.mic_users, m.below_zero), (1, 0));
        assert_eq!(shared.totals(), (1, 16000));
        assert!(v.by_proc());
    }

    /// The phone closes its call stream and starts it anew (a change of its route): the kernel puts the microphone
    /// back on the uplink, so ours close and are set up again.
    #[test]
    fn a_new_start_of_the_phones_stream_is_set_up_again() {
        let mut m = Model::new();
        m.phone_stream(true, 16000);
        let shared = StepShared::new();
        let mut v = VoiceTracker::default();
        let Some((rate, mut vstart)) = set_up(&mut m, &mut v, &shared) else {
            panic!("no set-up for a stream that is up");
        };
        m.phone_stream(false, 0);
        m.phone_stream(true, 16000);
        assert!(
            m.mic_to_modem,
            "the kernel has the microphone on the uplink again"
        );
        let look = v.up(&mut m);
        assert_eq!(
            redo(look, v.by_proc(), rate, &mut vstart),
            Some("was started anew")
        );
        shared.down();
        m.close_capture();
        assert_eq!(set_up(&mut m, &mut v, &shared).map(|s| s.0), Some(16000));
        assert!(m.links_as_wanted());
        assert_eq!((m.mic_users, m.below_zero), (1, 0));
        assert_eq!(shared.totals().0, 2);
    }

    /// The call ends: the phone closes its stream, then ours close. No link is left and the microphone path's count
    /// was never asked below zero.
    #[test]
    fn after_the_call_no_link_and_no_user_is_left() {
        let mut m = Model::new();
        m.phone_stream(true, 16000);
        let shared = StepShared::new();
        assert_eq!(
            set_up(&mut m, &mut VoiceTracker::default(), &shared).map(|s| s.0),
            Some(16000)
        );
        assert!(m.links_as_wanted());
        m.phone_stream(false, 0);
        shared.end();
        m.close_capture();
        assert!(!m.mic_to_modem && !m.dl2_to_modem && !m.modem_to_awb && !m.modem_on);
        assert_eq!((m.mic_users, m.below_zero), (0, 0));
    }

    #[test]
    fn a_call_at_32_khz_is_set_up_at_32_and_run_at_16() {
        let mut m = Model::new();
        m.phone_stream(true, 32000);
        let shared = StepShared::new();
        let got = set_up(&mut m, &mut VoiceTracker::default(), &shared);
        assert_eq!(got.map(|s| s.0), Some(32000));
        assert_eq!((m.cap_rate, m.modem_rate), (32000, 32000));
        assert!(m.links_as_wanted());
        assert_eq!(opus_rate_for(32000), 16000);
    }

    /// A step that fails closes what it opened and tries again after half a second.
    #[test]
    fn a_failed_step_closes_what_it_opened_and_tries_again() {
        let mut m = Model::new();
        m.phone_stream(true, 16000);
        m.fail_prepare = 1;
        let shared = StepShared::new();
        let got = set_up(&mut m, &mut VoiceTracker::default(), &shared);
        assert_eq!(got.map(|s| s.0), Some(16000));
        assert_eq!(m.count("open capture"), 2);
        assert_eq!(m.count("close capture"), 1);
        assert_eq!(m.slept, 500);
        assert!(m.links_as_wanted());
        assert_eq!((m.mic_users, m.below_zero), (1, 0));
    }

    /// No capture is opened without the selector at the microphone first.
    #[test]
    fn a_selector_not_put_at_the_microphone_opens_nothing() {
        let mut m = Model::new();
        m.phone_stream(true, 16000);
        m.fail_select = vec![AT_MICROPHONE];
        let shared = StepShared::new();
        assert_eq!(
            set_up(&mut m, &mut VoiceTracker::default(), &shared).map(|s| s.0),
            Some(16000)
        );
        assert_eq!(m.count("open capture"), 1);
        assert!(m.links_as_wanted());
        assert_eq!((m.mic_users, m.below_zero), (1, 0));
    }

    /// A selector not put at our stream leaves the prepared capture holding the microphone path: it is closed, which
    /// gives that user back, and the set-up is tried again.
    #[test]
    fn a_selector_not_put_at_our_stream_closes_the_prepared_capture() {
        let mut m = Model::new();
        m.phone_stream(true, 16000);
        m.fail_select = vec![AT_OUR_STREAM];
        let shared = StepShared::new();
        assert_eq!(
            set_up(&mut m, &mut VoiceTracker::default(), &shared).map(|s| s.0),
            Some(16000)
        );
        assert_eq!(m.count("open capture"), 2);
        assert_eq!(m.count("close capture"), 1);
        assert!(m.links_as_wanted());
        assert_eq!((m.mic_users, m.below_zero), (1, 0));
    }

    /// Twenty set-ups that fail: the call goes on without our audio, with nothing of ours left open.
    #[test]
    fn twenty_failed_set_ups_give_up_for_the_call() {
        let mut m = Model::new();
        m.phone_stream(true, 16000);
        m.fail_prepare = 1000;
        let shared = StepShared::new();
        assert_eq!(set_up(&mut m, &mut VoiceTracker::default(), &shared), None);
        assert_eq!(m.count("open capture"), STEP_TRIES as usize);
        assert_eq!(m.count("close capture"), STEP_TRIES as usize);
        assert!(!m.cap_open);
        assert_eq!((m.mic_users, m.below_zero), (1, 0));
        assert_eq!(shared.totals().0, 0);
    }

    /// A call that only rings out: its stream never comes up, nothing is opened.
    #[test]
    fn a_call_whose_stream_never_comes_up_opens_nothing() {
        let mut m = Model::new();
        m.stop_at = Some(300);
        let shared = StepShared::new();
        assert_eq!(set_up(&mut m, &mut VoiceTracker::default(), &shared), None);
        assert_eq!(opens(&m), Vec::<&str>::new());
        assert_eq!(shared.totals(), (0, 0));
        assert!(m
            .events
            .iter()
            .any(|e| e.contains("waiting for the phone's own call stream (pcm 2)")));
    }

    /// A newer kernel, without the per-stream proc files, in a call set up at 16 kHz: music had the codec at 48 kHz
    /// before the call; the phone's stream starts 200 ms in. The model, the hand-over, the tracker and the start.
    fn procless_call() -> (Model, StepShared, VoiceTracker, i64) {
        let mut m = Model::new();
        m.proc_files = false;
        m.attach_works = true;
        m.dac = 48000;
        m.adc = 48000;
        m.voice_at = Some((200, 16000));
        let shared = StepShared::new();
        let mut v = VoiceTracker::default();
        let Some((rate, vstart)) = set_up(&mut m, &mut v, &shared) else {
            panic!("no set-up for a stream that came up");
        };
        assert_eq!((rate, m.opened_early), (16000, 0));
        (m, shared, v, vstart)
    }

    /// Without proc files the stream is asked through itself and the rate is the codec's. Another stream set up in
    /// mid-call changes the codec's rate and nothing else; a set-up again for the same start keeps its rate.
    #[test]
    fn a_kernel_without_proc_files_takes_the_codecs_rate_and_keeps_it_for_the_same_start() {
        let (mut m, shared, mut v, mut vstart) = procless_call();
        assert!(!v.by_proc());
        assert!(m.links_as_wanted() && m.modem_rate == 16000);
        m.dac = 48000; // another stream is set up in mid-call
        m.adc = 48000;
        let look = v.up(&mut m);
        assert_eq!(redo(look, v.by_proc(), 16000, &mut vstart), None);
        // Our capture stumbles: the set-up is done again, for the same start, at its rate
        shared.down();
        m.close_capture();
        assert_eq!(set_up(&mut m, &mut v, &shared).map(|s| s.0), Some(16000));
        assert_eq!(shared.totals(), (2, 16000));
        assert!(m.links_as_wanted() && m.modem_rate == 16000);
        assert_eq!((m.mic_users, m.below_zero), (1, 0));
    }

    /// Without proc files, the phone's stream started anew at another rate is seen, and taken; after the call
    /// nothing of ours is left.
    #[test]
    fn a_kernel_without_proc_files_takes_a_new_start_at_another_rate() {
        let (mut m, shared, mut v, mut vstart) = procless_call();
        m.phone_stream(false, 0);
        m.phone_stream(true, 8000);
        let look = v.up(&mut m);
        assert_eq!(
            redo(look, v.by_proc(), 16000, &mut vstart),
            Some("was started anew")
        );
        shared.down();
        m.close_capture();
        assert_eq!(set_up(&mut m, &mut v, &shared).map(|s| s.0), Some(8000));
        assert_eq!(shared.totals(), (2, 8000));
        assert!(m.links_as_wanted() && m.modem_rate == 8000);
        m.phone_stream(false, 0);
        m.close_capture();
        assert!(!m.mic_to_modem && !m.dl2_to_modem && !m.modem_to_awb);
        assert_eq!((m.mic_users, m.below_zero), (0, 0));
    }

    /// Where the stream can't be asked either: open at two looks in a row counts as up, and closed is gone.
    #[test]
    fn where_nothing_tells_open_at_two_looks_in_a_row_counts_as_up() {
        let mut m = Model::new();
        m.proc_files = false;
        m.held_known = true;
        m.voice_at = Some((200, 16000));
        let shared = StepShared::new();
        let mut v = VoiceTracker::default();
        assert_eq!(set_up(&mut m, &mut v, &shared).map(|s| s.0), Some(16000));
        assert_eq!(
            m.looks_since_on, 2,
            "set up at the second look that found it open"
        );
        assert!(m.links_as_wanted());
        m.phone_stream(false, 0);
        let mut vstart = 0;
        assert_eq!(
            redo(v.up(&mut m), v.by_proc(), 16000, &mut vstart),
            Some("is gone")
        );
    }

    /// Without a rate we can run (the codec left at 44.1 kHz), nothing is opened.
    #[test]
    fn without_a_rate_we_can_run_nothing_opens() {
        let mut m = Model::new();
        m.proc_files = false;
        m.attach_works = true;
        m.phone_stream(true, 16000);
        m.dac = 44100;
        m.adc = 44100;
        m.stop_at = Some(500);
        let shared = StepShared::new();
        assert_eq!(set_up(&mut m, &mut VoiceTracker::default(), &shared), None);
        assert_eq!(opens(&m), Vec::<&str>::new());
        assert!(m
            .events
            .iter()
            .any(|e| e.contains("runs at 44100 Hz, a rate we can't run")));
    }

    /// Where nothing at all can be told, nothing is opened and that is said.
    #[test]
    fn a_kernel_that_tells_nothing_gets_nothing_opened() {
        let mut m = Model::new();
        m.proc_files = false;
        m.phone_stream(true, 16000);
        m.stop_at = Some(200);
        let shared = StepShared::new();
        assert_eq!(set_up(&mut m, &mut VoiceTracker::default(), &shared), None);
        assert_eq!(opens(&m), Vec::<&str>::new());
        assert!(m
            .events
            .iter()
            .any(|e| e.contains("doesn't tell of the phone's call stream")));
    }

    // ------------------------------------------------------------------ the threads' hand-over

    /// A pipe standing in for the phone's eventfd: its read end polled by the main loop, its write end for the asks.
    struct Pipe {
        r: i32,
        w: i32,
    }

    impl Pipe {
        fn new() -> Self {
            let mut fds = [0i32; 2];
            assert_eq!(unsafe { libc::pipe(fds.as_mut_ptr()) }, 0);
            for fd in fds {
                assert_eq!(
                    unsafe { libc::fcntl(fd, libc::F_SETFL, libc::O_NONBLOCK) },
                    0
                );
            }
            Self {
                r: fds[0],
                w: fds[1],
            }
        }

        fn shared(&self) -> Arc<StepShared> {
            let shared = Arc::new(StepShared::new());
            shared.set_fds(self.r, self.w);
            shared
        }
    }

    impl Drop for Pipe {
        fn drop(&mut self) {
            for fd in [self.r, self.w] {
                assert_eq!(unsafe { libc::close(fd) }, 0, "closing fd {fd}");
            }
        }
    }

    fn readable(fd: i32, ms: i32) -> bool {
        let mut p = libc::pollfd {
            fd,
            events: libc::POLLIN,
            revents: 0,
        };
        unsafe { libc::poll(&mut p, 1, ms) == 1 }
    }

    /// The main loop's take: the step asked, with the drain of the poll fd asserted.
    fn taken(shared: &StepShared) -> Option<u8> {
        let (want, drained) = shared.take();
        assert!(drained.is_ok(), "drain: {drained:?}");
        want
    }

    /// The capture thread asks for a step, the main loop is woken by the fd, takes it and answers.
    #[test]
    fn a_step_asked_wakes_the_main_loop_and_waits_for_its_answer() {
        let pipe = Pipe::new();
        let shared = pipe.shared();
        let r = pipe.r;
        let main = {
            let shared = Arc::clone(&shared);
            std::thread::spawn(move || {
                assert!(readable(r, 2000), "the ask wakes the main loop");
                let step = taken(&shared);
                shared.done(step == Some(AT_OUR_STREAM));
                // Answered: nothing more to take, and the wake-up was drained
                (taken(&shared), readable(r, 0))
            })
        };
        assert!(shared.ask(AT_OUR_STREAM, Duration::from_secs(5)));
        assert_eq!(main.join().ok(), Some((None, false)));
    }

    #[test]
    fn an_unanswered_step_fails_after_its_time() {
        let pipe = Pipe::new();
        let shared = pipe.shared();
        let t0 = Instant::now();
        assert!(!shared.ask(AT_MICROPHONE, Duration::from_millis(60)));
        assert!(t0.elapsed() >= Duration::from_millis(60));
        // A main loop's no is a failed step too
        let main = {
            let shared = Arc::clone(&shared);
            std::thread::spawn(move || {
                while taken(&shared).is_none() {
                    std::thread::sleep(Duration::from_millis(1));
                }
                shared.done(false);
            })
        };
        assert!(!shared.ask(AT_MICROPHONE, Duration::from_secs(5)));
        assert!(main.join().is_ok());
        // Without a wake-up fd nobody hears an ask
        let none = StepShared::new();
        assert!(!none.ask(AT_MICROPHONE, Duration::from_secs(5)));
    }

    /// A wake-up that can't be written (here: the pipe's read end) fails the step at once, not after its time, and
    /// leaves nothing asked.
    #[test]
    fn a_wake_up_that_is_not_written_fails_the_step_at_once() {
        let pipe = Pipe::new();
        let shared = StepShared::new();
        shared.set_fds(pipe.r, pipe.r);
        let t0 = Instant::now();
        assert!(!shared.ask(AT_OUR_STREAM, Duration::from_secs(5)));
        assert!(t0.elapsed() < Duration::from_secs(1));
        assert_eq!(taken(&shared), None);
    }

    /// A poll fd that can't be read (here: the pipe's write end) is told to the main loop; an empty one is not an
    /// error.
    #[test]
    fn a_poll_fd_that_is_not_read_is_reported() {
        let pipe = Pipe::new();
        let shared = StepShared::new();
        shared.set_fds(pipe.w, pipe.w);
        let (want, drained) = shared.take();
        assert_eq!(want, None);
        assert!(drained.is_err());
        shared.set_fds(pipe.r, pipe.w);
        assert!(shared.take().1.is_ok(), "nothing to read is no error");
    }

    #[test]
    fn a_call_that_ends_lets_every_waiter_go_at_once() {
        let pipe = Pipe::new();
        let shared = pipe.shared();
        let ender = {
            let shared = Arc::clone(&shared);
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_millis(30));
                shared.end();
            })
        };
        let t0 = Instant::now();
        assert!(!shared.ask(AT_MICROPHONE, Duration::from_secs(10)));
        assert_eq!(shared.claim_ready(Duration::from_secs(10)), None);
        assert!(t0.elapsed() < Duration::from_secs(2));
        assert!(ender.join().is_ok());
        assert_eq!(taken(&shared), None, "nothing is taken after the end");
    }

    struct Player {
        running: Arc<AtomicBool>,
        order: Arc<Mutex<Vec<String>>>,
        opened_at: Option<i32>,
    }

    impl PlayPort for Player {
        fn running(&self) -> bool {
            self.running.load(Ordering::Relaxed)
        }
        fn open_playback(&mut self, rate: i32) -> bool {
            self.opened_at = Some(rate);
            true
        }
        fn close_playback(&mut self) {
            self.order
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .push("playback closed".to_string());
        }
        fn sleep_ms(&mut self, ms: u64) {
            std::thread::sleep(Duration::from_millis(ms));
        }
    }

    /// The playback side opens once the route is up, at its rate; when the capture side takes the route down, the
    /// playback side closes first (its memory is on the modem's uplink), then the capture.
    #[test]
    fn the_playback_side_opens_after_the_capture_and_closes_before_it() {
        let shared = Arc::new(StepShared::new());
        let running = Arc::new(AtomicBool::new(true));
        let order = Arc::new(Mutex::new(Vec::new()));
        let player = {
            let (shared, running, order) = (
                Arc::clone(&shared),
                Arc::clone(&running),
                Arc::clone(&order),
            );
            std::thread::spawn(move || {
                let mut p = Player {
                    running,
                    order,
                    opened_at: None,
                };
                let (rate, gen) = play_open(&mut p, &shared)?;
                // The playback loop: plays while its set-up is the route's, looking every 10 ms
                while shared.current(gen) {
                    std::thread::sleep(Duration::from_millis(10));
                }
                p.close_playback();
                shared.set_play_open(false);
                Some((rate, p.opened_at))
            })
        };
        std::thread::sleep(Duration::from_millis(50));
        assert_eq!(
            shared.totals(),
            (0, 0),
            "nothing opens before the route is up"
        );
        shared.publish(32000);
        std::thread::sleep(Duration::from_millis(100));
        shared.down();
        order
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .push("capture closed".to_string());
        running.store(false, Ordering::Relaxed);
        shared.end();
        assert_eq!(player.join().ok().flatten(), Some((32000, Some(32000))));
        let order = order.lock().unwrap_or_else(PoisonError::into_inner).clone();
        assert_eq!(order, ["playback closed", "capture closed"]);
    }

    /// A route taken down while the playback side was opening is let go, and the next set-up is waited for.
    #[test]
    fn a_playback_opened_for_a_route_already_gone_waits_for_the_next() {
        struct Slow {
            shared: Arc<StepShared>,
            opens: Vec<i32>,
            closes: u32,
        }
        impl PlayPort for Slow {
            fn running(&self) -> bool {
                true
            }
            fn open_playback(&mut self, rate: i32) -> bool {
                self.opens.push(rate);
                if self.opens.len() == 1 {
                    // The capture side sets the route up anew meanwhile
                    self.shared.publish(16000);
                }
                true
            }
            fn close_playback(&mut self) {
                self.closes += 1;
            }
            fn sleep_ms(&mut self, _ms: u64) {}
        }
        let shared = Arc::new(StepShared::new());
        shared.publish(8000);
        let mut p = Slow {
            shared: Arc::clone(&shared),
            opens: Vec::new(),
            closes: 0,
        };
        assert_eq!(play_open(&mut p, &shared), Some((16000, 2)));
        assert_eq!(
            (p.opens.as_slice(), p.closes),
            ([8000, 16000].as_slice(), 1)
        );
    }
}
