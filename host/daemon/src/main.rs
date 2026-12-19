// hermessimd — HermesSIM host daemon, Rust reimplementation. GPL-3.0-or-later.
//
// The control protocol, mixer ownership, call routing, box mode and audio pump mirror the C daemon
// in host/daemon: same abstract sockets, same line protocol, same files, same log lines.
//
// Protocol: newline-terminated text lines over the abstract unix socket "@hermessimd"; the client
// must be root or the uid given with --uid (checked with SO_PEERCRED).
//   HELLO | STATUS | SET <key> <value> | CALL_START <session> | CALL_END [quiet] | QUIET_END   ->   OK ... / ERR ...
//   CALL_END [quiet]  restore every touched control; with "quiet" the call controls marked as the
//                     host's own output silence ("SET call.quiet") stay held -> OK quiet=<n held>
//   QUIET_END         give those back too: the phone's audio has left the call
//   IFSTATS <iface>  -> OK rx=<bytes> tx=<bytes>   (hotspot data counter; sysfs needs root)
//   NEIGH <iface>    -> OK <n> <mac>,<ip>;...      (hotspot devices from the kernel ARP table)
//   SET keys: capture, rec_config, inject.1, inject.2, mute.tx, mute.rx, mute.vsid, mute.ramp,
//             voice.pcm.1, voice.pcm.2 (the two voice sessions' own PCMs, -1 = not known: see
//             Mixer::follow_session), call.rest <control> (given back only to a call that still
//             runs), watch <ms> (held controls read back this often), uplink.select <control> (a
//             stepped route's selector, see stepped.rs), voice.rate.play / voice.rate.rec <control>
//             (the codec's last rates); "-" clears the last three
//   CALL_START <session> -> OK applied=<n> session=<the session in use: the phone's, when it runs on the other one>
//   HAS<control>  -> OK count=n [items=a|b|c] | ERR   (auto profiles: a control on this card, an enum's options)
//   INVENTORY      -> OK <n> controls in <file>
//   TUNE [p k per] -> OK prime= keep= period=   (playout ticks, inject PCM period; live)
//   FRAME 10|20    -> OK | ERR   (length of the packets to the audio client: Bluetooth 10 ms, internet 20 ms)
//   LOSS <0..100>  -> OK | ERR   (the encoder's expected loss, from the phone's audio report)
//   AUDIO?         -> OK call= session= asked= silence= cap= voiced= sent= played= peak= txdrop= noclient= recv= plc=
//                     starved= live= capms= caperr=   (this call's totals: the call test, the app's end-of-call check)
//   Box mode (boxmode.rs): SCREEN_OFF | WAKE | POWERKEY 1|0 (also sets sys.hermessim.box, which the call-end wake
//                     guard in system_server reads) | ROLE <role> <pkg> | CHARGE <target> |
//                     CHARGE? -> OK <node> target= resume= drain= cutting= held=0|1 stuck=0|1 | ERR
//                     BATTERY <percent> -> OK   (the level Android shows; the lower of it and the kernel's decides)
//                     NETBLOCK <uid> <0|1> (iptables chain hermessim_block)
//   NETCYCLE <seconds> -> OK | ERR busy | ERR failed   (airplane mode on for 3-30 s, then off, from a detached script)
//                     + the Volume Up x3 / Volume Down x3 escape gesture, reported to the app by broadcast
//   STALL <ms>     -> OK   (debug: stall the playback thread once)
// Debug client: hermessimd --client "CMD|SLEEP n|CMD..." (one connection)

#[cfg(target_os = "android")]
#[macro_use]
mod platform;
#[cfg(target_os = "android")]
mod alsa;
#[cfg(target_os = "android")]
mod audio;
#[cfg(target_os = "android")]
mod boxmode;
#[cfg(target_os = "android")]
mod mixer;
#[cfg(target_os = "android")]
mod opus;
mod playout;
mod protocol;
mod stepped;

#[cfg(not(target_os = "android"))]
fn main() {
    println!("hermessimd-rs targets Android; run cargo test for the pure helpers");
}

#[cfg(target_os = "android")]
fn main() {
    std::process::exit(run());
}

#[cfg(target_os = "android")]
mod daemon {
    use std::sync::atomic::{AtomicBool, Ordering};

    use libc::{c_int, c_void};

    use crate::boxmode::{self, BoxState, BOX_MAX_KEYDEVS};
    use crate::mixer::Mixer;
    use crate::protocol::{ascii_arg, c_atoi, valid_iface, valid_uid, Tokens};

    const VERSION: &str = "0.1";
    const SOCK_NAME: &[u8] = b"hermessimd";
    const INVENTORY_FILE: &str = "/data/adb/hermessim/inventory.txt";
    const EXIT_UPDATE: i32 = 10;
    /// The poll timeout while a call's voice session is looked for by the main loop.
    const FOLLOW_POLL_MS: i64 = 250;
    /// The longest poll wait while no sound card is open (the look schedule is every 3 s at first).
    const CARD_POLL_MS: i64 = 3000;

