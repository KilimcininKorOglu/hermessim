// Pure protocol/format helpers shared by the Android daemon and host-side tests. GPL-3.0-or-later.
#![allow(dead_code)]

pub const NAME_LEN: usize = 44;
pub const MAX_VALUES: usize = 4;
pub const NB_CHAIN: &str = "hermessim_block";
pub const ESCAPE_WINDOW_NS: i64 = 5_000_000_000;

/// strtoll(s, &end, 0) with a prefix parse: returns the value and how many bytes were consumed from
/// the start of `s` (0 when there were no digits). Out-of-range values saturate like strtoll+ERANGE.
pub fn c_strtoll<S: AsRef<[u8]> + ?Sized>(s: &S) -> (i64, usize) {
    match signed_digits(s.as_ref(), true) {
        Some((value, end)) => (value.clamp(i64::MIN as i128, i64::MAX as i128) as i64, end),
        None => (0, 0),
    }
}

/// strtol's scan: spaces, one sign, then the digits of base 0 (`base0`) or base 10. The signed
/// value and the index after the last digit; None when there is no digit.
fn signed_digits(b: &[u8], base0: bool) -> Option<(i128, usize)> {
    let (neg, start) = sign_after_space(b);
    let (radix, digits) = if base0 {
        base0_radix(b, start)
    } else {
        (10, start)
    };
    let (value, end) = digit_run(b, digits, radix);
    if end == digits {
        return None;
    }
    Some((if neg { -value } else { value }, end))
}

/// Skip C isspace() bytes and one sign: whether the sign is '-', and the index after it.
fn sign_after_space(b: &[u8]) -> (bool, usize) {
    let mut i = b
        .iter()
        .position(|c| !matches!(c, b' ' | b'\t' | b'\n' | 0x0b | 0x0c | b'\r'))
        .unwrap_or(b.len());
    let neg = b.get(i) == Some(&b'-');
    if matches!(b.get(i), Some(b'+' | b'-')) {
        i += 1;
    }
    (neg, i)
}

/// Base 0: "0x" before a hex digit is 16 (skipped), a leading '0' is 8 (kept as a digit), else 10.
fn base0_radix(b: &[u8], i: usize) -> (u32, usize) {
    let hex = b.get(i) == Some(&b'0')
        && matches!(b.get(i + 1), Some(b'x' | b'X'))
        && b.get(i + 2).is_some_and(u8::is_ascii_hexdigit);
    if hex {
        (16, i + 2)
    } else if b.get(i) == Some(&b'0') {
        (8, i)
    } else {
        (10, i)
    }
}

/// Saturating value of the digits of `radix` from `i`, and the index after the last one.
fn digit_run(b: &[u8], mut i: usize, radix: u32) -> (i128, usize) {
    let mut value: i128 = 0;
    while let Some(d) = b.get(i).and_then(|c| (*c as char).to_digit(radix)) {
        value = value
            .saturating_mul(radix as i128)
            .saturating_add(d as i128);
        i += 1;
    }
    (value, i)
}

/// strtoll(s, NULL, 0): no digits gives 0, trailing text is ignored.
pub fn c_strtoll_prefix<S: AsRef<[u8]> + ?Sized>(s: &S) -> i64 {
    c_strtoll(s).0
}

/// The rate a PCM with the [min, max] rate interval takes: `want` when inside it, else the Opus
/// rate (48000, 16000, 24000, 12000, 8000) inside it nearest to `want`, else None (the caller keeps `want` and the open fails as before).
pub fn accepted_rate(want: i32, min: u32, max: u32) -> Option<i32> {
    let inside = |r: i32| (r as u32) >= min && (r as u32) <= max;
    if inside(want) {
        return Some(want);
    }
    let mut best: Option<i32> = None;
    for r in [48000, 16000, 24000, 12000, 8000]
        .into_iter()
        .filter(|&r| inside(r))
    {
        if best.is_none_or(|b| (r - want).abs() < (b - want).abs()) {
            best = Some(r);
        }
    }
    best
}

/// `want` channels clamped into the PCM's [min, max] channel interval.
pub fn accepted_channels(want: i32, min: u32, max: u32) -> i32 {
    if (want as u32) < min {
        min as i32
    } else if (want as u32) > max {
        max as i32
    } else {
        want
    }
}

/// atoi: base 10 only, prefix parse, trailing text ignored.
pub fn c_atoi<S: AsRef<[u8]> + ?Sized>(s: &S) -> i32 {
    signed_digits(s.as_ref(), false).map_or(0, |(value, _)| {
        value.clamp(i32::MIN as i128, i32::MAX as i128) as i32
    })
}

/// A complete base-0 number: no trailing text, at least one digit.
pub fn parse_c_int<S: AsRef<[u8]> + ?Sized>(s: &S) -> Option<i64> {
    let (value, used) = c_strtoll(s);
    (used != 0 && used == s.as_ref().len()).then_some(value)
}

/// Bytes from the client or the kernel shown in a log line or a reply built as text: invalid
/// UTF-8 becomes U+FFFD. Names themselves are kept and compared as bytes, as the C daemon does.
pub fn shown(b: &[u8]) -> std::borrow::Cow<'_, str> {
    String::from_utf8_lossy(b)
}

/// A token that must be ASCII text (an interface, a role, a package): invalid UTF-8 is "", which
/// every validator rejects, as the C daemon rejects such bytes.
pub fn ascii_arg(b: &[u8]) -> &str {
    std::str::from_utf8(b).unwrap_or("")
}

/// The part of `s` before the first `sep` and the part after it ("" when there is none).
fn split_once_byte(s: &[u8], sep: u8) -> (&[u8], &[u8], bool) {
    match s.iter().position(|&c| c == sep) {
        Some(c) => (&s[..c], &s[c + 1..], true),
        None => (s, &[], false),
    }
}

/// Why a `SET call` value list was refused.
#[derive(Debug, PartialEq)]
pub enum CallValuesError {
    TooMany,
    NotANumber,
}

/// The word after CALL_END: only exactly "quiet" keeps the host's own output silence held past the
/// call; anything else (nothing, another word, another case) ends everything as before.
pub fn call_end_keeps_quiet(arg: Option<&[u8]>) -> bool {
    arg == Some(b"quiet".as_slice())
}

/// What is known of a control before the daemon takes it: the facts that decide whether the kernel
/// is first asked to take the control's own value back.
pub struct OwnValueFacts {
    pub write_only: bool,
    pub have_orig: bool,
    pub safe: bool,
    pub integer: bool,
    /// The control carries a dB scale.
    pub db_scale: bool,
    pub volume_name: bool,
    /// What the control held before our first write is already the value we want.
    pub already_ours: bool,
}

/// A gain is taken only if the kernel takes its own value back: that value is what the call's end
/// puts back, and a driver that refuses it leaves the control at our value until a reboot. Asked
/// of gains only (an integer control with a dB scale, or "Volume" in its name) and only where our
/// value is another one: a switch or an enum has no range a driver could disagree about, and a
/// vendor's number control may do something at every write.
pub fn asks_own_value_first(f: &OwnValueFacts) -> bool {
    if f.write_only || !f.have_orig || f.safe || f.already_ours {
        return false;
    }
    f.integer && (f.db_scale || f.volume_name)
}

