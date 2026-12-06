// ALSA mixer ownership, call routing, safe mode and call originals. GPL-3.0-or-later.
#![cfg(target_os = "android")]

use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;
use std::os::unix::io::RawFd;

use libc::{c_char, c_int, c_long};

use crate::alsa::*;
use crate::platform::{self, kernel_name};
use crate::protocol::{
    asks_own_value_first, c_atoi, c_strtoll_prefix, give_back, held_needs_recheck, learned_held,
    parse_c_int, parse_call_orig_line, remember_refusal, session_of, shown, start_session,
    voice_pcms_usable, watch_ms, CallValuesError, GiveBack, OwnValueFacts, MAX_VALUES, NAME_LEN,
};

pub const MAX_MANAGED: usize = 64;
pub const MAX_CALL_CONTROLS: usize = 64;
const OWN_WRITE_GRACE_NS: i64 = 100_000_000;
const CRUMB: &str = "/data/adb/hermessim/applying";
const CRUMB_LINGER_NS: i64 = 5_000_000_000;
const SAFE_FILE: &str = "/data/adb/hermessim/safe";
const CALL_ORIG: &str = "/data/adb/hermessim/call-originals";

/// Control names are byte strings, as the kernel and the C daemon hold them.
#[derive(Clone)]
pub struct Profile {
    pub capture: Vec<u8>,
    pub rec_config: Vec<u8>,
    pub inject1: Vec<u8>,
    pub inject2: Vec<u8>,
    pub mute_tx: Vec<u8>,
    pub mute_rx: Vec<u8>,
    pub vsid: i64,
    pub ramp: i64,
    pub capture_pcm: i32,
    pub capture_rate: i32,
    pub capture_channels: i32,
    pub inject_pcm: i32,
    pub inject_rate: i32,
    pub inject_channels: i32,
    pub loopback: bool,
    /// The two voice sessions' own PCMs (-1: not known), see `Mixer::follow_session`.
    pub voice_pcm: [i32; 2],
    /// The call's held controls are read back this often (ms, 0 = at control events only): for a driver that tells
    /// of no change to its controls (`SET watch`).
    pub watch_ms: i32,
    /// A stepped route's uplink selector (empty: the route is not a stepped one, see stepped.rs).
    pub uplink_select: Vec<u8>,
    /// The codec's own word on the rate it was last set up for, playback and recording: a stepped route's rate on a
    /// kernel that tells no stream's (empty: none).
    pub rate_play: Vec<u8>,
    pub rate_rec: Vec<u8>,
}

impl Default for Profile {
    fn default() -> Self {
        Self {
            capture: Vec::new(),
            rec_config: Vec::new(),
            inject1: Vec::new(),
            inject2: Vec::new(),
            mute_tx: b"Voice Tx Device Mute".to_vec(),
            mute_rx: b"Voice Rx Device Mute".to_vec(),
            vsid: 4294967295,
            ramp: 20,
            capture_pcm: 0,
            capture_rate: 16000,
            capture_channels: 1,
            inject_pcm: 0,
            inject_rate: 48000,
            inject_channels: 2,
            loopback: false,
            voice_pcm: [-1, -1],
            watch_ms: 0,
            uplink_select: Vec::new(),
            rate_play: Vec::new(),
            rate_rec: Vec::new(),
        }
    }
}

#[derive(Clone)]
pub struct Managed {
    pub name: Vec<u8>,
    pub numid: u32,
    pub count: u32,
    pub want: [i64; MAX_VALUES],
    pub nwant: usize,
    /// What the control reads as while it holds our value (see `learn_held`): not always `want`.
    pub held: [i64; MAX_VALUES],
    pub orig: ElemValue,
    pub have_orig: bool,
    pub write_only: bool,
    /// The host's own output silence: held past the call's end, until QUIET_END.
    pub linger: bool,
    /// Our value is the control's value at rest (`SET call.rest`): given back only to a call that still runs.
    pub rest: bool,
    /// The value someone else last put there while we held it (rest controls).
    pub seen: [i64; MAX_VALUES],
    pub have_seen: bool,
    pub enumerated: bool,
    pub last_write_ns: i64,
    pub info: ElemInfo,
    pub reapply_sec: i64,
    pub reapplies: u32,
    pub paused_until_sec: i64,
}

impl Managed {
    fn empty(name: &[u8], numid: u32, info: ElemInfo) -> Self {
        Self {
            name: name.to_vec(),
            numid,
            count: info.count,
            want: [0; MAX_VALUES],
            nwant: 0,
            held: [0; MAX_VALUES],
            orig: unsafe { std::mem::zeroed() },
            have_orig: false,
            write_only: false,
            linger: false,
            rest: false,
            seen: [0; MAX_VALUES],
            have_seen: false,
            enumerated: info.type_ == ELEM_TYPE_ENUMERATED,
            last_write_ns: 0,
            info,
            reapply_sec: 0,
            reapplies: 0,
            paused_until_sec: 0,
        }
    }
}

#[derive(Clone)]
pub struct CallControl {
    pub name: Vec<u8>,
    pub values: Vec<i64>,
    /// Keeps the host's own output silent: held past the call's end when the client asks for it
    /// (CALL_END quiet).
    pub quiet: bool,
    /// Its value at rest is the one we hold (`SET call.rest`), see [Managed::rest].
    pub rest: bool,
}

pub struct Crumb {
    pub boot_id: String,
    pub safe: bool,
    until_ns: i64,
}

impl Crumb {
    pub fn new() -> Self {
        Self {
            boot_id: String::new(),
            safe: false,
            until_ns: 0,
        }
    }

    fn boot_reason() -> String {
        unsafe {
            let mut buf = [0u8; 96];
            let mut n =
                __system_property_get(c"sys.boot.reason".as_ptr(), buf.as_mut_ptr() as *mut c_char);
            if n <= 0 {
                n = __system_property_get(
                    c"ro.boot.bootreason".as_ptr(),
                    buf.as_mut_ptr() as *mut c_char,
                );
            }
            if n > 0 {
                let n = (n as usize).min(buf.len());
                let end = buf[..n].iter().position(|&b| b == 0).unwrap_or(n);
                String::from_utf8_lossy(&buf[..end]).into_owned()
            } else {
                String::new()
            }
        }
    }

    fn boot_was_normal() -> (bool, String) {
        let raw = Self::boot_reason();
        let why = if raw.is_empty() {
            "unknown".to_string()
        } else {
            raw.clone()
        };
        if raw.is_empty() {
            return (false, why);
        }
        let low = raw.to_ascii_lowercase();
        const CRASH: &[&str] = &[
            "panic", "watchdog", "wdog", "wdt", "crash", "oops", "kernel", "hard", "hw_reset",
            "abnormal", "fault", "bug", "sdi", "ramdump", "unknown", "warm", "reset",
        ];
        if CRASH.iter().any(|w| low.contains(w)) {
            return (false, why);
        }
        let normal = low.starts_with("reboot")
            || low.starts_with("shutdown")
            || low.starts_with("cold")
            || low.contains("userrequested");
        (normal, why)
    }

