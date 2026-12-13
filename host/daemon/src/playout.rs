// The playout rule of call audio (HermesSIM protocol README "Playout"): packets go in by tick (10 ms steps), one
// tick comes out per take. No locks, no ALSA, no Opus: the audio pump holds the lock, finds each packet's length
// from its Opus TOC and decodes what a take names. vectors/playout.txt is its test. GPL-3.0-or-later.
// Only the Android audio pump calls it; host builds compile it for the tests.
#![cfg_attr(not(target_os = "android"), allow(dead_code))]

pub const SLOTS: usize = 64;
pub const MAX_PACKET: usize = 400;
pub const MAX_TICKS: i32 = 6;
const MASK: u16 = (SLOTS - 1) as u16;
const MAX_GAP: u16 = 4;
const WINDOW: i32 = 200;
const MAX_DEPTH: i32 = 8;
const RESYNC: u32 = 50;
/// Ticks the prime grows by each time playback runs dry, and the most it grows to (120 ms).
const GROW: i32 = 2;
const MAX_PRIME: i32 = 12;
/// Takes without running dry after which the prime comes back one tick.
const QUIET: i32 = 500;
/// Jitter floor: what the buffer keeps at its lowest point follows the link's own pauses, so a link that arrives
/// whole but in bursts is not trimmed down before its next pause and then starved. The longest pause between two
/// arrivals of the last 30 s, in ticks (each take is one 10 ms tick, so takes since the last put measure the pause).
const JBF_WINDOW: i64 = 1000; // one of three 10 s windows (1000 ticks)
const JBF_QUIET: i32 = 3; // up to 30 ms between arrivals is a link's ordinary step
const JBF_LONGEST: i32 = 100; // longer than a second is not a pause of the link (a hold, a path that went away)
const JBF_MOST: i32 = 30; // never more than 300 ms held for this
const JBF_HEADROOM: i32 = 6; // ticks over the floor before the hard cap drops
const JBF_TRIM_EVERY: i32 = 10; // one trimmed tick per this many takes: the buffer shrinks over a second, not at once

#[derive(Clone, Copy)]
struct Slot {
    valid: bool,
    tick: u16,
    ticks: i32,
    len: usize,
    data: [u8; MAX_PACKET],
}

const EMPTY: Slot = Slot {
    valid: false,
    tick: 0,
    ticks: 0,
    len: 0,
    data: [0; MAX_PACKET],
};

/// What became of a packet.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Put {
    Ok,
    Late,
    Resync,
    Bad,
}

/// One tick out. Play and Fec have copied the packet into the take's buffer.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Take {
    Silence,
    Play {
        tick: u16,
        ticks: i32,
        len: usize,
    },
    /// Which tick of the last decode to play.
    Carry {
        index: i32,
    },
    Fec {
        tick: u16,
        gap: i32,
        len: usize,
    },
    Plc,
}

pub struct Playout {
    slots: [Slot; SLOTS],
    pub started: bool,
    pub playing: bool,
    next: u16,
    end: u16,
    carry: i32,
    decoded: i32,
    late_run: u32,
    win_min: i32,
    win_n: i32,
    trim: i32,
    /// Ticks before playing (TUNE).
    pub prime: i32,
    /// The depth the trimming keeps (TUNE).
    pub keep: i32,
    /// Ticks added to the prime, the keep and the cap after runs dry: bursty arrival (the internet path) needs a
    /// deeper buffer than an even one, and a quiet stretch gives it back.
    grown: i32,
    quiet: i32,
    /// Ticks since the call began: one per [take], so the gaps between arrivals are measured without a clock.
    clock: i64,
    /// The clock at the last arrival (-1: none yet), the start of the current 30 s gap window, and the longest gap
    /// of this window and the two before it.
    jbf_last: i64,
    jbf_win_at: i64,
    jbf_gap: [i32; 3],
    pub received: u32,
    pub lost: u32,
    pub late: u32,
    pub dropped: u32,
}