/// Whether a refused control is remembered so that later calls leave it alone: only an EINVAL
/// (the driver's bounds check), and only while the list has room.
pub fn remember_refusal(refused: &mut Vec<u32>, numid: u32, errno: i32, room: usize) -> bool {
    if errno != libc::EINVAL || refused.len() >= room {
        return false;
    }
    refused.push(numid);
    true
}

/// A driver may answer a read with another number than the one written (a codec volume that reads
/// 256 too high below 0 dB, a clamp, a rounding). Whether the first read after our write needs a
/// second write and read to be believed: only a read that differs from what was written does.
pub fn held_needs_recheck(want: &[i64], first: Option<&[i64]>) -> bool {
    matches!(first, Some(r) if r != want)
}

/// What the control reads as while it holds our value. Our own value unless the first read
/// differs and a second write and read give the same answer again: someone else's write in
/// between would not repeat.
pub fn learned_held(want: &[i64], first: Option<&[i64]>, second: Option<&[i64]>) -> Vec<i64> {
    match (first, second) {
        (Some(a), Some(b)) if a != want && a == b => a.to_vec(),
        _ => want.to_vec(),
    }
}

/// The rates Opus runs at.
pub fn opus_rate_ok(rate: i32) -> bool {
    matches!(rate, 8000 | 12000 | 16000 | 24000 | 48000)
}

/// "SET watch <ms>": how often a call's held controls are read back, for a driver that tells of no change to its
/// controls. 0 or less: never (control events only); under 50 ms is 50, so the main loop never spins on it.
pub fn watch_ms(ms: i32) -> i32 {
    if ms <= 0 {
        0
    } else {
        ms.max(50)
    }
}

/// What a managed control gets when the daemon lets go of it.
#[derive(Debug, PartialEq)]
pub enum GiveBack {
    /// Its own value from before the call.
    Original,
    /// The value someone else last put there while we held it.
    Seen,
    /// Nothing: it stays at our value.
    Stays,
}

/// A rest control (`SET call.rest`: an amplifier's switch, whose value at rest is the one we hold) is given back only
/// to a call that still runs, the phone's own call PCM being open (`voice_held` 1; 0 closed, -1 cannot be told). What
/// it read when the call took it may be the phone's own "on" for that very call: put back once the phone's audio
/// software has switched its path off and believes the amplifier off, it would stay on until the next call. Given
/// back, it takes the value someone else last put there, which is the phone's own word for the call now.
pub fn give_back(rest: bool, voice_held: i32, have_seen: bool) -> GiveBack {
    if !rest {
        return GiveBack::Original;
    }
    if voice_held != 1 {
        return GiveBack::Stays;
    }
    if have_seen {
        GiveBack::Seen
    } else {
        GiveBack::Original
    }
}

/// "v1[,v2...]": up to MAX_VALUES complete base-0 numbers; an empty list and one trailing comma
/// are accepted, an empty value between commas is not.
pub fn parse_call_values<S: AsRef<[u8]> + ?Sized>(s: &S) -> Result<Vec<i64>, CallValuesError> {
    let mut rest = s.as_ref();
    let mut values = Vec::new();
    while !rest.is_empty() {
        if values.len() == MAX_VALUES {
            return Err(CallValuesError::TooMany);
        }
        let (token, next, _) = split_once_byte(rest, b',');
        values.push(parse_c_int(token).ok_or(CallValuesError::NotANumber)?);
        rest = next;
    }
    Ok(values)
}

/// The timestamp ("MM-DD hh:mm:ss.mmm", 18 bytes) of the last whole logcat line in `tail`, so a
/// restarted logcat continues after it. The first line is skipped: it may be cut.
pub fn last_log_time(tail: &[u8]) -> Option<String> {
    let looks_timed =
        |l: &[u8]| l.len() >= 18 && l[2] == b'-' && l[5] == b' ' && l[8] == b':' && l[14] == b'.';
    tail.split(|&b| b == b'\n')
        .skip(1)
        .filter(|l| looks_timed(l))
        .last()
        .map(|l| String::from_utf8_lossy(&l[..18]).into_owned())
}

/// "name=v1[,v2...]" from `SET call`; returns the name and up to MAX_VALUES values, or None on
/// exactly the cases the C rejects (no '=', empty name, too long, non-number, more than four).
pub fn parse_call_spec(spec: &[u8]) -> Option<(&[u8], Vec<i64>)> {
    parse_named(spec, b'=', |raw| parse_call_values(raw).ok())
}

/// "name=value" from `SET silence`; exactly one complete number, as the C requires.
pub fn parse_silence_spec(spec: &[u8]) -> Option<(&[u8], i64)> {
    parse_named(spec, b'=', parse_c_int)
}

/// "name<sep>rest" split at the last `sep`: a non-empty name shorter than NAME_LEN, and `value`
/// of the rest.
fn parse_named<T>(s: &[u8], sep: u8, value: impl Fn(&[u8]) -> Option<T>) -> Option<(&[u8], T)> {
    let at = s.iter().rposition(|&c| c == sep)?;
    let name = &s[..at];
    if at == 0 || name.len() >= NAME_LEN {
        return None;
    }
    Some((name, value(&s[at + 1..])?))
}

pub fn valid_iface(iface: &str) -> bool {
    !iface.is_empty()
        && iface.len() <= 15
        && iface
            .bytes()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'_' || c == b'-')
}

pub fn valid_pkg(pkg: &str) -> bool {
    !pkg.is_empty()
        && pkg.len() <= 100
        && pkg
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'.' || c == b'_')
}

pub fn valid_role(role: &str) -> bool {
    role == "android.app.role.DIALER" || role == "android.app.role.SMS"
}

pub fn valid_uid(s: &str) -> Option<u32> {
    if s.is_empty() || s.len() > 9 || !s.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    s.parse::<u32>().ok()
}

pub fn valid_session(s: &str) -> Option<i32> {
    let v = s.parse::<i32>().ok()?;
    (v == 1 || v == 2).then_some(v)
}

/// The voice session a call's audio runs on, from whether each session's own PCM is held open by the
/// phone's audio (1 held, 0 free, -1 cannot be told): 1 or 2 only when exactly one of the two is
/// held, else 0 (cannot tell).
pub fn session_of(held1: i32, held2: i32) -> i32 {
    match (held1, held2) {
        (1, 0) => 1,
        (0, 1) => 2,
        _ => 0,
    }
}

/// Both voice sessions' PCMs are known and are two different ones.
pub fn voice_pcms_usable(pcm1: i32, pcm2: i32) -> bool {
    pcm1 >= 0 && pcm2 >= 0 && pcm1 != pcm2
}

/// The session a new call starts on: the one the app asked for, unless the phone's audio is already
/// running (`live`, 0 = not seen) on the other one.
pub fn start_session(asked: i32, live: i32) -> i32 {
    if live != 0 && live != asked {
        live
    } else {
        asked
    }
}

/// Seconds after the start during which a daemon that found no sound card looks again often.
pub const CARD_LOOK_FAST_WINDOW_S: i64 = 120;
const CARD_LOOK_FAST_S: i64 = 3;
const CARD_LOOK_SLOW_S: i64 = 30;