    pub fn start(&mut self) {
        self.boot_id =
            std::fs::read_to_string("/proc/sys/kernel/random/boot_id").unwrap_or_default();
        let prev = std::fs::read_to_string(CRUMB).unwrap_or_default();
        if !prev.is_empty() && prev != self.boot_id {
            let (normal, why) = Self::boot_was_normal();
            if normal {
                crate::logw!(
                    "the last boot ended while audio controls were being written, but by an ordinary '{}': not safe mode",
                    why
                );
            } else {
                self.safe = true;
                crate::loge!(
                    "SAFE MODE: the last boot ended ('{}') while audio controls were being written; none are written this boot",
                    why
                );
                if let Ok(mut f) = create_0600(SAFE_FILE) {
                    let _ = f.write_all(self.boot_id.as_bytes());
                    let _ = f.sync_all();
                }
            }
        }
        let _ = std::fs::remove_file(CRUMB);
        let safe = std::fs::read_to_string(SAFE_FILE).unwrap_or_default();
        if !safe.is_empty() && safe == self.boot_id {
            if !self.safe {
                crate::loge!("SAFE MODE (this boot): no mixer writes");
            }
            self.safe = true;
        } else if !safe.is_empty() {
            let _ = std::fs::remove_file(SAFE_FILE);
        }
    }

    pub fn boot_line(&self) -> String {
        let id = self.boot_id.split('\n').next().unwrap_or("");
        format!("boot {}", id)
    }

    pub fn arm(&mut self) {
        if self.boot_id.is_empty() {
            return;
        }
        let now = platform::now_ns(libc::CLOCK_MONOTONIC);
        if self.until_ns == 0 {
            if let Ok(mut f) = create_0600(CRUMB) {
                let _ = f.write_all(self.boot_id.as_bytes());
                let _ = f.sync_all();
            }
        }
        self.until_ns = now + CRUMB_LINGER_NS;
    }

    pub fn clear(&mut self) {
        if self.until_ns != 0 {
            let _ = std::fs::remove_file(CRUMB);
        }
        self.until_ns = 0;
    }

    /// Milliseconds until the breadcrumb goes, or -1.
    pub fn tick(&mut self) -> i64 {
        if self.until_ns == 0 {
            return -1;
        }
        let now = platform::now_ns(libc::CLOCK_MONOTONIC);
        let ms = (self.until_ns - now) / 1_000_000;
        if ms <= 0 {
            self.clear();
            -1
        } else {
            ms
        }
    }
}

extern "C" {
    fn __system_property_get(name: *const c_char, value: *mut c_char) -> c_int;
}

pub struct Mixer {
    pub card: i32,
    pub ctl: RawFd,
    pub profile: Profile,
    pub managed: Vec<Managed>,
    pub perm: Vec<Managed>,
    pub call_controls: Vec<CallControl>,
    pub call: bool,
    /// A call is over and its routes are given back, but the controls that keep the host's own
    /// outputs silent are still held (`managed` holds only those then): Android plays a tone of
    /// its own into the earpiece after a call has ended (four seconds of "busy" when the far end
    /// was, a beep after any call), and a host that let go at the call's end was heard playing
    /// it. Ends with QUIET_END, a new call, the client going away or our exit.
    pub quiet: bool,
    /// The voice session whose route is in use; `asked` is the one CALL_START named.
    pub session: i32,
    pub asked: i32,
    /// Until then (monotonic seconds, 0 = not following) the main loop looks by itself for the
    /// phone's voice session.
    follow_until_sec: i64,
    pub remutes: u32,
    pub safe: bool,
    pub crumb: Crumb,
    /// Controls whose kernel refused to take their own value back: left alone from then on, so a
    /// later call does not ask again.
    refused: Vec<u32>,
    /// The next look at the held controls (monotonic ms, see [Mixer::watch_tick]).
    watch_at_ms: i64,
    /// This call's route is a stepped one (stepped.rs): its selector is ours to put back.
    stepped: bool,
}

impl Mixer {
    pub fn new(card: i32, ctl: RawFd) -> Self {
        Self {
            card,
            ctl,
            profile: Profile::default(),
            managed: Vec::new(),
            perm: Vec::new(),
            call_controls: Vec::new(),
            call: false,
            quiet: false,
            session: 0,
            asked: 0,
            follow_until_sec: 0,
            remutes: 0,
            safe: false,
            crumb: Crumb::new(),
            refused: Vec::new(),
            watch_at_ms: 0,
            stepped: false,
        }
    }

    pub fn audio_cfg(&self) -> crate::audio::AudioCfg {
        crate::audio::AudioCfg {
            card: self.card,
            capture_pcm: self.profile.capture_pcm,
            capture_rate: self.profile.capture_rate,
            capture_channels: self.profile.capture_channels,
            inject_pcm: self.profile.inject_pcm,
            inject_rate: self.profile.inject_rate,
            inject_channels: self.profile.inject_channels,
            loopback: self.profile.loopback,
            voice_pcm: self.profile.voice_pcm[0],
            stepped: self.stepped,
            ctl: self.ctl,
            rate_play: self.integer_numid(&self.profile.rate_play),
            rate_rec: self.integer_numid(&self.profile.rate_rec),
        }
    }

    /// The numid of an integer control of this name, 0 when there is none.
    fn integer_numid(&self, name: &[u8]) -> u32 {
        if name.is_empty() {
            return 0;
        }
        ctl_info(self.ctl, name)
            .filter(|info| info.type_ == crate::alsa::ELEM_TYPE_INTEGER)
            .map_or(0, |info| info.id.numid)
    }

    /// A stepped route's uplink selector at this item; true when written.
    fn select_write(&mut self, item: u8) -> bool {
        let name = self.profile.uplink_select.clone();
        if name.is_empty() {
            return false;
        }
        let Some(info) = ctl_info(self.ctl, &name) else {
            return false;
        };
        let mut tmp = Managed::empty(&name, info.id.numid, info);
        let (ctl, safe) = (self.ctl, self.safe);
        ctl_write(ctl, safe, &mut self.crumb, &mut tmp, &[i64::from(item)], 1)
    }