/// a - b on the 16-bit tick circle: "empty" must never look like "65535 queued".
fn diff(a: u16, b: u16) -> i32 {
    a.wrapping_sub(b) as i16 as i32
}

impl Playout {
    pub const fn new() -> Self {
        Self {
            slots: [EMPTY; SLOTS],
            started: false,
            playing: false,
            next: 0,
            end: 0,
            carry: 0,
            decoded: 0,
            late_run: 0,
            win_min: 1000,
            win_n: 0,
            trim: 0,
            prime: 2,
            keep: 1,
            grown: 0,
            quiet: 0,
            clock: 0,
            jbf_last: -1,
            jbf_win_at: -1,
            jbf_gap: [0; 3],
            received: 0,
            lost: 0,
            late: 0,
            dropped: 0,
        }
    }

    /// Empties the player; the counters and the tuning stay.
    pub fn reset(&mut self) {
        self.clear(0);
        self.started = false;
        self.decoded = 0;
        self.late_run = 0;
        self.win_min = 1000;
        self.win_n = 0;
        self.trim = 0;
        self.grown = 0;
        self.quiet = 0;
        self.clock = 0;
        self.jbf_last = -1;
        self.jbf_win_at = -1;
        self.jbf_gap = [0; 3];
    }

    /// The prime with what runs dry added.
    pub fn prime_now(&self) -> i32 {
        self.prime + self.grown
    }

    fn keep_now(&self) -> i32 {
        self.jbf_keep() + self.grown
    }

    /// The jitter floor now, in ticks: what the buffer keeps for the link's own pauses. The base [keep] on a link
    /// without pauses, else its longest pause of the last 30 s, never more than [JBF_MOST].
    pub fn floor(&self) -> i32 {
        self.jbf_keep()
    }

    fn jbf_keep(&self) -> i32 {
        let p = self.jbf_gap[0].max(self.jbf_gap[1]).max(self.jbf_gap[2]);
        if p <= JBF_QUIET {
            self.keep
        } else {
            p.min(JBF_MOST)
        }
    }

    /// A packet arrived: the gap since the last arrival (in ticks, so from the take clock) goes into this 30 s
    /// window's longest, the windows rolling as the clock passes each 10 s block.
    fn jbf_arrived(&mut self) {
        let now = self.clock;
        if self.jbf_win_at < 0 {
            self.jbf_win_at = now;
        }
        let mut rolled = 0;
        while rolled < 3 && now - self.jbf_win_at >= JBF_WINDOW {
            self.jbf_gap[2] = self.jbf_gap[1];
            self.jbf_gap[1] = self.jbf_gap[0];
            self.jbf_gap[0] = 0;
            self.jbf_win_at += JBF_WINDOW;
            rolled += 1;
        }
        if now - self.jbf_win_at >= JBF_WINDOW {
            self.jbf_win_at = now;
        }
        if self.jbf_last >= 0 {
            let g = (now - self.jbf_last) as i32;
            if (1..=JBF_LONGEST).contains(&g) && g > self.jbf_gap[0] {
                self.jbf_gap[0] = g;
            }
        }
        self.jbf_last = now;
    }

    /// Ran dry: the next start waits for a deeper buffer.
    fn ran_dry(&mut self) {
        self.grown = (self.grown + GROW).min((MAX_PRIME - self.prime).max(0));
        self.quiet = 0;
    }

    /// Ticks buffered ahead of playback, decoded ones included.
    pub fn depth(&self) -> i32 {
        diff(self.end, self.next) + self.carry
    }

    fn clear(&mut self, tick: u16) {
        for s in self.slots.iter_mut() {
            s.valid = false;
        }
        self.next = tick;
        self.end = tick;
        self.playing = false;
        self.carry = 0;
    }

    fn at(&self, tick: u16) -> Option<usize> {
        let i = (tick & MASK) as usize;
        let s = &self.slots[i];
        (s.valid && s.tick == tick).then_some(i)
    }