    static STOP: AtomicBool = AtomicBool::new(false);
    static KEEP_SILENCE: AtomicBool = AtomicBool::new(false);

    extern "C" fn on_signal(sig: c_int) {
        if sig == libc::SIGUSR1 {
            KEEP_SILENCE.store(true, Ordering::Relaxed);
        }
        STOP.store(true, Ordering::Relaxed);
    }

    extern "C" fn on_child(_sig: c_int) {}

    struct Conn {
        fd: libc::c_int,
        owner: bool,
        used: usize,
        out_used: usize,
        buf: [u8; 1024],
        out: [u8; 4096],
    }

    impl Conn {
        fn new(owner: bool) -> Self {
            Self {
                fd: -1,
                owner,
                used: 0,
                out_used: 0,
                buf: [0; 1024],
                out: [0; 4096],
            }
        }

        fn close(&mut self) {
            if self.fd >= 0 {
                unsafe { libc::close(self.fd) };
            }
            self.fd = -1;
            self.used = 0;
            self.out_used = 0;
        }

        fn flush(&mut self) {
            while self.fd >= 0 && self.out_used > 0 {
                let n = unsafe {
                    libc::send(
                        self.fd,
                        self.out.as_ptr() as *const c_void,
                        self.out_used,
                        libc::MSG_DONTWAIT | libc::MSG_NOSIGNAL,
                    )
                };
                if n > 0 {
                    let n = n as usize;
                    self.out.copy_within(n..self.out_used, 0);
                    self.out_used -= n;
                    continue;
                }
                if n < 0 {
                    let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
                    if errno == libc::EAGAIN || errno == libc::EWOULDBLOCK || errno == libc::EINTR {
                        return;
                    }
                }
                self.out_used = 0;
                return;
            }
        }

        /// Queue one reply line; a reply carries control names as their bytes.
        fn reply(&mut self, msg: Vec<u8>) {
            if self.fd < 0 {
                return;
            }
            let mut buf = msg;
            if buf.len() > 2046 {
                buf.truncate(2046);
            }
            buf.push(b'\n');
            if self.out_used + buf.len() > self.out.len() {
                crate::logw!("reply queue full on fd {}: dropping the client", self.fd);
                self.close();
                return;
            }
            self.out[self.out_used..self.out_used + buf.len()].copy_from_slice(&buf);
            self.out_used += buf.len();
            self.flush();
        }

        /// Read what the client sent and handle every whole line. False when the client is gone.
        fn read(&mut self, mixer: &mut Mixer, boxm: &mut BoxState) -> bool {
            if let Some(keep) = self.recv_more() {
                return keep;
            }
            while let Some(line) = self.take_line() {
                handle_line(self, &line, mixer, boxm);
                if self.fd < 0 {
                    return false;
                }
            }
            if self.used == self.buf.len() - 1 {
                self.used = 0; // an overlong line is dropped
            }
            true
        }

        /// Append received bytes to the line buffer. None when bytes came in; Some(keep) when
        /// nothing did: true for a would-block or interrupted read, false for an error or EOF.
        fn recv_more(&mut self) -> Option<bool> {
            let n = unsafe {
                libc::recv(
                    self.fd,
                    self.buf.as_mut_ptr().add(self.used) as *mut c_void,
                    self.buf.len() - 1 - self.used,
                    libc::MSG_DONTWAIT,
                )
            };
            if n > 0 {
                self.used += n as usize;
                // The C daemon reads the buffer as a C string: a NUL ends it, and what came
                // after the NUL is dropped.
                if let Some(nul) = self.buf[..self.used].iter().position(|&b| b == 0) {
                    self.used = nul;
                }
                return None;
            }
            if n == 0 {
                return Some(false);
            }
            let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
            Some(errno == libc::EAGAIN || errno == libc::EWOULDBLOCK || errno == libc::EINTR)
        }

        /// The next whole line without its "\n" or "\r\n", removed from the buffer. The bytes
        /// are kept as sent: a control name need not be UTF-8.
        fn take_line(&mut self) -> Option<Vec<u8>> {
            let pos = self.buf[..self.used].iter().position(|&b| b == b'\n')?;
            let end = if pos > 0 && self.buf[pos - 1] == b'\r' {
                pos - 1
            } else {
                pos
            };
            let line = self.buf[..end].to_vec();
            self.buf.copy_within(pos + 1..self.used, 0);
            self.used -= pos + 1;
            Some(line)
        }
    }

    /// One protocol line: every command gets exactly one reply line.
    fn handle_line(c: &mut Conn, line: &[u8], mixer: &mut Mixer, boxm: &mut BoxState) {
        let mut t = Tokens::new(line);
        let Some(cmd) = t.next() else { return };
        let reply = mixer_command(cmd, &mut t, mixer)
            .or_else(|| box_command(cmd, &mut t, boxm))
            .or_else(|| other_command(cmd, &mut t))
            .unwrap_or_else(|| "ERR unknown command".into());
        c.reply(reply);
    }