    /// A stepped route's capture side asks for its selector (stepped.rs). After the second step the phone's own call
    /// path is up: its outputs were switched on around now, so the held controls are looked at right away.
    pub fn on_step(&mut self) {
        let Some(item) = crate::audio::step_take() else {
            return;
        };
        let ok = self.call && self.stepped && self.select_write(item);
        crate::audio::step_done(ok);
        crate::logi!(
            "uplink selector '{}' -> {}: {}",
            shown(&self.profile.uplink_select),
            if item == crate::stepped::AT_OUR_STREAM {
                "our stream"
            } else {
                "the phone's microphone"
            },
            if ok { "ok" } else { "NOT written" }
        );
        if ok && item == crate::stepped::AT_OUR_STREAM {
            self.reapply_held();
        }
    }

    pub fn manage_managed(
        &mut self,
        name: &[u8],
        want: &[i64],
        n: usize,
        write_only: bool,
    ) -> bool {
        let ctl = self.ctl;
        let safe = self.safe;
        let crumb = &mut self.crumb;
        let (list, other) = (&mut self.managed, &self.perm);
        let w = Want {
            name,
            values: want,
            n,
            write_only,
        };
        manage_in(ctl, safe, crumb, (list, other), &mut self.refused, &w)
    }

    pub fn manage_perm(&mut self, name: &[u8], want: &[i64], n: usize, write_only: bool) -> bool {
        let ctl = self.ctl;
        let safe = self.safe;
        let crumb = &mut self.crumb;
        let (list, other) = (&mut self.perm, &self.managed);
        let w = Want {
            name,
            values: want,
            n,
            write_only,
        };
        manage_in(ctl, safe, crumb, (list, other), &mut self.refused, &w)
    }

    pub fn set_by_name(&mut self, name: &[u8], values: &[i64], n: usize) {
        if name.is_empty() {
            return;
        }
        let Some(info) = ctl_info(self.ctl, name) else {
            return;
        };
        let mut tmp = Managed::empty(name, info.id.numid, info);
        tmp.write_only = false;
        let ctl = self.ctl;
        let safe = self.safe;
        let crumb = &mut self.crumb;
        if ctl_write(ctl, safe, crumb, &mut tmp, values, n) {
            crate::logi!(
                "set '{}' ({} ...)",
                shown(name),
                values.first().copied().unwrap_or(0)
            );
        }
    }

    pub fn clear_device_mutes(&mut self) {
        let off = [0i64, self.profile.vsid, self.profile.ramp];
        let tx = self.profile.mute_tx.clone();
        let rx = self.profile.mute_rx.clone();
        self.set_by_name(&tx, &off, 3);
        self.set_by_name(&rx, &off, 3);
    }

    pub fn restore_all(&mut self, why: &str) {
        self.restore_calls(why, false);
    }

    /// Every managed control gets its original value back. With `keep_quiet` the controls that
    /// keep the host's own outputs silent stay held and managed (see [Mixer::quiet]).
    pub fn restore_calls(&mut self, why: &str, keep_quiet: bool) {
        crate::audio::call_end();
        if self.stepped {
            // Our streams are closed: the selector back at the phone's own microphone, for a USB headset's call some
            // day (the kernel acts on this control only while that capture stream is prepared)
            self.select_write(crate::stepped::AT_MICROPHONE);
            self.stepped = false;
        }
        let mut kept = 0usize;
        for i in (0..self.managed.len()).rev() {
            if keep_quiet && self.managed[i].linger {
                kept += 1;
                continue;
            }
            self.restore_one(i, why);
        }
        if kept > 0 {
            self.managed.retain(|m| m.linger);
            crate::logi!(
                "{} control(s) of the host's own outputs stay held ({})",
                kept,
                why
            );
        } else {
            self.managed.clear();
        }
        self.quiet = kept > 0;
        self.call = false;
        self.session = 0;
        self.asked = 0;
        self.follow_until_sec = 0;
        self.clear_device_mutes();
        if self.ctl >= 0 && !self.safe {
            // In safe mode nothing was restored, nor could be. What is still held is saved for a
            // start after a crash.
            if self.quiet {
                self.call_orig_save();
            } else {
                let _ = std::fs::remove_file(CALL_ORIG);
            }
        }
    }

    fn restore_one(&mut self, i: usize, why: &str) {
        let name = self.managed[i].name.clone();
        let ctl = self.ctl;
        let safe = self.safe;
        let crumb = &mut self.crumb;
        if self.managed[i].write_only {
            let off = [0i64, self.profile.vsid, self.profile.ramp];
            ctl_write(ctl, safe, crumb, &mut self.managed[i], &off, 3);
            crate::logi!("restored '{}' ({})", shown(&name), why);
        } else {
            self.give_back(i, why);
        }
    }

    /// A managed control's own value again; a rest control only for a call that still runs, and then with the value
    /// the phone's audio software last put there (see [crate::protocol::give_back]).
    fn give_back(&mut self, i: usize, why: &str) {
        // Only a rest control asks the kernel: every other one gets its original as before
        let held = if self.managed[i].rest {
            self.voice_held(self.profile.voice_pcm[0])
        } else {
            0
        };
        let (ctl, safe) = (self.ctl, self.safe);
        let m = &mut self.managed[i];
        let name = m.name.clone();
        match give_back(m.rest, held, m.have_seen) {
            GiveBack::Stays => {
                crate::logi!(
                    "'{}' stays at our value: the phone's call audio is over ({})",
                    shown(&name),
                    why
                );
                return;
            }
            GiveBack::Seen => {
                let (seen, n) = (m.seen, m.nwant);
                ctl_write(ctl, safe, &mut self.crumb, m, &seen, n);
            }
            GiveBack::Original => {
                ctl_restore(ctl, safe, &mut self.crumb, m);
            }
        }
        if m.rest {
            crate::logi!(
                "restored '{}' for the call that still runs ({})",
                shown(&name),
                why
            );
        } else {
            crate::logi!("restored '{}' ({})", shown(&name), why);
        }
    }

    pub fn restore_perm(&mut self) {
        for i in 0..self.perm.len() {
            let name = self.perm[i].name.clone();
            let ctl = self.ctl;
            let safe = self.safe;
            let crumb = &mut self.crumb;
            let m = &mut self.perm[i];
            ctl_restore(ctl, safe, crumb, m);
            crate::logi!("restored silence control '{}'", shown(&name));
        }
    }

    /// Is this PCM's playback side held open by the phone's audio: 1 / 0, -1 when it cannot be told.
    fn voice_held(&self, device: i32) -> i32 {
        crate::alsa::pcm_held(self.ctl, device).map_or(-1, i32::from)
    }