/// When the daemon without a sound card looks for one next (monotonic seconds): every 3 s for the
/// first two minutes after its start, then every 30 s. Some phones register the card after the
/// boot scripts have run.
pub fn card_look_next(now: i64, started: i64) -> i64 {
    if now - started < CARD_LOOK_FAST_WINDOW_S {
        now + CARD_LOOK_FAST_S
    } else {
        now + CARD_LOOK_SLOW_S
    }
}

pub fn tune_values(prime: i32, keep: i32, period: i32) -> Option<(i32, i32, i32)> {
    ((1..=8).contains(&prime)
        && (0..=6).contains(&keep)
        && (period == 240 || period == 480 || period == 960))
        .then_some((prime, keep, period))
}

/// A node that stops charging: its path, the text that stops the charge and the text that lets it run.
pub struct CutNode {
    pub path: &'static str,
    pub stop: &'static str,
    pub run: &'static str,
}

/// The nodes that stop charging, first found first used. An `input_suspend` node is never one: it suspends the
/// whole USB input, so the cable reads offline and USB data (adb) drops with the charge. MediaTek's battery command
/// "0 1" stops the charge and leaves the USB input on.
pub const CUT_NODES: [CutNode; 5] = [
    CutNode {
        path: "/sys/class/power_supply/battery/batt_slate_mode",
        stop: "1",
        run: "0",
    },
    CutNode {
        path: "/sys/class/power_supply/battery/charging_enabled",
        stop: "0",
        run: "1",
    },
    CutNode {
        path: "/sys/class/power_supply/battery/battery_charging_enabled",
        stop: "0",
        run: "1",
    },
    CutNode {
        path: "/sys/class/power_supply/battery/charge_disable",
        stop: "1",
        run: "0",
    },
    CutNode {
        path: "/proc/mtk_battery_cmd/current_cmd",
        stop: "0 1",
        run: "0 0",
    },
];

/// Input suspend nodes an earlier daemon wrote 1 to as its cut; each is set back to 0 at start.
pub const SUSPEND_NODES: [&str; 6] = [
    "/sys/class/power_supply/battery/input_suspend",
    "/sys/class/qcom-battery/input_suspend",
    "/sys/class/power_supply/usb/input_suspend",
    "/sys/class/power_supply/main/input_suspend",
    "/sys/class/power_supply/ac/input_suspend",
    "/sys/class/power_supply/dc/input_suspend",
];

/// The charge target band: 60 -> charge below 57, hold at 60, drain above 62.
pub fn charge_band(limit: i32) -> (i32, i32) {
    if limit <= 0 || limit >= 100 {
        return (0, 0);
    }
    let resume = (limit - 3).max(30);
    let drain = (limit + 2).min(95);
    (resume, drain)
}

/// The battery level the charge limit goes by: the lower of the kernel's reading [kernel] and Android's [app]
/// (told by the host app), when Android's is set and recent, so a gauge reading high never holds the charger off
/// for good. [app_recent] is whether the app's reading is no older than the window the daemon trusts it for.
pub fn effective_level(kernel: i32, app: i32, app_recent: bool) -> i32 {
    if app >= 0 && app_recent && app < kernel {
        app
    } else {
        kernel
    }
}

/// The CHARGE? state after the node name. held: charging is stopped by us right now (the input cut, or
/// charge_behaviour off "auto"); stuck: the kernel kept undoing the cut and the limit is left alone for the hour.
pub fn charge_status_line(
    limit: i32,
    resume: i32,
    drain: i32,
    cutting: bool,
    held: bool,
    stuck: bool,
) -> String {
    format!(
        "target={} resume={} drain={} cutting={} held={} stuck={}",
        limit, resume, drain, cutting as i32, held as i32, stuck as i32
    )
}

/// The exact shell command the C daemon hands to /system/bin/sh for one uid transition.
pub fn netblock_script(uid: i32, on: bool) -> String {
    let rule = if on {
        format!(
            "$b -w 5 -C {c} -m owner --uid-owner {uid} -j REJECT 2>/dev/null || $b -w 5 -A {c} -m owner --uid-owner {uid} -j REJECT",
            c = NB_CHAIN
        )
    } else {
        format!(
            "while $b -w 5 -D {c} -m owner --uid-owner {uid} -j REJECT 2>/dev/null; do :; done",
            c = NB_CHAIN
        )
    };
    format!(
        "for b in /system/bin/iptables /system/bin/ip6tables; do $b -w 5 -N {c} 2>/dev/null; $b -w 5 -C OUTPUT -j {c} 2>/dev/null || $b -w 5 -I OUTPUT 1 -j {c}; {rule}; done",
        c = NB_CHAIN
    )
}

/// One 5 s window of the call audio pump, as logged every 500 captured frames.
#[derive(Default)]
pub struct AudioWindow {
    pub sent: u32,
    pub txdrop: u32,
    pub recv: u32,
    pub fec: u32,
    pub plc: u32,
    pub late: u32,
    pub catchup: u32,
    pub caperr: u32,
    pub peak: i32,
    pub played: u32,
    pub depth_max: u32,
    pub fps: f64,
    pub jb_ms: f64,
    /// The jitter floor, in ticks: what the buffer keeps for the link's own pauses.
    pub floor: i32,
    pub reopen: u32,
    pub prime: i32,
    pub keep: i32,
    pub period: i32,
    /// The packet length sent to the client (FRAME).
    pub frame_ms: i32,
    /// The encoder's expected loss (LOSS).
    pub loss: i32,
}

/// The "audio 5s:" log line, field for field as the C daemon writes it: the host app's diagnostics trimmer
/// matches it by position.
pub fn audio_5s_line(w: &AudioWindow) -> String {
    format!(
        "audio 5s: sent={} txdrop={} recv={} fec={} plc={} late={} catchup={} caperr={} peak={} played={} depthmax={} ({:.1} fps) | held: jb={:.1}ms floor={}ms reopen={} (tune prime={} keep={} period={} frame={} loss={})",
        w.sent, w.txdrop, w.recv, w.fec, w.plc, w.late, w.catchup, w.caperr, w.peak, w.played, w.depth_max, w.fps,
        w.jb_ms, w.floor * 10, w.reopen, w.prime, w.keep, w.period, w.frame_ms, w.loss
    )
}

/// FRAME's value: the packet length in ms, 10 (Bluetooth) or 20 (internet), as ticks.
pub fn frame_ticks(ms: i32) -> Option<i32> {
    matches!(ms, 10 | 20).then_some(ms / 10)
}

/// LOSS's value: the encoder's expected loss in percent.
pub fn loss_percent(percent: i32) -> Option<i32> {
    (0..=100).contains(&percent).then_some(percent)
}

/// FRAME_MAX's least cap: under 8 kbit/s a 10 ms frame of wideband speech has nothing left to say.
pub const FRAME_MAX_LEAST: i32 = 10;

/// FRAME_MAX's value: the most Opus bytes one caller packet may take, 0 = no cap, up to `most`.
pub fn frame_max_bytes(bytes: i32, most: i32) -> Option<i32> {
    (bytes == 0 || (FRAME_MAX_LEAST..=most).contains(&bytes)).then_some(bytes)
}