    /// The mixer and call commands; None for any other command.
    fn mixer_command(cmd: &[u8], t: &mut Tokens, mixer: &mut Mixer) -> Option<Vec<u8>> {
        Some(match cmd {
            b"HELLO" => format!(
                "OK hermessimd {} card={} call={} session={}",
                VERSION, mixer.card, mixer.call as i32, mixer.session
            )
            .into(),
            b"STATUS" => cmd_status(mixer),
            b"SET" => cmd_set(t, mixer),
            b"CALL_START" => cmd_call_start(t, mixer),
            b"CALL_END" => cmd_call_end(t, mixer),
            b"QUIET_END" => {
                if mixer.quiet {
                    mixer.restore_all("QUIET_END");
                }
                "OK".into()
            }
            b"INVENTORY" => cmd_inventory(mixer),
            b"HAS" => cmd_has(t, mixer),
            b"AUDIO?" => format!(
                "OK call={} session={} asked={} silence={} {}",
                mixer.call as i32,
                mixer.session,
                mixer.asked,
                mixer.perm.len(),
                crate::audio::totals()
            )
            .into(),
            _ => return None,
        })
    }

    /// The box mode commands; None for any other command.
    fn box_command(cmd: &[u8], t: &mut Tokens, boxm: &mut BoxState) -> Option<Vec<u8>> {
        Some(match cmd {
            b"POWERKEY" => cmd_powerkey(t, boxm),
            b"SCREEN_OFF" => ok_or(boxm.screen_off() == 0, "ERR spawn failed"),
            b"WAKE" => ok_or(boxmode::screen(true) == 0, "ERR spawn failed"),
            b"ROLE" => cmd_role(t),
            b"NETBLOCK" => cmd_netblock(t, boxm),
            b"NETCYCLE" => cmd_netcycle(t, boxm),
            b"CHARGE?" => cmd_charge_query(boxm),
            b"CHARGE" => cmd_charge(t, boxm),
            b"BATTERY" => cmd_battery(t, boxm),
            _ => return None,
        })
    }

    /// The hotspot and audio tuning commands; None for any other command.
    fn other_command(cmd: &[u8], t: &mut Tokens) -> Option<Vec<u8>> {
        Some(match cmd {
            b"IFSTATS" => cmd_ifstats(t),
            b"NEIGH" => cmd_neigh(t),
            b"STALL" => {
                crate::audio::stall(t.next().map(c_atoi).unwrap_or(0));
                "OK".into()
            }
            b"TUNE" => cmd_tune(t),
            b"FRAME" => ok_or(
                crate::audio::frame(t.next().map(c_atoi).unwrap_or(0)),
                "ERR bad value",
            ),
            b"LOSS" => ok_or(
                crate::audio::loss(t.next().map(c_atoi).unwrap_or(-1)),
                "ERR bad value",
            ),
            b"FRAME_MAX" => ok_or(
                crate::audio::frame_max(t.next().map(c_atoi).unwrap_or(-1)),
                "ERR bad value",
            ),
            _ => return None,
        })
    }

    fn ok_or(ok: bool, err: &str) -> Vec<u8> {
        if ok { "OK" } else { err }.into()
    }

    fn cmd_status(mixer: &Mixer) -> Vec<u8> {
        let mut r: Vec<u8> = format!(
            "OK call={} session={} managed={} silence={} safe={} ",
            mixer.call as i32,
            mixer.session,
            mixer.managed.len(),
            mixer.perm.len(),
            mixer.safe as i32
        )
        .into();
        r.extend_from_slice(&mixer.status_names());
        r
    }

    fn cmd_set(t: &mut Tokens, mixer: &mut Mixer) -> Vec<u8> {
        let key = t.next();
        let val = t.rest();
        let ok = match (key, val) {
            (Some(key), Some(val)) => mixer.set_key(key, val),
            _ => false,
        };
        ok_or(ok, "ERR bad SET")
    }

    fn cmd_call_start(t: &mut Tokens, mixer: &mut Mixer) -> Vec<u8> {
        let session = t.next().map(c_atoi).unwrap_or(1);
        if session != 1 && session != 2 {
            return "ERR session must be 1 or 2".into();
        }
        let applied = mixer.call_start(session);
        format!("OK applied={} session={}", applied, mixer.session).into()
    }

    /// "CALL_END [quiet]": with "quiet" the call controls marked as the host's own output silence
    /// stay held until QUIET_END. The reply says how many are.
    fn cmd_call_end(t: &mut Tokens, mixer: &mut Mixer) -> Vec<u8> {
        if crate::protocol::call_end_keeps_quiet(t.next()) {
            mixer.restore_calls("CALL_END, outputs kept silent", true);
        } else {
            mixer.restore_all("CALL_END");
        }
        let kept = if mixer.quiet { mixer.managed.len() } else { 0 };
        format!("OK quiet={}", kept).into()
    }