    /// The voice session the phone's call audio runs on, 0 = cannot tell.
    ///
    /// Qualcomm plays "Incall_Music" into a call of the first voice session only and
    /// "Incall_Music_2" into one of the second, and the phone's own audio software chooses which
    /// session a call gets. It mostly follows the SIM's slot, and the slot is all the app knows when
    /// it sends CALL_START. A Nokia 3.2 ran its calls on the first session with its SIM in the
    /// second slot: the far end heard nothing of the phone's user. The kernel shows the choice: a
    /// session's own PCM (VoiceMMode1 / VoiceMMode2) is held open while the call's voice path runs.
    /// The slot's session stands unless exactly one of the two is open and it is the other one.
    fn live_session(&self) -> i32 {
        let [pcm1, pcm2] = self.profile.voice_pcm;
        if !voice_pcms_usable(pcm1, pcm2) {
            return 0;
        }
        session_of(self.voice_held(pcm1), self.voice_held(pcm2))
    }

    /// The first managed control of this name gets its original value back and is ours no more.
    fn unmanage(&mut self, name: &[u8], why: &str) {
        let Some(i) = self.managed.iter().position(|m| m.name == name) else {
            return;
        };
        if self.managed[i].write_only {
            crate::logi!("restored '{}' ({})", shown(name), why);
        } else {
            self.give_back(i, why);
        }
        self.managed.remove(i);
    }

    /// Is the main loop still looking for the phone's voice session by itself.
    pub fn following(&self) -> bool {
        self.call && self.follow_until_sec != 0 && platform::now_sec() < self.follow_until_sec
    }

    /// During a call: the phone's voice session is another one than the route in use is for, so the
    /// route follows it. The old route goes first: the inject stream is then without a route for a
    /// moment (its writes fail and are retried), never on both. Called at control events (a voice
    /// path that starts sets hundreds of controls) and, until a session was seen, from the main loop.
    pub fn follow_session(&mut self) {
        if !self.call {
            return;
        }
        let live = self.live_session();
        if live == 0 {
            return;
        }
        self.follow_until_sec = 0;
        if live == self.session {
            return;
        }
        let (old, now) = (self.route_of(self.session), self.route_of(live));
        crate::logw!(
            "the phone's call audio runs on voice session {} (the SIM's slot said {}): session {} -> {}",
            live,
            self.asked,
            self.session,
            live
        );
        self.session = live;
        if old == now {
            return;
        }
        self.unmanage(&old, "the other voice session");
        self.manage_managed(&now, &[1i64], 1, false);
        self.call_orig_save();
    }

    fn route_of(&self, session: i32) -> Vec<u8> {
        if session == 2 {
            self.profile.inject2.clone()
        } else {
            self.profile.inject1.clone()
        }
    }

    pub fn call_start(&mut self, asked: i32) -> i32 {
        if self.call && asked == self.asked {
            crate::logi!("CALL_START session={}: already active, ignored", asked);
            return self.managed.len() as i32;
        }
        if self.call {
            self.restore_all("new CALL_START");
        }
        // The last call's output silence, still held: this call's now
        let kept = if self.quiet { self.managed.len() } else { 0 };
        self.asked = asked;
        // A voice path that is up already says which session it is; else the slot's, until one shows
        let live = self.live_session();
        let session = start_session(asked, live);
        if session != asked {
            crate::logw!(
                "the phone's call audio runs on voice session {} (the SIM's slot said {})",
                live,
                asked
            );
        }
        let inject = self.route_of(session);
        let mono = [1i64];
        let on = [1i64];
        let mute = [1i64, self.profile.vsid, self.profile.ramp];
        let mut applied = 0i32;
        let rec = self.profile.rec_config.clone();
        let cap = self.profile.capture.clone();
        applied += self.manage_managed(&rec, &mono, 1, false) as i32;
        applied += self.manage_managed(&cap, &on, 1, false) as i32;
        applied += self.manage_managed(&inject, &on, 1, false) as i32;
        let tx = self.profile.mute_tx.clone();
        let rx = self.profile.mute_rx.clone();
        applied += self.manage_managed(&tx, &mute, 3, true) as i32;
        applied += self.manage_managed(&rx, &mute, 3, true) as i32;
        applied += self.apply_call_controls(kept);
        self.call = true;
        self.quiet = false;
        self.session = session;
        self.remutes = 0;
        self.watch_at_ms = platform::now_ns(libc::CLOCK_MONOTONIC) / 1_000_000;
        self.arm_follow(live);
        self.begin_audio();
        self.call_orig_save();
        let other = if session != asked {
            " (asked for the other)"
        } else {
            ""
        };
        crate::logi!(
            "CALL_START session={}{}: {} controls applied",
            session,
            other,
            applied
        );
        applied
    }

    /// The call's audio pump. A stepped route (stepped.rs) needs the phone's own call PCM: its selector starts at the
    /// phone's microphone and the pump asks for the rest; without that PCM there is no call audio.
    fn begin_audio(&mut self) {
        let has_select = !self.profile.uplink_select.is_empty();
        self.stepped = has_select && self.profile.voice_pcm[0] >= 0;
        if has_select && !self.stepped {
            crate::loge!(
                "a stepped route without the phone's call PCM (voice.pcm.1): no call audio"
            );
            return;
        }
        if self.stepped && !self.select_write(crate::stepped::AT_MICROPHONE) {
            crate::logw!(
                "uplink selector '{}' not written",
                shown(&self.profile.uplink_select)
            );
        }
        crate::audio::call_begin(self.audio_cfg());
    }

    /// The profile's call controls; the first `kept` managed ones are still held from the call
    /// before (see [Mixer::quiet]) and stay as they are. Returns how many are in force.
    fn apply_call_controls(&mut self, kept: usize) -> i32 {
        let controls = self.call_controls.clone();
        let mut applied = 0;
        for c in controls {
            if self.managed[..kept].iter().any(|m| m.name == c.name) {
                applied += 1;
                continue;
            }
            if !self.manage_managed(&c.name, &c.values, c.values.len(), false) {
                continue;
            }
            applied += 1;
            // Only a control nothing else of this call manages: one managed twice ends at its
            // first original, which a part restored ahead of the other would break
            let Some((last, before)) = self.managed.split_last_mut() else {
                continue;
            };
            let twice = before.iter().any(|m| m.numid == last.numid);
            last.linger = c.quiet && !twice;
            last.rest = c.rest && !twice;
        }
        applied
    }

    /// A session not seen yet (dialling: the phone's voice path may start after CALL_START): the
    /// main loop looks for 10 s.
    fn arm_follow(&mut self, live: i32) {
        let [pcm1, pcm2] = self.profile.voice_pcm;
        self.follow_until_sec = if live == 0 && voice_pcms_usable(pcm1, pcm2) {
            platform::now_sec() + 10
        } else {
            0
        };
    }