    /// One packet of `ticks` ticks at `tick`.
    pub fn put(&mut self, tick: u16, ticks: i32, data: &[u8]) -> Put {
        if !(1..=MAX_TICKS).contains(&ticks) || data.is_empty() || data.len() > MAX_PACKET {
            return Put::Bad;
        }
        self.jbf_arrived();
        if !self.started {
            self.started = true;
            self.next = tick;
            self.end = tick;
        }
        let mut result = Put::Ok;
        if diff(tick, self.next) < 0 {
            result = self.late_packet(tick);
            if result == Put::Late {
                return result;
            }
        }
        self.late_run = 0;
        if diff(tick, self.next) >= SLOTS as i32 - 1 {
            self.clear(tick); // far ahead: play from it
        }
        self.store(tick, ticks, data);
        result
    }

    /// A packet older than the next tick: dropped, unless 50 in a row say the sender started again.
    fn late_packet(&mut self, tick: u16) -> Put {
        self.late += 1;
        self.late_run += 1;
        if self.late_run < RESYNC {
            return Put::Late;
        }
        self.clear(tick);
        self.late_run = 0;
        Put::Resync
    }

    fn store(&mut self, tick: u16, ticks: i32, data: &[u8]) {
        let s = &mut self.slots[(tick & MASK) as usize];
        s.valid = true;
        s.tick = tick;
        s.ticks = ticks;
        s.len = data.len();
        s.data[..data.len()].copy_from_slice(data);
        let end = tick.wrapping_add(ticks as u16);
        if diff(end, self.end) > 0 {
            self.end = end;
        }
        self.received += 1;
        if !self.playing && self.depth() >= self.prime_now() {
            self.playing = true;
        }
    }

    /// One tick out; Play and Fec copy the packet into `buf`.
    pub fn take(&mut self, buf: &mut [u8; MAX_PACKET]) -> Take {
        self.clock += 1; // one 10 ms tick per take, playing or not: the gap clock the floor measures with
        let out = self.pull(buf);
        if out != Take::Silence {
            self.adapt();
        }
        out
    }

    fn pull(&mut self, buf: &mut [u8; MAX_PACKET]) -> Take {
        if self.carry > 0 {
            self.carry -= 1;
            return Take::Carry {
                index: self.decoded - self.carry - 1,
            };
        }
        if !self.playing {
            return Take::Silence;
        }
        if diff(self.end, self.next) <= 0 {
            self.playing = false; // ran dry: wait for a deeper prime
            self.ran_dry();
            return Take::Silence;
        }
        let Some(i) = self.at(self.next) else {
            return self.recover(buf);
        };
        let s = self.slots[i];
        self.slots[i].valid = false;
        self.next = self.next.wrapping_add(s.ticks as u16);
        self.carry = s.ticks - 1;
        self.decoded = s.ticks;
        buf[..s.len].copy_from_slice(&s.data[..s.len]);
        Take::Play {
            tick: s.tick,
            ticks: s.ticks,
            len: s.len,
        }
    }

    /// The next tick is missing: FEC from the first later packet within 4 ticks when the gap covers its length,
    /// else one tick of concealment.
    fn recover(&mut self, buf: &mut [u8; MAX_PACKET]) -> Take {
        for gap in 1..=MAX_GAP {
            let Some(i) = self.at(self.next.wrapping_add(gap)) else {
                continue;
            };
            let s = self.slots[i];
            if s.ticks > gap as i32 {
                break;
            }
            return self.fec(s, gap as i32, buf);
        }
        self.next = self.next.wrapping_add(1);
        self.lost += 1;
        self.decoded = 1;
        Take::Plc
    }