    fn cmd_ifstats(t: &mut Tokens) -> Vec<u8> {
        match ifstats(t.next().map(ascii_arg)) {
            Some((rx, tx)) => format!("OK rx={} tx={}", rx, tx).into(),
            None => "ERR no such interface".into(),
        }
    }

    fn cmd_neigh(t: &mut Tokens) -> Vec<u8> {
        let mut list = String::new();
        let mut n = 0;
        if neigh(t.next().map(ascii_arg), &mut list, &mut n) {
            format!("OK {} {}", n, list).into()
        } else {
            "ERR bad interface".into()
        }
    }

    fn cmd_inventory(mixer: &mut Mixer) -> Vec<u8> {
        if mixer.call {
            return "ERR in call".into();
        }
        match mixer.inventory(INVENTORY_FILE) {
            Ok(n) => format!("OK {} controls in {}", n, INVENTORY_FILE).into(),
            Err(-1) => "ERR no mixer".into(),
            Err(_) => "ERR write failed".into(),
        }
    }

    fn cmd_has(t: &mut Tokens, mixer: &mut Mixer) -> Vec<u8> {
        let Some((count, items)) = t.rest().and_then(|name| mixer.has(name)) else {
            return "ERR no such control".into();
        };
        let mut r: Vec<u8> = format!("OK count={}", count).into();
        if !items.is_empty() {
            r.extend_from_slice(b" items=");
            r.extend_from_slice(&items);
        }
        r
    }

    fn cmd_tune(t: &mut Tokens) -> Vec<u8> {
        let (prime, keep, period) = (t.next(), t.next(), t.next());
        if let (Some(p), Some(k), Some(per)) = (prime, keep, period) {
            if !crate::audio::tune(c_atoi(p), c_atoi(k), c_atoi(per)) {
                return "ERR bad values".into();
            }
        }
        format!("OK {}", crate::audio::tune_get()).into()
    }

    fn cmd_powerkey(t: &mut Tokens, boxm: &mut BoxState) -> Vec<u8> {
        let on = t.next().map(|v| c_atoi(v) == 1).unwrap_or(false);
        // Box mode itself, whether or not this phone can block its power key
        boxmode::mark_box_mode(on);
        let n = boxm.power_block(on);
        if n < 0 {
            "ERR no escape gesture on this phone".into()
        } else {
            format!("OK {}", n).into()
        }
    }

    fn cmd_role(t: &mut Tokens) -> Vec<u8> {
        let rc = match (t.next(), t.next()) {
            (Some(role), Some(pkg)) => boxmode::role(ascii_arg(role), ascii_arg(pkg)),
            _ => -1,
        };
        ok_or(rc == 0, "ERR bad role or package")
    }

    fn cmd_netblock(t: &mut Tokens, boxm: &mut BoxState) -> Vec<u8> {
        let ok = match (t.next(), t.next()) {
            (Some(uid), Some(on)) => boxm.netblock(c_atoi(uid), c_atoi(on) != 0) == 0,
            _ => false,
        };
        ok_or(ok, "ERR bad uid")
    }

    fn cmd_netcycle(t: &mut Tokens, boxm: &mut BoxState) -> Vec<u8> {
        match boxm.net_cycle(t.next().map(c_atoi).unwrap_or(0)) {
            0 => "OK",
            -2 => "ERR busy",
            _ => "ERR failed",
        }
        .into()
    }

    fn cmd_charge_query(boxm: &mut BoxState) -> Vec<u8> {
        match boxm.charge_node() {
            Some(node) => format!("OK {} {}", node, boxm.charge_status()).into(),
            None => "ERR unsupported".into(),
        }
    }

    fn cmd_charge(t: &mut Tokens, boxm: &mut BoxState) -> Vec<u8> {
        match boxm.charge(t.next().map(c_atoi).unwrap_or(-1)) {
            0 => "OK",
            -2 => "ERR unsupported",
            _ => "ERR failed",
        }
        .into()
    }

    /// BATTERY <percent>: the level Android shows, told by the app; the lower of it and the kernel's decides.
    fn cmd_battery(t: &mut Tokens, boxm: &mut BoxState) -> Vec<u8> {
        boxm.battery(t.next().map(c_atoi).unwrap_or(-1));
        "OK".into()
    }

    fn ifstats(iface: Option<&str>) -> Option<(i64, i64)> {
        let iface = iface?;
        if !valid_iface(iface) {
            return None;
        }
        let read = |name: &str| -> Option<i64> {
            let path = format!("/sys/class/net/{}/statistics/{}", iface, name);
            let text = std::fs::read_to_string(path).ok()?;
            text.trim().parse::<i64>().ok()
        };
        Some((read("rx_bytes")?, read("tx_bytes")?))
    }