    pub fn call_control_add(&mut self, spec: &[u8]) -> bool {
        let Some(eq) = spec.iter().rposition(|&c| c == b'=') else {
            return false;
        };
        if eq == 0 {
            return false;
        }
        if self.call_controls.len() >= MAX_CALL_CONTROLS {
            crate::loge!("too many call controls: '{}' dropped", shown(spec));
            return false;
        }
        if eq >= NAME_LEN {
            return false;
        }
        let values = match crate::protocol::parse_call_values(&spec[eq + 1..]) {
            Ok(values) => values,
            Err(CallValuesError::TooMany) => {
                crate::loge!(
                    "call control '{}': more than {} values",
                    shown(spec),
                    MAX_VALUES
                );
                return false;
            }
            Err(CallValuesError::NotANumber) => {
                crate::loge!("call control '{}': not a number", shown(spec));
                return false;
            }
        };
        self.call_controls.push(CallControl {
            name: spec[..eq].to_vec(),
            values,
            quiet: false,
            rest: false,
        });
        true
    }

    /// "SET call.quiet <control name>": that call control keeps the host's own output silent (a
    /// volume at nothing, an amplifier's mute); sent after the control's "SET call" line.
    pub fn call_control_quiet(&mut self, name: &[u8]) -> bool {
        self.mark_call_control(name, |c| c.quiet = true)
    }

    /// "SET call.rest <control name>": that call control's value at rest is the one we hold (an amplifier's switch,
    /// off), so it is given back only to a call that still runs (see [crate::protocol::give_back]); sent after the
    /// control's "SET call" line.
    pub fn call_control_rest(&mut self, name: &[u8]) -> bool {
        self.mark_call_control(name, |c| c.rest = true)
    }

    /// Marks the call control of this name; false when there is none.
    fn mark_call_control(&mut self, name: &[u8], mark: impl FnOnce(&mut CallControl)) -> bool {
        self.call_controls
            .iter_mut()
            .find(|c| c.name == name)
            .map(mark)
            .is_some()
    }

    pub fn silence_add(&mut self, spec: &[u8]) -> bool {
        let Some(eq) = spec.iter().rposition(|&c| c == b'=') else {
            return false;
        };
        if eq == 0 || eq >= NAME_LEN {
            return false;
        }
        let name = &spec[..eq];
        let Some(value) = parse_c_int(&spec[eq + 1..]) else {
            crate::loge!("silence '{}': not a number", shown(spec));
            return false;
        };
        if let Some(i) = self.perm.iter().position(|m| m.name == name) {
            let ctl = self.ctl;
            let safe = self.safe;
            let crumb = &mut self.crumb;
            let m = &mut self.perm[i];
            if ctl_write(ctl, safe, crumb, m, &[value], 1) {
                m.want[0] = value;
                learn_held(ctl, safe, crumb, m);
            }
            return true;
        }
        self.manage_perm(name, &[value], 1, false)
    }

    pub fn set_key(&mut self, key: &[u8], val: &[u8]) -> bool {
        // A stepped route's controls: a name too long for a control is refused, not cut
        let stepped_key = matches!(
            key,
            b"uplink.select" | b"voice.rate.play" | b"voice.rate.rec"
        );
        if stepped_key && val.len() >= NAME_LEN {
            return false;
        }
        if let Some(dst) = self.name_key(key) {
            set_name(dst, val);
            return true;
        }
        match key {
            b"call" => self.call_control_add(val),
            b"call.quiet" => self.call_control_quiet(val),
            b"call.rest" => self.call_control_rest(val),
            b"watch" => {
                self.profile.watch_ms = watch_ms(c_atoi(val));
                true
            }
            b"call.clear" => {
                self.call_controls.clear();
                true
            }
            b"silence" => self.silence_add(val),
            _ => self.number_key(key, val),
        }
    }

    /// The profile field a control-name key sets.
    fn name_key(&mut self, key: &[u8]) -> Option<&mut Vec<u8>> {
        let p = &mut self.profile;
        Some(match key {
            b"capture" => &mut p.capture,
            b"rec_config" => &mut p.rec_config,
            b"inject.1" => &mut p.inject1,
            b"inject.2" => &mut p.inject2,
            b"mute.tx" => &mut p.mute_tx,
            b"mute.rx" => &mut p.mute_rx,
            b"uplink.select" => &mut p.uplink_select,
            b"voice.rate.play" => &mut p.rate_play,
            b"voice.rate.rec" => &mut p.rate_rec,
            _ => return None,
        })
    }

    /// A number key; false for an unknown key.
    fn number_key(&mut self, key: &[u8], val: &[u8]) -> bool {
        let p = &mut self.profile;
        match key {
            b"mute.vsid" => p.vsid = c_strtoll_prefix(val),
            b"mute.ramp" => p.ramp = c_strtoll_prefix(val),
            b"loopback" => p.loopback = c_atoi(val) != 0,
            _ => {
                let Some(dst) = int_key(p, key) else {
                    return false;
                };
                *dst = c_atoi(val);
            }
        }
        true
    }

    /// "name;name;..." of the managed controls, cut at a whole name before 1800 bytes.
    pub fn status_names(&self) -> Vec<u8> {
        let mut out = Vec::new();
        for m in &self.managed {
            if out.len() + m.name.len() + 1 >= 1800 {
                break;
            }
            out.extend_from_slice(&m.name);
            out.push(b';');
        }
        out
    }

    pub fn call_orig_save(&mut self) {
        let tmp = format!("{}.tmp", CALL_ORIG);
        let Ok(mut f) = std::fs::File::create(&tmp) else {
            crate::logw!("save {}: {}", CALL_ORIG, platform::errstr());
            return;
        };
        let mut out = format!("{}\n", self.crumb.boot_line()).into_bytes();
        let mut n = 0usize;
        // A rest control stays at our value after a crash too (see `give_back`)
        for m in self
            .managed
            .iter()
            .filter(|m| !m.write_only && m.have_orig && !m.rest)
        {
            out.extend_from_slice(&call_orig_line(m));
            n += 1;
        }
        // A full disk must not rename a truncated file into place.
        let ok = f.write_all(&out).is_ok() && f.sync_all().is_ok();
        drop(f);
        if !ok || n == 0 || std::fs::rename(&tmp, CALL_ORIG).is_err() {
            if !ok {
                crate::logw!("save {} failed", CALL_ORIG);
            }
            let _ = std::fs::remove_file(&tmp);
        }
    }