    fn fec(&mut self, s: Slot, gap: i32, buf: &mut [u8; MAX_PACKET]) -> Take {
        self.next = self.next.wrapping_add(gap as u16);
        self.carry = gap - 1;
        self.decoded = gap;
        self.lost += gap as u32;
        buf[..s.len].copy_from_slice(&s.data[..s.len]);
        Take::Fec {
            tick: s.tick,
            gap,
            len: s.len,
        }
    }

    /// Drops one tick of buffered audio (latency trimming).
    fn drop_tick(&mut self) {
        self.dropped += 1;
        if self.carry > 0 {
            self.carry -= 1;
            return;
        }
        if let Some(i) = self.at(self.next) {
            self.slots[i].valid = false;
            self.next = self.next.wrapping_add(self.slots[i].ticks as u16);
            return;
        }
        self.next = self.next.wrapping_add(1);
    }

    /// Adaptive latency: when even a window's smallest depth was above `keep`, that much buffering was never needed,
    /// so it goes one tick per take. Above the hard cap one tick goes at every take.
    fn adapt(&mut self) {
        self.win_min = self.win_min.min(self.depth());
        self.win_n += 1;
        if self.win_n >= WINDOW {
            if self.win_min > self.keep_now() {
                self.trim = self.win_min - self.keep_now();
            }
            self.win_min = 1000;
            self.win_n = 0;
        }
        if self.trim > 0 && self.win_n % JBF_TRIM_EVERY == 0 && self.depth() > self.keep_now() {
            self.drop_tick();
            self.trim -= 1;
        }
        // Hard cap: above MAX_DEPTH buffered, or above the floor and its headroom, drop one tick (gentle, never a jump).
        let cap = MAX_DEPTH.max(self.jbf_keep() + JBF_HEADROOM) + self.grown;
        if self.depth() > cap {
            self.drop_tick();
        }
        self.quiet += 1;
        if self.quiet >= QUIET {
            self.quiet = 0;
            self.grown = (self.grown - 1).max(0);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn describe(take: Take) -> String {
        match take {
            Take::Silence => "silence".into(),
            Take::Play { tick, .. } => format!("play {}", tick),
            Take::Carry { .. } => "carry".into(),
            Take::Fec { tick, gap, .. } => format!("fec {} {}", tick, gap),
            Take::Plc => "plc".into(),
        }
    }

    fn numbers(rest: &str) -> Vec<u32> {
        rest.split(' ').filter_map(|n| n.parse().ok()).collect()
    }

    /// Runs one line of a scenario; the failure's text when it does not match.
    fn step(p: &mut Playout, line: &str) -> Option<String> {
        let mut buf = [0u8; MAX_PACKET];
        if let Some(rest) = line.strip_prefix("put ") {
            let n = numbers(rest);
            p.put(n[0] as u16, n[1] as i32, &[0x78]);
            return None;
        }
        if let Some(want) = line.strip_prefix("take ") {
            let got = describe(p.take(&mut buf));
            return (got != want).then(|| format!("want \"{}\", got \"{}\"", want, got));
        }
        let n = numbers(line.strip_prefix("count ")?);
        let got = vec![p.received, p.lost, p.late];
        (got != n).then(|| format!("want counts {:?}, got {:?}", n, got))
    }

    #[test]
    fn the_shared_playout_scenarios_pass() {
        let mut failures = Vec::new();
        let mut scenarios = 0;
        let mut name = String::new();
        let mut p = Playout::new();
        for line in include_str!("../vectors/playout.txt").lines() {
            if line.starts_with('#') || line.is_empty() {
                continue;
            }
            if let Some(n) = line.strip_prefix("scenario ") {
                name = n.into();
                p = Playout::new();
                scenarios += 1;
                continue;
            }
            if let Some(f) = step(&mut p, line) {
                failures.push(format!("{}: {}", name, f));
            }
        }
        assert_eq!(scenarios, 14);
        assert!(failures.is_empty(), "{:#?}", failures);
    }

    /// Runs dry `times` times: plays what is queued, then takes once from an empty buffer.
    fn run_dry(p: &mut Playout, tick: &mut u16, times: i32) {
        let mut buf = [0u8; MAX_PACKET];
        for _ in 0..times {
            for _ in 0..p.prime_now() {
                p.put(*tick, 1, &[0x78]);
                *tick = tick.wrapping_add(1);
            }
            while p.take(&mut buf) != Take::Silence {}
        }
    }

    /// Bursty arrival (internet path) needs a deeper buffer: each run dry adds 20 ms, never past 120 ms.
    #[test]
    fn running_dry_deepens_the_prime_up_to_120_ms() {
        let mut p = Playout::new();
        let mut tick = 0;
        run_dry(&mut p, &mut tick, 1);
        assert_eq!(p.prime_now(), 4);
        run_dry(&mut p, &mut tick, 10);
        assert_eq!(p.prime_now(), MAX_PRIME);
    }

    /// Five seconds of steady audio give the extra depth back one tick, down to the tuned prime.
    #[test]
    fn a_quiet_stretch_gives_the_depth_back() {
        let mut p = Playout::new();
        let mut tick = 0;
        let mut buf = [0u8; MAX_PACKET];
        run_dry(&mut p, &mut tick, 1);
        for _ in 0..p.prime_now() {
            p.put(tick, 1, &[0x78]);
            tick = tick.wrapping_add(1);
        }
        for _ in 0..QUIET {
            p.put(tick, 1, &[0x78]);
            tick = tick.wrapping_add(1);
            assert_ne!(p.take(&mut buf), Take::Silence);
        }
        assert_eq!(p.prime_now(), 3);
        p.reset();
        assert_eq!(p.prime_now(), 2);
    }

    /// Steady arrivals keep the base floor; a pause between arrivals raises it to the pause length, capped at
    /// JBF_MOST; a gap longer than JBF_LONGEST is a hold or a lost path, not a link pause, and is ignored.
    #[test]
    fn a_pausing_link_raises_the_floor() {
        let mut buf = [0u8; MAX_PACKET];
        let pause = |ticks: i32, before: u16| {
            let mut p = Playout::new();
            let mut b = [0u8; MAX_PACKET];
            p.put(before, 1, &[0x78]);
            for _ in 0..ticks {
                p.take(&mut b);
            }
            p.put(before.wrapping_add(1), 1, &[0x78]);
            p.floor()
        };
        // Steady: a packet every tick, the floor stays at the base keep
        let mut p = Playout::new();
        for t in 0..20u16 {
            p.put(t, 1, &[0x78]);
            p.take(&mut buf);
        }
        assert_eq!(p.floor(), 1);
        // A 15-tick pause: the floor rises to the pause
        assert_eq!(pause(15, 0), 15);
        // A pause longer than JBF_MOST is held to JBF_MOST
        assert_eq!(pause(40, 0), JBF_MOST);
        // A gap longer than JBF_LONGEST is not the link's pause: ignored, the base keep stands
        assert_eq!(pause(120, 0), 1);
    }

    #[test]
    fn a_packet_of_an_impossible_length_is_refused() {
        let mut p = Playout::new();
        assert_eq!(p.put(0, 0, &[1]), Put::Bad);
        assert_eq!(p.put(0, 7, &[1]), Put::Bad);
        assert_eq!(p.put(0, 1, &[]), Put::Bad);
        assert_eq!(p.received, 0);
    }

    #[test]
    fn a_carry_names_the_second_tick_of_a_20_ms_packet() {
        let mut p = Playout::new();
        let mut buf = [0u8; MAX_PACKET];
        p.put(0, 2, &[0x78, 1]);
        assert_eq!(
            p.take(&mut buf),
            Take::Play {
                tick: 0,
                ticks: 2,
                len: 2
            }
        );
        assert_eq!(buf[..2], [0x78, 1]);
        assert_eq!(p.take(&mut buf), Take::Carry { index: 1 });
    }
}