    fn neigh(iface: Option<&str>, out: &mut String, count: &mut i32) -> bool {
        let Some(iface) = iface else { return false };
        if !valid_iface(iface) {
            return false;
        }
        let Ok(text) = std::fs::read_to_string("/proc/net/arp") else {
            return false;
        };
        let mut lines = text.lines();
        if lines.next().is_none() {
            return false;
        }
        *count = 0;
        for line in lines {
            let Some((ip, hw, dev, flags)) = crate::protocol::parse_arp_line(line) else {
                continue;
            };
            if dev != iface || flags & 0x2 == 0 {
                continue;
            }
            let entry = format!("{},{}", hw, ip);
            let sep = if out.is_empty() { 0 } else { 1 };
            if out.len() + sep + entry.len() >= 1400 {
                break;
            }
            if sep == 1 {
                out.push(';');
            }
            out.push_str(&entry);
            *count += 1;
        }
        true
    }

    fn peer_uid(fd: libc::c_int, allowed: u32) -> Option<u32> {
        let mut cr: libc::ucred = unsafe { std::mem::zeroed() };
        let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
        let rc = unsafe {
            libc::getsockopt(
                fd,
                libc::SOL_SOCKET,
                libc::SO_PEERCRED,
                &mut cr as *mut libc::ucred as *mut c_void,
                &mut len,
            )
        };
        if rc < 0 {
            return None;
        }
        let ok = cr.uid == 0 || (allowed != u32::MAX && cr.uid == allowed);
        crate::logi!(
            "client pid={} uid={} {}",
            cr.pid,
            cr.uid,
            if ok { "accepted" } else { "REJECTED" }
        );
        if ok {
            Some(cr.uid)
        } else {
            None
        }
    }

    fn run_client(script: &str) -> i32 {
        let mut cut = script.len().min(1023);
        while !script.is_char_boundary(cut) {
            cut -= 1;
        }
        let script = &script[..cut];
        let fd = match crate::platform::connect_abstract(SOCK_NAME) {
            Ok(fd) => fd,
            Err(e) => {
                eprintln!("connect @hermessimd: {}", crate::platform::err_text(&e)); // perror's wording
                return 1;
            }
        };
        let mut rc = 0;
        for cmd in script.split('|').filter(|s| !s.is_empty()) {
            if let Some(ms) = cmd.strip_prefix("SLEEP ") {
                crate::platform::sleep_ns(c_atoi(ms) as i64 * 1_000_000_000);
                continue;
            }
            let line = format!("{}\n", cmd);
            let sent = unsafe {
                libc::send(
                    fd,
                    line.as_ptr() as *const c_void,
                    line.len(),
                    libc::MSG_NOSIGNAL,
                )
            };
            if sent < 0 {
                rc = 1;
                break;
            }
            let mut buf = [0u8; 512];
            let n = unsafe { libc::read(fd, buf.as_mut_ptr() as *mut c_void, buf.len() - 1) };
            if n <= 0 {
                rc = 1;
                break;
            }
            let text = String::from_utf8_lossy(&buf[..n as usize]);
            print!("{} -> {}", cmd, text);
            if !text.starts_with("OK") {
                rc = 1;
            }
        }
        unsafe { libc::close(fd) };
        rc
    }

    fn parse_uid(s: &str) -> Option<u32> {
        valid_uid(s)
    }

    struct Args {
        allowed: u32,
        card: Option<i32>,
        loopback: bool,
        safe: bool,
    }

    /// The command line; Err holds the exit code of a `--client` run.
    fn parse_args() -> Result<Args, i32> {
        let mut a = Args {
            allowed: u32::MAX,
            card: None,
            loopback: false,
            safe: false,
        };
        let args: Vec<String> = std::env::args().collect();
        let mut i = 1;
        while i < args.len() {
            let next = args.get(i + 1);
            match (args[i].as_str(), next) {
                ("--client", Some(script)) => return Err(run_client(script)),
                ("--uid", Some(v)) => {
                    i += 1;
                    a.allowed = parse_uid(v).unwrap_or_else(|| {
                        crate::loge!("--uid '{}' is not a uid: root only", v);
                        u32::MAX
                    });
                }
                ("--card", Some(v)) => {
                    i += 1;
                    a.card = Some(c_atoi(v));
                }
                ("--loopback", _) => a.loopback = true,
                ("--safe", _) => {
                    a.safe = true;
                    crate::loge!("SAFE MODE: started after repeated failures; no mixer writes");
                }
                _ => {}
            }
            i += 1;
        }
        Ok(a)
    }

    /// The sound card's control node: the given card, else the first of cards 0-7 that opens.
    /// Returns the fd (-1 when none opened) and the card number.
    fn open_card(given: Option<i32>) -> (libc::c_int, i32) {
        let found = try_open_card(given);
        if found.0 < 0 {
            crate::loge!(
                "no sound card mixer yet ({}): running without call audio, looking again",
                crate::platform::errstr()
            );
        }
        found
    }