    pub fn call_orig_restore(&mut self) {
        let Ok(text) = std::fs::read(CALL_ORIG) else {
            return;
        };
        let boot = format!("{}\n", self.crumb.boot_line());
        let mut chunks = text.split_inclusive(|&b| b == b'\n');
        if chunks.next() != Some(boot.as_bytes()) {
            crate::logi!("call originals from another boot: dropped");
            let _ = std::fs::remove_file(CALL_ORIG);
            return;
        }
        // Whole lines only: a last line without its newline was cut by a crash mid-write.
        let saved: Vec<(&[u8], Vec<i64>)> = chunks
            .map_while(|chunk| chunk.strip_suffix(b"\n"))
            .filter_map(parse_call_orig_line)
            .take(MAX_MANAGED)
            .collect();
        crate::logw!(
            "a previous run died mid-call: restoring {} call control(s)",
            saved.len()
        );
        for (name, vals) in saved.into_iter().rev() {
            self.set_by_name(name, &vals, vals.len());
        }
        let _ = std::fs::remove_file(CALL_ORIG);
    }

    pub fn on_ctl_event(&mut self, numid: u32) {
        let ctl = self.ctl;
        let safe = self.safe;
        let crumb = &mut self.crumb;
        reapply_in(ctl, safe, crumb, &mut self.managed, numid);
        let ctl = self.ctl;
        let safe = self.safe;
        let crumb = &mut self.crumb;
        reapply_in(ctl, safe, crumb, &mut self.perm, numid);
    }

    pub fn is_device_mute(&self, numid: u32) -> bool {
        self.managed
            .iter()
            .any(|m| m.write_only && m.numid == numid)
    }

    pub fn reassert_device_mutes(&mut self) {
        for i in 0..self.managed.len() {
            if !self.managed[i].write_only {
                continue;
            }
            let want = self.managed[i].want;
            let n = self.managed[i].nwant;
            let ctl = self.ctl;
            let safe = self.safe;
            let crumb = &mut self.crumb;
            let m = &mut self.managed[i];
            ctl_write(ctl, safe, crumb, m, &want, n);
        }
        self.remutes += 1;
        if self.remutes <= 20 || self.remutes.is_multiple_of(100) {
            crate::logi!(
                "device mutes re-asserted after a route change (#{})",
                self.remutes
            );
        }
    }

    pub fn drain_ctl_events(&mut self) {
        let mut route_changed = false;
        for _ in 0..64 {
            if self.ctl < 0 {
                break;
            }
            let mut ev: ElemEvent = unsafe { std::mem::zeroed() };
            let n = unsafe {
                libc::read(
                    self.ctl,
                    &mut ev as *mut ElemEvent as *mut libc::c_void,
                    std::mem::size_of::<ElemEvent>(),
                )
            };
            if n != std::mem::size_of::<ElemEvent>() as isize {
                break;
            }
            if ev.type_ == EVENT_ELEM {
                let elem = unsafe { ev.data.elem };
                if elem.mask & EVENT_MASK_VALUE != 0 && elem.mask != EVENT_MASK_REMOVE {
                    self.on_ctl_event(elem.id.numid);
                    if (self.call || self.quiet) && !self.is_device_mute(elem.id.numid) {
                        route_changed = true;
                    }
                }
            }
        }
        if route_changed {
            if self.call {
                self.reassert_device_mutes();
            }
            self.reapply_held();
        }
        self.follow_session();
    }

    /// The call's held controls too, by reading them back: not every driver tells of a write to its
    /// own control (an amplifier's volume set anew by the phone's audio service as it switches a
    /// path on came with no event, so the value held for the call was gone and nothing here knew).
    /// The same budget as any re-apply.
    fn reapply_held(&mut self) {
        let ids: Vec<u32> = self
            .managed
            .iter()
            .filter(|m| !m.write_only)
            .map(|m| m.numid)
            .collect();
        for numid in ids {
            reapply_in(
                self.ctl,
                self.safe,
                &mut self.crumb,
                &mut self.managed,
                numid,
            );
        }
    }

    /// A profile that asks for it (`SET watch`) has the held controls read back every `watch_ms`, during a call and
    /// while its quiet controls are held: its driver tells of no change (MediaTek's older one answers every write
    /// with "nothing changed", so the phone's own audio software switching an amplifier on comes with no control
    /// event).
    fn watching(&self) -> bool {
        (self.call || self.quiet) && self.profile.watch_ms > 0 && self.ctl >= 0
    }

    /// Milliseconds until the next look at the held controls, None when nothing is watched.
    pub fn watch_wait_ms(&self, now_ms: i64) -> Option<i64> {
        self.watching().then(|| (self.watch_at_ms - now_ms).max(0))
    }

    /// The look at the held controls, when it is due (the budget of any re-apply).
    pub fn watch_tick(&mut self, now_ms: i64) {
        if !self.watching() || now_ms < self.watch_at_ms {
            return;
        }
        self.reapply_held();
        self.watch_at_ms = now_ms + i64::from(self.profile.watch_ms);
    }

    pub fn inventory(&self, path: &str) -> Result<i32, i32> {
        if self.ctl < 0 {
            return Err(-1);
        }
        let mut list: ElemList = unsafe { std::mem::zeroed() };
        if ioctl_ptr(self.ctl, CTL_ELEM_LIST, &mut list) != 0 {
            return Err(-1);
        }
        let total = list.count;
        let mut ids = vec![ElemId::zeroed(); total.max(1) as usize];
        list.space = total;
        list.pids = ids.as_mut_ptr();
        if ioctl_ptr(self.ctl, CTL_ELEM_LIST, &mut list) != 0 {
            return Err(-1);
        }
        let used = list.used.min(total);
        let tmp = format!("{}.tmp", path);
        let mut f = match std::fs::File::create(&tmp) {
            Ok(f) => f,
            Err(_) => return Err(-2),
        };
        let mut out = Vec::new();
        let mut n = 0i32;
        for id in ids.iter().take(used as usize) {
            let Some(info) = ctl_info_numid(self.ctl, id.numid) else {
                continue;
            };
            out.extend_from_slice(&inventory_line(self.ctl, &info));
            n += 1;
        }
        // A full disk must not rename a truncated list into place.
        let ok = f.write_all(&out).is_ok() && f.flush().is_ok();
        drop(f);
        if !ok || std::fs::rename(&tmp, path).is_err() {
            crate::loge!("inventory: writing {} failed", tmp);
            let _ = std::fs::remove_file(&tmp);
            return Err(-2);
        }
        crate::logi!("inventory: {} controls -> {}", n, path);
        Ok(n)
    }

    pub fn has(&self, name: &[u8]) -> Option<(u32, Vec<u8>)> {
        let info = ctl_info(self.ctl, name)?;
        let items = if info.type_ == ELEM_TYPE_ENUMERATED {
            enum_items(self.ctl, &info, 1500)
        } else {
            Vec::new()
        };
        Some((info.count, items))
    }
}