/// The encoder's bit rate, in-band FEC and expected loss for a frame cap. A cap is a bit rate too (bytes x 8 x 100
/// frames a second); it leaves no room for FEC, and the link it is for delays frames rather than losing them. Without
/// a cap: `bitrate` with FEC and the phone's `loss`.
pub fn capped_encoder(cap: i32, bitrate: i32, loss: i32) -> (i32, i32, i32) {
    if cap > 0 {
        (cap * 800, 0, 0)
    } else {
        (bitrate, 1, loss)
    }
}

/// One call's audio totals (AUDIO? and the "audio call end:" log line): the call test and the host app's
/// end-of-call check read these keys.
#[derive(Default)]
pub struct CallTotals {
    pub cap: u32,
    pub voiced: u32,
    pub sent: u32,
    pub played: u32,
    pub peak: i32,
    /// Caller audio the client's socket had no room for.
    pub txdrop: u32,
    /// Caller audio captured while no client was connected.
    pub noclient: u32,
    /// Client audio received.
    pub recv: u32,
    /// Client audio concealed (PLC).
    pub plc: u32,
    /// Playback pulls that found nothing to play while a client was connected.
    pub starved: u32,
    /// Playback pulls while a client was connected, after its first packet.
    pub live: u32,
    /// Milliseconds the capture's good reads took, read to read with no error between.
    pub capms: u32,
    /// Failed capture reads.
    pub caperr: u32,
    /// Client audio played from FEC.
    pub fec: u32,
    /// Client packets that came after their tick was played.
    pub late: u32,
    /// A stepped route: its set-ups this call (0: the phone's own call stream never came up, or no set-up worked) and
    /// the rate of the last one. None for every other route.
    pub stepped: Option<(u32, i32)>,
}

pub fn call_totals_line(t: &CallTotals) -> String {
    let line = format!(
        "cap={} voiced={} sent={} played={} peak={} txdrop={} noclient={} recv={} plc={} starved={} live={} capms={} caperr={} fec={} late={}",
        t.cap, t.voiced, t.sent, t.played, t.peak, t.txdrop, t.noclient, t.recv, t.plc, t.starved, t.live, t.capms,
        t.caperr, t.fec, t.late
    );
    match t.stepped {
        Some((steps, vrate)) => format!("{line} steps={steps} vrate={vrate}"),
        None => line,
    }
}

/// The capture against the clock. A voice path that hands over less than real time loses caller audio before
/// anything here can drop it, so only the time the reads took shows it: capms against cap.
#[derive(Default)]
pub struct CapClock {
    prev_ns: Option<i64>,
    ns: u64,
}

impl CapClock {
    /// A good read at `now_ns`; returns the milliseconds counted so far.
    pub fn read(&mut self, now_ns: i64) -> u32 {
        if let Some(prev) = self.prev_ns {
            self.ns += now_ns.saturating_sub(prev).max(0) as u64;
        }
        self.prev_ns = Some(now_ns);
        (self.ns / 1_000_000) as u32
    }

    /// A failed read: the stream isn't running, so the gap up to the next good read isn't a slow capture.
    pub fn error(&mut self) {
        self.prev_ns = None;
    }
}

/// Enum item names "a|b|c", cut at a whole item before `max_len`. The separator goes before every item but the
/// first index, as the C daemon writes it, so a first item the kernel would not describe still leaves its "|".
pub fn enum_join(items: &[(u32, Vec<u8>)], max_len: usize) -> Vec<u8> {
    let mut out = Vec::new();
    for (index, name) in items {
        let sep = usize::from(*index > 0);
        if out.len() + sep + name.len() >= max_len {
            break;
        }
        if sep == 1 {
            out.push(b'|');
        }
        out.extend_from_slice(name);
    }
    out
}

/// A whole base-10 number, strtoll-style: leading whitespace and a sign are allowed, trailing text is not.
pub fn parse_dec_full<S: AsRef<[u8]> + ?Sized>(s: &S) -> Option<i64> {
    let b = s.as_ref();
    let (value, end) = signed_digits(b, false)?;
    (end == b.len()).then(|| value.clamp(i64::MIN as i128, i64::MAX as i128) as i64)
}

/// The values of one call-originals line, "v1,v2...": at most MAX_VALUES, a trailing comma ends the list, any
/// other non-number rejects the line (None), as does an empty list.
pub fn parse_call_orig_values<S: AsRef<[u8]> + ?Sized>(s: &S) -> Option<Vec<i64>> {
    let mut vals = Vec::new();
    let mut rest = s.as_ref();
    while !rest.is_empty() && vals.len() < MAX_VALUES {
        let (piece, next, more) = split_once_byte(rest, b',');
        vals.push(parse_dec_full(piece)?);
        if !more {
            break;
        }
        rest = next;
    }
    (!vals.is_empty()).then_some(vals)
}

/// One call-originals line, "<name>\t<v1>,<v2>...": the name (non-empty, shorter than NAME_LEN,
/// split at the last tab) and its values; None for a line the C restore skips.
pub fn parse_call_orig_line(line: &[u8]) -> Option<(&[u8], Vec<i64>)> {
    parse_named(line, b'\t', parse_call_orig_values)
}

/// One /proc/net/arp entry as the C daemon's sscanf("%63s 0x%x 0x%x %63s %*s %31s") reads it: the type and
/// flags need their "0x", the address and hardware fields fit 63 characters. Returns (ip, hw, dev, flags).
pub fn parse_arp_line(line: &str) -> Option<(&str, &str, &str, u32)> {
    let f: Vec<&str> = line.split_whitespace().collect();
    if f.len() < 6 || f[0].len() > 63 || f[3].len() > 63 {
        return None;
    }
    let hex = |s: &str| {
        s.strip_prefix("0x")
            .and_then(|h| u32::from_str_radix(h, 16).ok())
    };
    hex(f[1])?;
    let flags = hex(f[2])?;
    Some((f[0], f[3], f[5], flags))
}

/// The C daemon's strtok over one command line: `next` is strtok(.., " "), `rest` is strtok(NULL, "").
/// It works on bytes: a control name is any byte string the kernel accepts, UTF-8 or not.
pub struct Tokens<'a> {
    s: &'a [u8],
    pos: usize,
}

impl<'a> Tokens<'a> {
    pub fn new<S: AsRef<[u8]> + ?Sized>(s: &'a S) -> Self {
        Self {
            s: s.as_ref(),
            pos: 0,
        }
    }

    /// The next space-separated word; leading spaces are skipped.
    pub fn next(&mut self) -> Option<&'a [u8]> {
        let b = self.s;
        let mut i = self.pos;
        while i < b.len() && b[i] == b' ' {
            i += 1;
        }
        if i == b.len() {
            self.pos = b.len();
            return None;
        }
        let start = i;
        while i < b.len() && b[i] != b' ' {
            i += 1;
        }
        self.pos = i;
        Some(&self.s[start..i])
    }

    /// The rest of the line from just after the last word's delimiter, spaces kept: control names contain spaces.
    pub fn rest(&mut self) -> Option<&'a [u8]> {
        if self.pos + 1 >= self.s.len() {
            return None;
        }
        let rest = &self.s[self.pos + 1..];
        self.pos = self.s.len();
        Some(rest)
    }
}

/// Whether a state is new since the last one [last] took (-1 before the first): a line that a repeated command would
/// write again (POWERKEY 1 is also the power key block's keepalive, once a minute) is written only when it changes.
pub fn first_or_changed(last: &std::sync::atomic::AtomicI8, now: bool) -> bool {
    last.swap(i8::from(now), std::sync::atomic::Ordering::Relaxed) != i8::from(now)
}