    /// As [open_card], silent when there is none: the main loop asks again and again.
    fn try_open_card(given: Option<i32>) -> (libc::c_int, i32) {
        let cards = match given {
            Some(c) => c..c + 1,
            None => 0..8,
        };
        let mut found = (-1, given.unwrap_or(0));
        for c in cards {
            if let Some(fd) = crate::alsa::open_ctl(&format!("/dev/snd/controlC{}", c)) {
                found = (fd, c);
                break;
            }
        }
        if found.0 >= 0 && !crate::alsa::subscribe_events(found.0) {
            crate::logw!("event subscribe failed: {}", crate::platform::errstr());
        }
        found
    }

    fn uid_text(allowed: u32) -> i32 {
        if allowed == u32::MAX {
            -1
        } else {
            allowed as i32
        }
    }

    /// The monotonic clock in milliseconds.
    fn now_ms() -> i64 {
        crate::platform::now_ns(libc::CLOCK_MONOTONIC) / 1_000_000
    }

    fn pollfd(fd: libc::c_int, events: libc::c_short) -> libc::pollfd {
        libc::pollfd {
            fd,
            events,
            revents: 0,
        }
    }

    const GONE: libc::c_short = libc::POLLERR | libc::POLLHUP | libc::POLLNVAL;
    /// The main loop's own descriptors, ahead of the key devices.
    const FIXED_FDS: usize = 6;
    type PollSet = [libc::pollfd; FIXED_FDS + BOX_MAX_KEYDEVS];

    /// The daemon's main-loop state.
    struct Daemon {
        ls: libc::c_int,
        uev: libc::c_int,
        allowed: u32,
        mixer: Mixer,
        boxm: BoxState,
        conns: [Conn; 2],
        heartbeat: i64,
        /// The card number the command line named, if any.
        card_given: Option<i32>,
        /// Monotonic seconds at the start, and when to look for a sound card next (while none is open).
        started: i64,
        next_card_look: i64,
    }

    impl Daemon {
        /// Listener, mixer, conns, a stepped route's steps and key devices, in the main loop's fixed slots.
        fn poll_set(&self) -> (PollSet, usize) {
            let mut fds = [pollfd(-1, 0); FIXED_FDS + BOX_MAX_KEYDEVS];
            let conn_events =
                |c: &Conn| libc::POLLIN | if c.out_used > 0 { libc::POLLOUT } else { 0 };
            fds[0] = pollfd(self.ls, libc::POLLIN);
            fds[1] = pollfd(self.mixer.ctl, libc::POLLIN);
            fds[2] = pollfd(self.conns[0].fd, conn_events(&self.conns[0]));
            fds[3] = pollfd(self.uev, libc::POLLIN);
            fds[4] = pollfd(self.conns[1].fd, conn_events(&self.conns[1]));
            fds[5] = pollfd(crate::audio::step_fd(), libc::POLLIN);
            let nk = self.boxm.key_count() as usize;
            for (k, slot) in fds[FIXED_FDS..FIXED_FDS + nk].iter_mut().enumerate() {
                *slot = pollfd(self.boxm.key_fd(k), libc::POLLIN);
            }
            (fds, nk)
        }

        /// Timed work before each poll; returns the poll timeout in ms (the next heartbeat, or
        /// the crumb's deadline when that comes first).
        fn housekeeping(&mut self) -> i64 {
            self.boxm.reap();
            self.boxm.log_watch();
            self.boxm.power_check();
            let now = crate::platform::now_sec();
            self.look_for_card(now);
            if now >= self.heartbeat {
                self.boxm.charge_check();
                self.heartbeat = now + 60;
            }
            let wait_ms = (self.heartbeat - now) * 1000;
            let crumb = self.mixer.crumb.tick();
            let wait_ms = if crumb >= 0 && crumb + 50 < wait_ms {
                crumb + 50
            } else {
                wait_ms
            };
            // Still looking for the sound card: wake up in time for the next look
            let wait_ms = if self.mixer.ctl < 0 && wait_ms > CARD_POLL_MS {
                CARD_POLL_MS
            } else {
                wait_ms
            };
            self.call_wait_ms(wait_ms)
        }

        /// The poll timeout cut short for the call's own looks: a voice session not seen yet (four
        /// times a second, for 10 s at most, see Mixer::follow_session) and the held controls of a
        /// profile that has them read back (see Mixer::watch_tick).
        fn call_wait_ms(&self, wait_ms: i64) -> i64 {
            let wait_ms = if self.mixer.following() && wait_ms > FOLLOW_POLL_MS {
                FOLLOW_POLL_MS
            } else {
                wait_ms
            };
            match self.mixer.watch_wait_ms(now_ms()) {
                Some(due) if due < wait_ms => due,
                _ => wait_ms,
            }
        }