/// One call-originals line: "<name>\t<v1>,<v2>...\n" with the control's saved values.
fn call_orig_line(m: &Managed) -> Vec<u8> {
    let count = (m.count as usize).min(MAX_VALUES);
    let values: Vec<String> = (0..count)
        .map(|k| {
            if m.enumerated {
                (elem_enum(&m.orig, k) as i64).to_string()
            } else {
                (elem_integer(&m.orig, k) as i64).to_string()
            }
        })
        .collect();
    let mut line = m.name.clone();
    line.extend_from_slice(format!("\t{}\n", values.join(",")).as_bytes());
    line
}

/// One inventory line: numid, name, type, count and the range or the enum items, tab-separated.
fn inventory_line(ctl: RawFd, info: &ElemInfo) -> Vec<u8> {
    const TYPES: [&str; 7] = ["none", "bool", "int", "enum", "bytes", "iec958", "int64"];
    let ty = TYPES.get(info.type_ as usize).copied().unwrap_or("?");
    let mut line = format!("{}\t", info.id.numid).into_bytes();
    line.extend_from_slice(&kernel_name(&info.id.name));
    line.extend_from_slice(format!("\t{}\t{}\t", ty, info.count).as_bytes());
    match info.type_ {
        ELEM_TYPE_INTEGER => {
            let (min, max) = info_integer(info);
            line.extend_from_slice(format!("{}..{}", min, max).as_bytes());
        }
        ELEM_TYPE_INTEGER64 => {
            let (min, max) = unsafe { (info.value.integer64.min, info.value.integer64.max) };
            line.extend_from_slice(format!("{}..{}", min, max).as_bytes());
        }
        ELEM_TYPE_ENUMERATED => {
            line.extend_from_slice(&enum_items(ctl, info, 64 * NAME_LEN));
            let count = info_enum_items(info);
            if count > 64 {
                line.extend_from_slice(format!("|...({})", count).as_bytes());
            }
        }
        _ => {}
    }
    line.push(b'\n');
    line
}

fn create_0600(path: &str) -> std::io::Result<std::fs::File> {
    std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(path)
}

/// A control to take over: its name, the values to hold and whether it is written without being read back.
struct Want<'a> {
    name: &'a [u8],
    values: &'a [i64],
    n: usize,
    write_only: bool,
}

/// "-" clears a control name; any other value is cut to NAME_LEN - 1 bytes, as the C copies it.
fn set_name(dst: &mut Vec<u8>, val: &[u8]) {
    if val == b"-" {
        dst.clear();
        return;
    }
    *dst = val[..val.len().min(NAME_LEN - 1)].to_vec();
}

/// The profile field an atoi key sets.
fn int_key<'a>(p: &'a mut Profile, key: &[u8]) -> Option<&'a mut i32> {
    Some(match key {
        b"capture.pcm" => &mut p.capture_pcm,
        b"inject.pcm" => &mut p.inject_pcm,
        b"voice.pcm.1" => &mut p.voice_pcm[0],
        b"voice.pcm.2" => &mut p.voice_pcm[1],
        b"capture.rate" => &mut p.capture_rate,
        b"capture.channels" => &mut p.capture_channels,
        b"inject.rate" => &mut p.inject_rate,
        b"inject.channels" => &mut p.inject_channels,
        _ => return None,
    })
}

/// The control's own list and the other owner's list (one owner per control).
type Lists<'a> = (&'a mut Vec<Managed>, &'a [Managed]);

fn manage_in(
    ctl: RawFd,
    safe: bool,
    crumb: &mut Crumb,
    lists: Lists,
    refused: &mut Vec<u32>,
    w: &Want,
) -> bool {
    let (list, other) = lists;
    let (name, want, n, write_only) = (w.name, w.values, w.n, w.write_only);
    let Some(info) = admit(ctl, list.len(), other, refused, w) else {
        return false;
    };
    let mut m = Managed::empty(name, info.id.numid, info);
    m.write_only = write_only;
    m.nwant = n;
    m.want[..n].copy_from_slice(&want[..n]);
    m.held[..n].copy_from_slice(&want[..n]);
    if !write_only {
        if let Some(orig) = ctl_read(ctl, m.numid) {
            m.orig = orig;
            m.have_orig = true;
        }
    }
    if !takes_own_value(ctl, safe, crumb, &mut m, refused) {
        return false;
    }
    if ctl_write(ctl, safe, crumb, &mut m, want, n) {
        learn_held(ctl, safe, crumb, &mut m);
    }
    crate::logi!(
        "managed '{}' numid={} -> {} (orig {})",
        shown(name),
        m.numid,
        want.first().copied().unwrap_or(0),
        orig_first(&m)
    );
    list.push(m);
    true
}

/// A control is taken only if the kernel takes its own value back. What it read before our first
/// write is what the call's end puts back, and a driver that refuses that number leaves the
/// control at our value until a reboot. Qualcomm's "bolero" codec declares its RX_RXn (Mix)
/// Digital Volume as an SX control of -84..40: a kernel with the bounds check for such controls
/// refuses every value above 40 there, 0 dB (84) among them, so the volumes a call held at nothing
/// stayed at -84 dB after it ("write ... failed: Invalid argument" at every call's end).
/// Asked before our value goes in, by writing the control's own value: where it is taken, that
/// changes nothing. The decision whom to ask is `protocol::asks_own_value_first`. A control that
/// refused is remembered: later calls leave it alone without asking again.
fn takes_own_value(
    ctl: RawFd,
    safe: bool,
    crumb: &mut Crumb,
    m: &mut Managed,
    refused: &mut Vec<u32>,
) -> bool {
    let facts = OwnValueFacts {
        write_only: m.write_only,
        have_orig: m.have_orig,
        safe,
        integer: m.info.type_ == ELEM_TYPE_INTEGER,
        db_scale: m.info.access & ELEM_ACCESS_TLV_READ != 0,
        volume_name: m.name.windows(6).any(|w| w == b"Volume"),
        already_ours: (0..m.nwant).all(|i| elem_integer(&m.orig, i) as i64 == m.want[i]),
    };
    if !asks_own_value_first(&facts) {
        return true;
    }
    let mut back = m.orig;
    back.id.numid = m.numid;
    crumb.arm();
    if crate::alsa::ctl_write(ctl, &mut back) {
        return true;
    }
    let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
    crate::logw!(
        "'{}' won't take its own value {} back ({}): not held, left as it is",
        shown(&m.name),
        elem_integer(&m.orig, 0),
        platform::errstr()
    );
    remember_refusal(refused, m.numid, errno, MAX_MANAGED);
    false
}

/// The values the control reads as now, as many as we hold.
fn read_values(ctl: RawFd, m: &Managed) -> Option<Vec<i64>> {
    let read = ctl_read(ctl, m.numid)?;
    Some(
        (0..m.nwant)
            .map(|i| {
                if m.enumerated {
                    elem_enum(&read, i) as i64
                } else {
                    elem_integer(&read, i) as i64
                }
            })
            .collect(),
    )
}