pub const CYCLE_MIN: i32 = 3;
pub const CYCLE_MAX: i32 = 30;

/// The detached airplane-mode cycle (NETCYCLE <seconds>): on, a few seconds, off, then off once more if the
/// setting stuck, so the radio registers again even if the app or the daemon dies in the gap. `cmd connectivity
/// airplane-mode` changes it like the quick settings tile; where it is missing, the setting plus the system's
/// broadcast. None when the seconds are outside 3-30.
pub fn net_cycle_script(seconds: i32) -> Option<String> {
    if !(CYCLE_MIN..=CYCLE_MAX).contains(&seconds) {
        return None;
    }
    Some(format!(
        "air() {{ cmd connectivity airplane-mode $1 2>/dev/null || {{ settings put global airplane_mode_on $2; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $3; }}; }}; air enable 1 true; sleep {}; air disable 0 false; sleep 2; [ \"$(settings get global airplane_mode_on)\" = 1 ] && air disable 0 false; exit 0",
        seconds
    ))
}

/// The volume escape gesture: six presses, +1 up and -1 down, inside five seconds.
#[derive(Default)]
pub struct EscapeGesture {
    seq: [i32; 6],
    at: [i64; 6],
}

impl EscapeGesture {
    pub fn push(&mut self, up: bool, now_ns: i64) -> bool {
        self.seq.copy_within(1.., 0);
        self.at.copy_within(1.., 0);
        self.seq[5] = if up { 1 } else { -1 };
        self.at[5] = now_ns;
        if self.seq == [1, 1, 1, -1, -1, -1] && self.at[5] - self.at[0] <= ESCAPE_WINDOW_NS {
            self.seq = [0; 6];
            return true;
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn gain() -> OwnValueFacts {
        OwnValueFacts {
            write_only: false,
            have_orig: true,
            safe: false,
            integer: true,
            db_scale: false,
            volume_name: true,
            already_ours: false,
        }
    }

    /// SET watch: 0 or a negative value is never, any positive value is at least 50 ms.
    #[test]
    fn a_watch_interval_is_never_or_at_least_fifty_ms() {
        assert_eq!(watch_ms(0), 0);
        assert_eq!(watch_ms(-5), 0);
        assert_eq!(watch_ms(1), 50);
        assert_eq!(watch_ms(49), 50);
        assert_eq!(watch_ms(50), 50);
        assert_eq!(watch_ms(100), 100);
    }

    /// An amplifier's switch held off for the call (a rest control) is never switched back on after the phone's own
    /// call audio has ended, even if it was on when the call took it; to a call that still runs (the app gone in
    /// mid-call) it is given back as the phone's audio software last set it. Any other control gets its original.
    #[test]
    fn a_rest_control_is_given_back_only_to_a_call_that_still_runs() {
        assert_eq!(give_back(true, 0, true), GiveBack::Stays);
        assert_eq!(give_back(true, 0, false), GiveBack::Stays);
        assert_eq!(give_back(true, -1, true), GiveBack::Stays);
        assert_eq!(give_back(true, 1, true), GiveBack::Seen);
        assert_eq!(give_back(true, 1, false), GiveBack::Original);
        for held in [-1, 0, 1] {
            assert_eq!(give_back(false, held, true), GiveBack::Original);
            assert_eq!(give_back(false, held, false), GiveBack::Original);
        }
    }

    /// A kernel whose bounds check refuses its own value (a Qualcomm codec's SX volume) is found out
    /// by asking before our value goes in; a control with nothing a driver could disagree about is
    /// never asked.
    #[test]
    fn the_kernel_is_asked_for_its_own_value_of_gains_only() {
        assert!(asks_own_value_first(&gain()));
        // A gain known by its dB scale, not by its name
        assert!(asks_own_value_first(&OwnValueFacts {
            db_scale: true,
            volume_name: false,
            ..gain()
        }));
        // A number that is no gain
        assert!(!asks_own_value_first(&OwnValueFacts {
            db_scale: false,
            volume_name: false,
            ..gain()
        }));
        // A switch or an enum has no range
        assert!(!asks_own_value_first(&OwnValueFacts {
            integer: false,
            ..gain()
        }));
        // Already at our value: one write is enough
        assert!(!asks_own_value_first(&OwnValueFacts {
            already_ours: true,
            ..gain()
        }));
        // Nothing to give back when no original was read, and nothing is written in safe mode or to a write-only control
        assert!(!asks_own_value_first(&OwnValueFacts {
            have_orig: false,
            ..gain()
        }));
        assert!(!asks_own_value_first(&OwnValueFacts {
            safe: true,
            ..gain()
        }));
        assert!(!asks_own_value_first(&OwnValueFacts {
            write_only: true,
            ..gain()
        }));
    }

    /// The driver's refusal of a value is EINVAL; any other failure (a busy device, a vanished
    /// control) says nothing about its range and is not remembered. The list never outgrows its room.
    #[test]
    fn only_a_bounds_refusal_is_remembered_and_only_while_there_is_room() {
        let mut refused = Vec::new();
        assert!(remember_refusal(&mut refused, 7, libc::EINVAL, 2));
        assert_eq!(refused, vec![7]);
        assert!(!remember_refusal(&mut refused, 8, libc::EIO, 2));
        assert!(!remember_refusal(&mut refused, 8, libc::EBUSY, 2));
        assert_eq!(refused, vec![7]);
        assert!(remember_refusal(&mut refused, 9, libc::EINVAL, 2));
        assert!(!remember_refusal(&mut refused, 10, libc::EINVAL, 2));
        assert_eq!(refused, vec![7, 9]);
    }

    /// A control that reads as it was written needs no second look; one that reads otherwise, or
    /// cannot be read, is decided on what the second look says.
    #[test]
    fn only_an_answer_that_differs_from_the_write_is_looked_at_twice() {
        assert!(!held_needs_recheck(&[0], Some(&[0])));
        assert!(!held_needs_recheck(&[0], None));
        assert!(held_needs_recheck(&[0], Some(&[256])));
        assert!(held_needs_recheck(&[0, 3], Some(&[0, 4])));
    }

    /// The same codec's volumes read 256 too high below 0 dB (our 0 comes back as 256); a clamping
    /// driver reads 1 for our 0. That answer counts only if it repeats; someone else's write between
    /// the two reads would not.
    #[test]
    fn a_reading_that_differs_from_the_write_counts_only_when_it_repeats() {
        assert_eq!(learned_held(&[0], Some(&[256]), Some(&[256])), vec![256]);
        assert_eq!(learned_held(&[0], Some(&[1]), Some(&[1])), vec![1]);
        // The second read gives another answer: someone else wrote in between
        assert_eq!(learned_held(&[0], Some(&[256]), Some(&[50])), vec![0]);
        // No second read, no first read
        assert_eq!(learned_held(&[0], Some(&[256]), None), vec![0]);
        assert_eq!(learned_held(&[0], None, Some(&[256])), vec![0]);
        // Reads as written: our value, whatever the second read says
        assert_eq!(learned_held(&[0], Some(&[0]), Some(&[256])), vec![0]);
        // Every value of a multi-value control
        assert_eq!(
            learned_held(&[0, 3], Some(&[1, 3]), Some(&[1, 3])),
            vec![1, 3]
        );
    }

    /// A daemon that found no sound card looks every 3 s for the first two minutes, then every 30 s.
    #[test]
    fn a_missing_sound_card_is_looked_for_often_at_first_then_rarely() {
        assert_eq!(card_look_next(1000, 1000), 1003);
        assert_eq!(card_look_next(1119, 1000), 1122);
        assert_eq!(card_look_next(1120, 1000), 1150);
        assert_eq!(card_look_next(5000, 1000), 5030);
    }

    /// Battery care must never stop charging by suspending the input: that takes the USB data link down too.
    #[test]
    fn no_cut_node_suspends_the_usb_input() {
        assert!(CUT_NODES
            .iter()
            .all(|node| !node.path.contains("input_suspend")));
    }

    /// A MediaTek phone (Redmi Note 8 Pro) has no other node: its battery command stops the charge with "0 1" and
    /// lets it run with "0 0", keeping the USB input on.
    #[test]
    fn mediatek_battery_command_holds_the_charge() {
        let mtk = CUT_NODES
            .iter()
            .find(|node| node.path == "/proc/mtk_battery_cmd/current_cmd");
        let mtk = mtk.map(|node| (node.stop, node.run));
        assert_eq!(mtk, Some(("0 1", "0 0")));
    }

    /// Every input suspend node an earlier daemon used as its cut is cleared at start.
    #[test]
    fn every_old_input_suspend_cut_is_cleared() {
        for node in [
            "/sys/class/power_supply/battery/input_suspend",
            "/sys/class/power_supply/usb/input_suspend",
            "/sys/class/qcom-battery/input_suspend",
        ] {
            assert!(SUSPEND_NODES.contains(&node), "{node}");
        }
    }

    #[test]
    fn parses_c_integer_bases() {
        assert_eq!(parse_c_int("0"), Some(0));
        assert_eq!(parse_c_int("42"), Some(42));
        assert_eq!(parse_c_int("-7"), Some(-7));
        assert_eq!(parse_c_int("0x10"), Some(16));
        assert_eq!(parse_c_int("010"), Some(8));
        assert_eq!(parse_c_int(""), None);
        assert_eq!(parse_c_int("x"), None);
    }

    #[test]
    fn parses_call_and_silence_specs() {
        let voice: &[u8] = b"Voice";
        assert_eq!(
            parse_call_spec(b"Voice=1,0x2,-3"),
            Some((voice, vec![1, 2, -3]))
        );
        assert_eq!(parse_call_spec(b"Voice="), Some((voice, vec![])));
        assert_eq!(parse_call_spec(b"=1"), None);
        assert_eq!(parse_call_spec(b"Voice=1,2,3,4,5"), None);
        assert_eq!(parse_call_spec(b"Voice=On"), None);
        let speaker: &[u8] = b"Speaker";
        assert_eq!(parse_silence_spec(b"Speaker=1"), Some((speaker, 1)));
        assert_eq!(parse_silence_spec(b"Speaker=1x"), None);
        assert_eq!(parse_silence_spec(b"Speaker="), None);
    }

    #[test]
    fn non_utf8_control_names_stay_bytes() {
        let name: &[u8] = b"Amp\xff Mute";
        let mut t = Tokens::new(b"HAS Amp\xff Mute");
        assert_eq!(t.next(), Some(&b"HAS"[..]));
        assert_eq!(t.rest(), Some(name));
        assert_eq!(parse_silence_spec(b"Amp\xff Mute=1"), Some((name, 1)));
        assert_eq!(
            parse_call_orig_line(b"Amp\xff Mute\t0,1"),
            Some((name, vec![0, 1]))
        );
        assert_eq!(parse_call_orig_line(b"\t1"), None);
        assert_eq!(parse_call_orig_line(b"no tab"), None);
    }

    #[test]
    fn validates_names_interfaces_and_roles() {
        assert!(valid_iface("wlan0"));
        assert!(valid_iface("rmnet_data0"));
        assert!(!valid_iface("wlan0;rm"));
        assert!(!valid_iface("toolonginterfacename"));
        assert!(valid_pkg("com.keremgok.hermessim.host"));
        assert!(!valid_pkg("bad pkg"));
        assert!(valid_role("android.app.role.SMS"));
        assert!(!valid_role("android.app.role.HOME"));
    }

    #[test]
    fn validates_uids_and_sessions() {
        assert_eq!(valid_uid("10123"), Some(10123));
        assert_eq!(valid_uid(""), None);
        assert_eq!(valid_uid("10x"), None);
        assert_eq!(valid_session("1"), Some(1));
        assert_eq!(valid_session("3"), None);
    }

    #[test]
    fn the_live_session_is_the_one_whose_pcm_alone_is_held() {
        assert_eq!(session_of(1, 0), 1);
        assert_eq!(session_of(0, 1), 2);
        // Nothing held yet, both held, or a PCM that cannot be read: the slot's session stands
        assert_eq!(session_of(0, 0), 0);
        assert_eq!(session_of(1, 1), 0);
        assert_eq!(session_of(-1, 1), 0);
        assert_eq!(session_of(1, -1), 0);
        assert_eq!(session_of(-1, -1), 0);
    }

    #[test]
    fn the_voice_pcms_are_used_only_when_both_are_known_and_differ() {
        assert!(voice_pcms_usable(0, 1));
        assert!(!voice_pcms_usable(-1, 1));
        assert!(!voice_pcms_usable(0, -1));
        assert!(!voice_pcms_usable(3, 3));
    }

    #[test]
    fn a_call_starts_on_the_session_the_phone_already_runs_on() {
        assert_eq!(start_session(2, 1), 1);
        assert_eq!(start_session(1, 2), 2);
        // Not seen yet (0), or the same: what was asked
        assert_eq!(start_session(2, 0), 2);
        assert_eq!(start_session(1, 1), 1);
    }

    #[test]
    fn charge_band_matches_the_c_math() {
        assert_eq!(charge_band(0), (0, 0));
        assert_eq!(charge_band(100), (0, 0));
        assert_eq!(charge_band(60), (57, 62));
        assert_eq!(charge_band(30), (30, 32));
        assert_eq!(charge_band(95), (92, 95));
        assert_eq!(charge_band(99), (96, 95));
    }

    #[test]
    fn effective_level_takes_the_lower_recent_reading() {
        // Android's reading, when set and recent and lower, wins so a high gauge never holds the charger off
        assert_eq!(effective_level(80, 60, true), 60);
        // Android higher than the kernel: the kernel still decides
        assert_eq!(effective_level(60, 80, true), 60);
        // Android's reading is stale: the kernel decides whatever it says
        assert_eq!(effective_level(80, 60, false), 80);
        // No reading from Android yet (-1): the kernel decides
        assert_eq!(effective_level(80, -1, true), 80);
        // Equal readings: the kernel's value stands
        assert_eq!(effective_level(70, 70, true), 70);
    }

    #[test]
    fn charge_status_reports_held_and_stuck() {
        assert_eq!(
            charge_status_line(60, 57, 62, false, true, false),
            "target=60 resume=57 drain=62 cutting=0 held=1 stuck=0"
        );
        assert_eq!(
            charge_status_line(0, 0, 0, true, true, true),
            "target=0 resume=0 drain=0 cutting=1 held=1 stuck=1"
        );
    }

    #[test]
    fn netblock_commands_are_the_same_shell() {
        let on = netblock_script(10123, true);
        assert_eq!(
            on,
            "for b in /system/bin/iptables /system/bin/ip6tables; do $b -w 5 -N hermessim_block 2>/dev/null; $b -w 5 -C OUTPUT -j hermessim_block 2>/dev/null || $b -w 5 -I OUTPUT 1 -j hermessim_block; $b -w 5 -C hermessim_block -m owner --uid-owner 10123 -j REJECT 2>/dev/null || $b -w 5 -A hermessim_block -m owner --uid-owner 10123 -j REJECT; done"
        );
        let off = netblock_script(10123, false);
        assert_eq!(
            off,
            "for b in /system/bin/iptables /system/bin/ip6tables; do $b -w 5 -N hermessim_block 2>/dev/null; $b -w 5 -C OUTPUT -j hermessim_block 2>/dev/null || $b -w 5 -I OUTPUT 1 -j hermessim_block; while $b -w 5 -D hermessim_block -m owner --uid-owner 10123 -j REJECT 2>/dev/null; do :; done; done"
        );
    }

    #[test]
    fn c_number_conversions_match() {
        assert_eq!(c_strtoll("0"), (0, 1));
        assert_eq!(c_strtoll("0x"), (0, 1));
        assert_eq!(c_strtoll("0x10"), (16, 4));
        assert_eq!(c_strtoll("010"), (8, 3));
        assert_eq!(c_strtoll("08"), (0, 1));
        assert_eq!(c_strtoll("  -7x"), (-7, 4));
        assert_eq!(c_strtoll("x"), (0, 0));
        assert_eq!(c_strtoll("+0Xff"), (255, 5));
        assert_eq!(c_strtoll("99999999999999999999"), (i64::MAX, 20));
    }

    #[test]
    fn c_prefix_and_atoi_conversions_match() {
        assert_eq!(c_strtoll_prefix("12junk"), 12);
        assert_eq!(c_atoi("0x10"), 0);
        assert_eq!(c_atoi("  -42x"), -42);
        assert_eq!(c_atoi(""), 0);
    }

    #[test]
    fn escape_needs_six_presses_and_the_order() {
        let mut g = EscapeGesture::default();
        let mut fired = false;
        for (i, up) in [true, true, true].into_iter().enumerate() {
            fired |= g.push(up, i as i64 * 100);
        }
        for (i, up) in [false, false, false].into_iter().enumerate() {
            fired |= g.push(up, 1000 + i as i64 * 100);
        }
        assert!(fired);

        let mut g = EscapeGesture::default();
        let mut fired = false;
        for (i, up) in [true, true, false, true, false, false]
            .into_iter()
            .enumerate()
        {
            fired |= g.push(up, i as i64 * 100);
        }
        assert!(!fired);

        let mut g = EscapeGesture::default();
        let mut fired = false;
        for (i, up) in [true, true, true, false, false, false]
            .into_iter()
            .enumerate()
        {
            fired |= g.push(up, i as i64 * 1_000_000_001);
        }
        assert!(!fired);
    }

    #[test]
    fn the_5s_audio_line_keeps_the_c_field_order() {
        let w = AudioWindow {
            sent: 500,
            txdrop: 0,
            recv: 499,
            peak: 20458,
            played: 500,
            depth_max: 4,
            fps: 99.94,
            jb_ms: 22.0,
            floor: 15,
            prime: 2,
            keep: 1,
            period: 480,
            frame_ms: 20,
            loss: 10,
            ..Default::default()
        };
        assert_eq!(
            audio_5s_line(&w),
            "audio 5s: sent=500 txdrop=0 recv=499 fec=0 plc=0 late=0 catchup=0 caperr=0 peak=20458 played=500 depthmax=4 (99.9 fps) | held: jb=22.0ms floor=150ms reopen=0 (tune prime=2 keep=1 period=480 frame=20 loss=10)"
        );
        let idle = AudioWindow {
            jb_ms: -1.0,
            ..Default::default()
        };
        assert!(audio_5s_line(&idle).contains("| held: jb=-1.0ms floor=0ms reopen=0"));
    }

    #[test]
    fn frame_and_loss_take_only_their_values() {
        assert_eq!(
            [10, 20, 15, 0].map(frame_ticks),
            [Some(1), Some(2), None, None]
        );
        assert_eq!(
            [0, 30, 101, -1].map(loss_percent),
            [Some(0), Some(30), None, None]
        );
    }

    #[test]
    fn frame_max_takes_no_cap_or_a_cap_a_frame_can_keep() {
        assert_eq!(
            [0, 10, 20, 250, 9, 251, -1].map(|b| frame_max_bytes(b, 250)),
            [Some(0), Some(10), Some(20), Some(250), None, None, None]
        );
    }

    #[test]
    fn a_cap_lowers_the_bit_rate_and_drops_fec_and_lifting_it_restores_the_phones_loss() {
        // 20 bytes every 10 ms is 16 kbit/s, under the normal 24
        let set = [20, 0].map(|cap| capped_encoder(cap, 24000, 15));
        assert_eq!(set, [(16000, 0, 0), (24000, 1, 15)]);
    }

    #[test]
    fn call_totals_use_the_c_keys_in_order() {
        let t = CallTotals {
            cap: 1200,
            voiced: 800,
            sent: 1190,
            played: 1195,
            peak: 21000,
            txdrop: 3,
            noclient: 7,
            recv: 1180,
            plc: 12,
            starved: 5,
            live: 1150,
            capms: 14100,
            caperr: 2,
            fec: 9,
            late: 4,
            stepped: None,
        };
        assert_eq!(
            call_totals_line(&t),
            "cap=1200 voiced=800 sent=1190 played=1195 peak=21000 txdrop=3 noclient=7 recv=1180 plc=12 starved=5 live=1150 capms=14100 caperr=2 fec=9 late=4"
        );
    }

    /// A stepped route adds its set-ups and the call stream's rate at the end; a call whose stream never came up
    /// says 0 set-ups.
    #[test]
    fn a_stepped_routes_totals_end_with_its_set_ups_and_rate() {
        let t = CallTotals {
            stepped: Some((2, 32000)),
            ..CallTotals::default()
        };
        assert!(call_totals_line(&t).ends_with(" late=0 steps=2 vrate=32000"));
        let t = CallTotals {
            stepped: Some((0, 0)),
            ..CallTotals::default()
        };
        assert!(call_totals_line(&t).ends_with(" late=0 steps=0 vrate=0"));
    }

    #[test]
    fn the_capture_clock_skips_the_gap_after_an_error() {
        let ms = 1_000_000i64;
        let mut c = CapClock::default();
        assert_eq!(c.read(1000 * ms), 0); // the first read only starts the clock
        assert_eq!(c.read(1010 * ms), 10);
        assert_eq!(c.read(1022 * ms), 22);
        c.error();
        assert_eq!(c.read(1522 * ms), 22); // 500 ms of failing stream is not slow capture
        assert_eq!(c.read(1534 * ms), 34);
    }

    #[test]
    fn the_network_cycle_runs_three_to_thirty_seconds() {
        assert_eq!(net_cycle_script(2), None);
        assert_eq!(net_cycle_script(31), None);
        assert_eq!(net_cycle_script(0), None);
        assert_eq!(
            net_cycle_script(5).as_deref(),
            Some("air() { cmd connectivity airplane-mode $1 2>/dev/null || { settings put global airplane_mode_on $2; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $3; }; }; air enable 1 true; sleep 5; air disable 0 false; sleep 2; [ \"$(settings get global airplane_mode_on)\" = 1 ] && air disable 0 false; exit 0")
        );
        assert!(net_cycle_script(3).is_some());
        assert!(net_cycle_script(30).is_some());
    }

    #[test]
    fn enum_items_keep_the_c_separators_and_cut() {
        let items = vec![
            (0, b"Off".to_vec()),
            (1, b"On".to_vec()),
            (2, b"Auto".to_vec()),
        ];
        assert_eq!(enum_join(&items, 1500), b"Off|On|Auto");
        // The kernel would not describe item 0: the C output still starts with the separator.
        assert_eq!(enum_join(&items[1..], 1500), b"|On|Auto");
        // Cut before a whole item, never inside one.
        assert_eq!(enum_join(&items, 8), b"Off|On");
    }

    #[test]
    fn only_the_word_quiet_keeps_the_outputs_silent_after_a_call() {
        assert!(call_end_keeps_quiet(Some(b"quiet")));
        assert!(!call_end_keeps_quiet(None));
        for other in [
            &b""[..],
            b"QUIET",
            b"Quiet",
            b"quiet2",
            b"quiet ",
            b"loud",
            b"1",
        ] {
            assert!(!call_end_keeps_quiet(Some(other)), "{:?}", other);
        }
    }

    #[test]
    fn call_originals_values_follow_strtoll() {
        assert_eq!(parse_call_orig_values("1,0,-3"), Some(vec![1, 0, -3]));
        assert_eq!(parse_call_orig_values("1,"), Some(vec![1]));
        assert_eq!(parse_call_orig_values("1,2,3,4,5"), Some(vec![1, 2, 3, 4]));
        assert_eq!(parse_call_orig_values(""), None);
        assert_eq!(parse_call_orig_values("1,,2"), None);
        assert_eq!(parse_call_orig_values("1x"), None);
        assert_eq!(parse_call_orig_values(" 7"), Some(vec![7]));
    }

    #[test]
    fn arp_lines_need_the_hex_prefixes() {
        let line = "192.168.43.12    0x1         0x2         aa:bb:cc:dd:ee:ff     *        ap0";
        assert_eq!(
            parse_arp_line(line),
            Some(("192.168.43.12", "aa:bb:cc:dd:ee:ff", "ap0", 2))
        );
        assert_eq!(parse_arp_line("192.168.43.12 1 2 aa:bb *  ap0"), None);
        assert_eq!(parse_arp_line("192.168.43.12 0x1 0xzz aa:bb * ap0"), None);
        assert_eq!(parse_arp_line("192.168.43.12 0x1 0x2 aa:bb *"), None);
    }

    #[test]
    fn a_control_name_is_the_rest_of_the_line() {
        let mut t = Tokens::new("HAS Voice Tx Device Mute");
        assert_eq!(t.next(), Some(&b"HAS"[..]));
        assert_eq!(t.rest(), Some(&b"Voice Tx Device Mute"[..]));
        assert_eq!(t.next(), None);

        let mut t = Tokens::new("  SET  mute.tx  Voice Tx");
        assert_eq!(t.next(), Some(&b"SET"[..]));
        assert_eq!(t.next(), Some(&b"mute.tx"[..]));
        assert_eq!(t.rest(), Some(&b" Voice Tx"[..]));
    }

    #[test]
    fn a_missing_control_name_is_none() {
        let mut t = Tokens::new("HAS");
        assert_eq!(t.next(), Some(&b"HAS"[..]));
        assert_eq!(t.rest(), None);

        let mut t = Tokens::new("HAS ");
        assert_eq!(t.next(), Some(&b"HAS"[..]));
        assert_eq!(t.rest(), None);
    }

    #[test]
    fn a_pcm_rate_falls_back_to_the_nearest_opus_rate() {
        assert_eq!(accepted_rate(16000, 8000, 48000), Some(16000));
        assert_eq!(accepted_rate(44100, 8000, 16000), Some(16000));
        assert_eq!(accepted_rate(4000, 12000, 48000), Some(12000));
        assert_eq!(accepted_rate(44100, 44100, 44100), Some(44100));
        assert_eq!(accepted_rate(32000, 44100, 44100), None);
    }

    #[test]
    fn pcm_channels_are_clamped_into_the_interval() {
        assert_eq!(accepted_channels(1, 2, 8), 2);
        assert_eq!(accepted_channels(4, 1, 2), 2);
        assert_eq!(accepted_channels(2, 1, 8), 2);
    }

    #[test]
    fn call_values_take_one_trailing_comma() {
        use CallValuesError::{NotANumber, TooMany};
        let cases: [(&str, Result<Vec<i64>, CallValuesError>); 6] = [
            ("", Ok(vec![])),
            ("1,0x2,", Ok(vec![1, 2])),
            ("1,2,3,4,", Ok(vec![1, 2, 3, 4])),
            ("1,2,3,4,5", Err(TooMany)),
            ("1,,2", Err(NotANumber)),
            ("On", Err(NotANumber)),
        ];
        for (input, want) in cases {
            assert_eq!(parse_call_values(input), want, "{input:?}");
        }
    }

    #[test]
    fn a_restarted_logcat_continues_after_the_last_whole_line() {
        let tail = b"11-10 09:00:00.000 cut first line\n11-11 10:20:30.456  1  2 I x: a\nno time\n11-11 10:20:31.789  1  2 I x: b\npartial";
        assert_eq!(last_log_time(tail).as_deref(), Some("11-11 10:20:31.789"));
        assert_eq!(last_log_time(b"11-11 10:20:31.789 only line"), None);
        assert_eq!(last_log_time(b"x\nshort"), None);
    }

    #[test]
    fn a_repeated_state_is_said_once_and_each_change_again() {
        let last = std::sync::atomic::AtomicI8::new(-1);
        // The first POWERKEY 1 after a start, then the keepalive's repeats once a minute
        assert!(first_or_changed(&last, true));
        assert!(!first_or_changed(&last, true));
        assert!(!first_or_changed(&last, true));
        // The guard went off, then on again: each change is said once
        assert!(first_or_changed(&last, false));
        assert!(!first_or_changed(&last, false));
        assert!(first_or_changed(&last, true));
        // Right after a boot the guard may not have wrapped Telecom yet: that first "off" is said too
        let fresh = std::sync::atomic::AtomicI8::new(-1);
        assert!(first_or_changed(&fresh, false));
        assert!(!first_or_changed(&fresh, false));
    }

    #[test]
    fn tune_values_are_bounded() {
        assert_eq!(tune_values(2, 1, 480), Some((2, 1, 480)));
        assert_eq!(tune_values(0, 1, 480), None);
        assert_eq!(tune_values(9, 1, 480), None);
        assert_eq!(tune_values(2, 7, 480), None);
        assert_eq!(tune_values(2, 1, 500), None);
    }
}