        /// No sound card at the start: on some phones it registers after the boot scripts have
        /// run, and a daemon that looked once ran without call audio until the next reboot (a
        /// Redmi K20 on Android 11 stayed in Basic mode). Looks on the schedule of
        /// [crate::protocol::card_look_next]; once a card is there the app is told as at a start,
        /// and builds its profile.
        fn look_for_card(&mut self, now: i64) {
            if self.mixer.ctl >= 0 || now < self.next_card_look {
                return;
            }
            self.next_card_look = crate::protocol::card_look_next(now, self.started);
            let (fd, card) = try_open_card(self.card_given);
            if fd < 0 {
                return;
            }
            self.mixer.ctl = fd;
            self.mixer.card = card;
            crate::logi!(
                "sound card {} is there now ({} s after start)",
                card,
                now - self.started
            );
            self.boxm.announce();
        }

        /// Handle one poll's events; Some(exit code) ends the loop.
        fn dispatch(&mut self, fds: &PollSet, nk: usize) -> Option<i32> {
            if fds[1].revents & GONE != 0 {
                crate::loge!("sound card gone: restarting");
                // The call's audio threads read the mixer (a stepped route's looks): they end before it closes
                crate::audio::call_end();
                unsafe { libc::close(self.mixer.ctl) };
                self.mixer.ctl = -1;
                return Some(3);
            }
            for k in 0..nk {
                if fds[FIXED_FDS + k].revents & GONE != 0 {
                    self.boxm.key_drop(k);
                }
            }
            if fds[5].revents & libc::POLLIN != 0 {
                self.mixer.on_step(); // first: the capture thread waits for this answer
            }
            if fds[1].revents & libc::POLLIN != 0 {
                self.mixer.drain_ctl_events();
            }
            if fds[3].revents & libc::POLLIN != 0 {
                self.boxm.uevent(self.uev);
            }
            self.key_events(fds, nk);
            if fds[0].revents & libc::POLLIN != 0 {
                self.accept();
            }
            self.serve(0, &fds[2]);
            self.serve(1, &fds[4]);
            None
        }

        fn key_events(&mut self, fds: &PollSet, nk: usize) {
            for k in 0..nk {
                let kfd = self.boxm.key_fd(k);
                let slot = &fds[FIXED_FDS + k];
                if slot.revents & libc::POLLIN != 0 && kfd >= 0 && kfd == slot.fd {
                    self.boxm.key_event(kfd);
                }
            }
        }

        /// A new client takes the owner slot (the app's uid, or anyone when no uid was given)
        /// or the tool slot, replacing the one there.
        fn accept(&mut self) {
            let c = unsafe {
                libc::accept4(
                    self.ls,
                    std::ptr::null_mut(),
                    std::ptr::null_mut(),
                    libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK,
                )
            };
            if c < 0 {
                return;
            }
            let Some(uid) = peer_uid(c, self.allowed) else {
                unsafe { libc::close(c) };
                return;
            };
            let owner = self.allowed == u32::MAX || uid == self.allowed;
            let conn = &mut self.conns[if owner { 0 } else { 1 }];
            if conn.fd >= 0 {
                conn.reply("ERR replaced by a new client".into());
                conn.close();
            }
            conn.fd = c;
        }

        /// Flush and read connection `k`; a gone owner mid-call restores the call's controls.
        fn serve(&mut self, k: usize, pf: &libc::pollfd) {
            let c = &mut self.conns[k];
            if c.fd < 0 || pf.fd != c.fd {
                return;
            }
            if pf.revents & libc::POLLOUT != 0 {
                c.flush();
            }
            if pf.revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR) == 0 {
                return;
            }
            if c.read(&mut self.mixer, &mut self.boxm) {
                return;
            }
            crate::logi!("{} gone", if c.owner { "client" } else { "tool client" });
            if c.owner && (self.mixer.call || self.mixer.quiet) {
                self.mixer.restore_all("client disconnected mid-call");
            }
            c.close();
        }