/// What the control reads as while it holds our value: a driver may answer a read with another
/// number than the one written (a codec's volumes read 256 too high below 0 dB: our 0 comes back
/// as 256; another driver rounds or clamps). Every look at such a control then took it for
/// rewritten by someone else: a burst of writes at each route change, then "won't keep our value"
/// for the whole call. Read back right after our write; an answer that differs counts only if a
/// second write and read give it again (someone else's write in between would not repeat).
fn learn_held(ctl: RawFd, safe: bool, crumb: &mut Crumb, m: &mut Managed) {
    let n = m.nwant;
    m.held[..n].copy_from_slice(&m.want[..n]);
    if m.write_only || safe || ctl < 0 {
        return;
    }
    let want = m.want;
    let first = read_values(ctl, m);
    let second = if held_needs_recheck(&want[..n], first.as_deref()) {
        ctl_write(ctl, safe, crumb, m, &want, n);
        read_values(ctl, m)
    } else {
        None
    };
    let held = learned_held(&want[..n], first.as_deref(), second.as_deref());
    m.held[..n].copy_from_slice(&held);
    if held != want[..n] {
        crate::logw!(
            "'{}' reads {} while it holds our {}: a change by someone else is told from that",
            shown(&m.name),
            held[0],
            want[0]
        );
    }
}

/// The control's info when `w` may be managed: 1..MAX_VALUES values, the control exists, a slot
/// is free, the values fit the control, the kernel has not refused its own value before, and no
/// other list holds it at other values.
fn admit(
    ctl: RawFd,
    held: usize,
    other: &[Managed],
    refused: &[u32],
    w: &Want,
) -> Option<ElemInfo> {
    let (name, want, n) = (w.name, w.values, w.n);
    if name.is_empty() {
        return None;
    }
    if !(1..=MAX_VALUES).contains(&n) {
        crate::loge!(
            "'{}': {} value(s) (max {}): not managed",
            shown(name),
            n,
            MAX_VALUES
        );
        return None;
    }
    let Some(info) = ctl_info(ctl, name) else {
        crate::logw!("no control '{}'", shown(name));
        return None;
    };
    if held == MAX_MANAGED {
        crate::loge!("too many managed controls");
        return None;
    }
    if !value_ok(name, &info, want, n) {
        return None;
    }
    if refused.contains(&info.id.numid) {
        return None;
    }
    let clash = other
        .iter()
        .any(|m| m.numid == info.id.numid && m.want[..n] != want[..n]);
    if clash {
        crate::loge!(
            "'{}' is already held at another value: not managed twice",
            shown(name)
        );
        return None;
    }
    Some(info)
}

/// The first original value, for the log (-1 when none was read).
fn orig_first(m: &Managed) -> i64 {
    if !m.have_orig {
        -1
    } else if m.enumerated {
        elem_enum(&m.orig, 0) as i64
    } else {
        elem_integer(&m.orig, 0) as i64
    }
}

fn ctl_write_value(
    ctl: RawFd,
    safe: bool,
    crumb: &mut Crumb,
    m: &mut Managed,
    v: &mut ElemValue,
) -> bool {
    if safe {
        return false;
    }
    v.id.numid = m.numid;
    m.last_write_ns = platform::now_ns(libc::CLOCK_MONOTONIC);
    if ctl < 0 {
        crate::loge!("write '{}': no mixer", shown(&m.name));
        return false;
    }
    crumb.arm();
    if !crate::alsa::ctl_write(ctl, v) {
        crate::loge!("write '{}' failed: {}", shown(&m.name), platform::errstr());
        return false;
    }
    true
}

fn ctl_write(
    ctl: RawFd,
    safe: bool,
    crumb: &mut Crumb,
    m: &mut Managed,
    vals: &[i64],
    n: usize,
) -> bool {
    if m.info.count != 0 && !value_ok(&m.name, &m.info, vals, n) {
        return false;
    }
    let mut v: ElemValue = unsafe { std::mem::zeroed() };
    v.id.numid = m.numid;
    if !m.write_only && ctl >= 0 {
        if let Some(read) = ctl_read(ctl, m.numid) {
            v = read;
        }
    }
    for (i, &val) in vals.iter().enumerate().take(n.min(MAX_VALUES)) {
        if m.enumerated {
            set_elem_enum(&mut v, i, val as u32);
        } else {
            set_elem_integer(&mut v, i, val as c_long);
        }
    }
    ctl_write_value(ctl, safe, crumb, m, &mut v)
}

fn ctl_restore(ctl: RawFd, safe: bool, crumb: &mut Crumb, m: &mut Managed) -> bool {
    if !m.have_orig {
        return false;
    }
    let mut v = m.orig;
    ctl_write_value(ctl, safe, crumb, m, &mut v)
}

fn reapply_in(ctl: RawFd, safe: bool, crumb: &mut Crumb, list: &mut [Managed], numid: u32) {
    for m in list.iter_mut().filter(|m| m.numid == numid) {
        if !lost_value(ctl, m) || !reapply_allowed(m) {
            continue;
        }
        crate::logw!(
            "'{}' rewritten by someone else, re-applying",
            shown(&m.name)
        );
        let want = m.want;
        let n = m.nwant;
        ctl_write(ctl, safe, crumb, m, &want, n);
    }
}

/// The control changed under us: a write-only control after our own write's grace period (it
/// cannot be read back), a readable one when it no longer holds our values or cannot be read. A
/// rest control keeps what someone else put there (see `Mixer::give_back`).
fn lost_value(ctl: RawFd, m: &mut Managed) -> bool {
    if m.write_only {
        return platform::now_ns(libc::CLOCK_MONOTONIC) - m.last_write_ns >= OWN_WRITE_GRACE_NS;
    }
    // Against what the control reads as with our value in it, which is not always our value
    // (see learn_held).
    let Some(read) = read_values(ctl, m) else {
        return true;
    };
    if read[..] == m.held[..m.nwant] {
        return false;
    }
    if m.rest {
        m.seen[..read.len()].copy_from_slice(&read);
        m.have_seen = true;
    }
    true
}

/// At most 5 re-applies in one second; a 6th leaves the control alone for 10 s.
fn reapply_allowed(m: &mut Managed) -> bool {
    let now = platform::now_sec();
    if now < m.paused_until_sec {
        return false;
    }
    if now != m.reapply_sec {
        m.reapply_sec = now;
        m.reapplies = 0;
    }
    m.reapplies += 1;
    if m.reapplies > 5 {
        m.paused_until_sec = now + 10;
        crate::loge!(
            "'{}' won't keep our value: left alone for 10 s",
            shown(&m.name)
        );
        return false;
    }
    true
}