        /// Restore every held control and stop; SIGUSR1 (an update restart) keeps the silence
        /// controls and the charge limit held and exits with EXIT_UPDATE.
        fn shutdown(mut self, exit_code: i32) -> i32 {
            self.mixer.restore_all("exit");
            let keep = KEEP_SILENCE.load(Ordering::Relaxed);
            if keep {
                crate::logi!(
                    "restart for an update: silence controls ({}) and charge limit left held",
                    self.mixer.perm.len()
                );
            } else {
                self.boxm.charge_shutdown();
                self.mixer.restore_perm();
            }
            crate::audio::shutdown();
            self.mixer.crumb.clear();
            crate::logi!("hermessimd stopped");
            if keep && exit_code == 0 {
                EXIT_UPDATE
            } else {
                exit_code
            }
        }
    }

    /// Mixer and box state from the parsed arguments, with the crash check and the call
    /// originals restore done before any client connects.
    fn start(a: &Args, ctl: libc::c_int, card: i32) -> (Mixer, BoxState) {
        let mut mixer = Mixer::new(card, ctl);
        mixer.profile.loopback = a.loopback;
        let mut boxm = BoxState::new();
        boxm.charge_init();
        // One safe flag, as in the C daemon: --safe and a crash during a mixer write both stop every write.
        mixer.crumb.safe = a.safe;
        mixer.crumb.start();
        mixer.safe = mixer.crumb.safe;
        mixer.clear_device_mutes();
        if !mixer.safe {
            mixer.call_orig_restore();
        }
        crate::audio::init(uid_text(a.allowed));
        boxm.keys_open();
        boxm.sleep_key_init();
        (mixer, boxm)
    }

    pub fn run() -> i32 {
        let a = match parse_args() {
            Ok(a) => a,
            Err(rc) => return rc,
        };
        let (ctl, card) = open_card(a.card);
        let ls = match crate::platform::bind_abstract(SOCK_NAME, libc::SOCK_STREAM, 2) {
            Ok(fd) => fd,
            Err(e) => {
                crate::loge!(
                    "socket @{}: {}",
                    String::from_utf8_lossy(SOCK_NAME),
                    crate::platform::err_text(&e)
                );
                return 1;
            }
        };
        let waitmask = unsafe { install_signals() };
        let (mixer, mut boxm) = start(&a, ctl, card);
        let uev = BoxState::uevent_open();
        boxm.announce();
        boxm.log_capture();
        crate::logi!(
            "hermessimd {} up: card {}, socket @{}, allowed uid {}",
            VERSION,
            card,
            String::from_utf8_lossy(SOCK_NAME),
            uid_text(a.allowed)
        );
        let mut d = Daemon {
            ls,
            uev,
            allowed: a.allowed,
            mixer,
            boxm,
            conns: [Conn::new(true), Conn::new(false)],
            heartbeat: crate::platform::now_sec() + 60,
            card_given: a.card,
            started: crate::platform::now_sec(),
            next_card_look: crate::platform::now_sec(),
        };
        let exit_code = main_loop(&mut d, &waitmask);
        d.shutdown(exit_code)
    }

    /// Poll until a stop signal, a poll error or a lost sound card; returns the exit code.
    fn main_loop(d: &mut Daemon, waitmask: &libc::sigset_t) -> i32 {
        while !STOP.load(Ordering::Relaxed) {
            let (mut fds, nk) = d.poll_set();
            let wait_ms = d.housekeeping();
            let to = libc::timespec {
                tv_sec: (wait_ms / 1000) as libc::time_t,
                tv_nsec: ((wait_ms % 1000) * 1_000_000) as libc::c_long,
            };
            let pr = unsafe {
                libc::ppoll(
                    fds.as_mut_ptr(),
                    (FIXED_FDS + nk) as libc::nfds_t,
                    &to,
                    waitmask,
                )
            };
            if pr < 0 && std::io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
                crate::loge!("poll: {}", crate::platform::errstr());
                break;
            }
            // Before the `continue` below: a poll that timed out is the very tick it is for
            if d.mixer.following() {
                d.mixer.follow_session();
            }
            d.mixer.watch_tick(now_ms());
            if pr <= 0 {
                continue;
            }
            if let Some(code) = d.dispatch(&fds, nk) {
                return code;
            }
        }
        0
    }

    unsafe fn install_signals() -> libc::sigset_t {
        let mut block: libc::sigset_t = std::mem::zeroed();
        libc::sigemptyset(&mut block);
        for sig in [libc::SIGTERM, libc::SIGINT, libc::SIGUSR1, libc::SIGCHLD] {
            libc::sigaddset(&mut block, sig);
        }
        let mut wait: libc::sigset_t = std::mem::zeroed();
        libc::sigprocmask(libc::SIG_BLOCK, &block, &mut wait);
        for sig in [libc::SIGTERM, libc::SIGINT, libc::SIGUSR1, libc::SIGCHLD] {
            libc::sigdelset(&mut wait, sig);
        }
        let mut sa: libc::sigaction = std::mem::zeroed();
        sa.sa_sigaction = on_signal as *const () as libc::sighandler_t;
        libc::sigemptyset(&mut sa.sa_mask);
        libc::sigaction(libc::SIGTERM, &sa, std::ptr::null_mut());
        libc::sigaction(libc::SIGINT, &sa, std::ptr::null_mut());
        libc::sigaction(libc::SIGUSR1, &sa, std::ptr::null_mut());
        let mut sc: libc::sigaction = std::mem::zeroed();
        sc.sa_sigaction = on_child as *const () as libc::sighandler_t;
        libc::sigemptyset(&mut sc.sa_mask);
        libc::sigaction(libc::SIGCHLD, &sc, std::ptr::null_mut());
        libc::signal(libc::SIGPIPE, libc::SIG_IGN);
        wait
    }
}

#[cfg(target_os = "android")]
fn run() -> i32 {
    daemon::run()
}
