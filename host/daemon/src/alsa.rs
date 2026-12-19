// Kernel ALSA control/PCM ABI used by the daemon. GPL-3.0-or-later.
//
// The layouts below were checked against the NDK's sound/asound.h with clang's record layout
// dump for both aarch64 and armv7 (see the const size assertions at the bottom).
#![cfg(target_os = "android")]

use std::mem::size_of;
use std::os::unix::io::RawFd;

use libc::{c_int, c_long, c_ulong};

pub const ELEM_ID_NAME_MAXLEN: usize = 44;
pub const ELEM_IFACE_MIXER: u32 = 2;
pub const ELEM_TYPE_BOOLEAN: u32 = 1;
pub const ELEM_TYPE_INTEGER: u32 = 2;
pub const ELEM_TYPE_ENUMERATED: u32 = 3;
pub const ELEM_TYPE_INTEGER64: u32 = 6;

/// SNDRV_CTL_ELEM_ACCESS_TLV_READ (1 << 4): the control carries a dB scale.
pub const ELEM_ACCESS_TLV_READ: u32 = 1 << 4;

pub const EVENT_ELEM: i32 = 0;
pub const EVENT_MASK_VALUE: u32 = 1 << 0;
pub const EVENT_MASK_REMOVE: u32 = u32::MAX;

pub const PCM_PARAM_ACCESS: usize = 0;
pub const PCM_PARAM_SUBFORMAT: usize = 2;
pub const PCM_PARAM_FIRST_MASK: usize = PCM_PARAM_ACCESS;
pub const PCM_PARAM_LAST_MASK: usize = PCM_PARAM_SUBFORMAT;
pub const PCM_PARAM_SAMPLE_BITS: usize = 8;
pub const PCM_PARAM_CHANNELS: usize = 10;
pub const PCM_PARAM_RATE: usize = 11;
pub const PCM_PARAM_TICK_TIME: usize = 19;
pub const PCM_PARAM_FIRST_INTERVAL: usize = PCM_PARAM_SAMPLE_BITS;
pub const PCM_PARAM_LAST_INTERVAL: usize = PCM_PARAM_TICK_TIME;

#[repr(C)]
#[derive(Copy, Clone)]
pub struct ElemId {
    pub numid: u32,
    pub iface: u32,
    pub device: u32,
    pub subdevice: u32,
    pub name: [u8; ELEM_ID_NAME_MAXLEN],
    pub index: u32,
}

impl ElemId {
    pub fn zeroed() -> Self {
        unsafe { std::mem::zeroed() }
    }
}

#[repr(C)]
pub struct ElemList {
    pub offset: u32,
    pub space: u32,
    pub used: u32,
    pub count: u32,
    pub pids: *mut ElemId,
    pub reserved: [u8; 50],
}

#[repr(C)]
#[derive(Copy, Clone)]
pub struct IntInfo {
    pub min: c_long,
    pub max: c_long,
    pub step: c_long,
}
#[repr(C)]
#[derive(Copy, Clone)]
pub struct Int64Info {
    pub min: i64,
    pub max: i64,
    pub step: i64,
}
#[repr(C)]
#[derive(Copy, Clone)]
pub struct EnumInfo {
    pub items: u32,
    pub item: u32,
    pub name: [u8; 64],
    pub names_ptr: u64,
    pub names_length: u32,
}
#[repr(C)]
#[derive(Copy, Clone)]
pub union ElemInfoValue {
    pub integer: IntInfo,
    pub integer64: Int64Info,
    pub enumerated: EnumInfo,
    pub reserved: [u8; 128],
}

#[repr(C)]
#[derive(Copy, Clone)]
pub struct ElemInfo {
    pub id: ElemId,
    pub type_: u32,
    pub access: u32,
    pub count: u32,
    pub owner: i32,
    pub value: ElemInfoValue,
    pub reserved: [u8; 64],
}

#[repr(C)]
#[derive(Copy, Clone)]
pub union ElemValueUnion {
    pub integer: [c_long; 128],
    pub integer64: [i64; 64],
    pub enumerated: [u32; 128],
    pub bytes: [u8; 512],
}

#[repr(C)]
#[derive(Copy, Clone)]
pub struct ElemValue {
    pub id: ElemId,
    pub indirect: u32,
    pub _pad: u32,
    pub value: ElemValueUnion,
    pub reserved: [u8; 128],
}

#[repr(C)]
#[derive(Copy, Clone)]
pub struct ElemEventElem {
    pub mask: u32,
    pub id: ElemId,
}
#[repr(C)]
#[derive(Copy, Clone)]
pub union ElemEventData {
    pub elem: ElemEventElem,
    pub data8: [u8; 60],
}
#[repr(C)]
#[derive(Copy, Clone)]
pub struct ElemEvent {
    pub type_: i32,
    pub data: ElemEventData,
}

#[repr(C)]
#[derive(Copy, Clone)]
pub struct SndMask {
    pub bits: [u32; 8],
}
#[repr(C)]
#[derive(Copy, Clone)]
pub struct SndInterval {
    pub min: u32,
    pub max: u32,
    /// openmin:1 openmax:1 integer:1 empty:1
    pub flags: u32,
}
#[repr(C)]
#[derive(Copy, Clone)]
pub struct PcmHwParams {
    pub flags: u32,
    pub masks: [SndMask; PCM_PARAM_LAST_MASK - PCM_PARAM_FIRST_MASK + 1],
    pub mres: [SndMask; 5],
    pub intervals: [SndInterval; PCM_PARAM_LAST_INTERVAL - PCM_PARAM_FIRST_INTERVAL + 1],
    pub ires: [SndInterval; 9],
    pub rmask: u32,
    pub cmask: u32,
    pub info: u32,
    pub msbits: u32,
    pub rate_num: u32,
    pub rate_den: u32,
    pub fifo_size: c_ulong,
    pub reserved: [u8; 64],
}

impl PcmHwParams {
    pub fn full() -> Self {
        let mut p: Self = unsafe { std::mem::zeroed() };
        for m in p.masks.iter_mut() {
            m.bits = [u32::MAX; 8];
        }
        for i in p.intervals.iter_mut() {
            i.min = 0;
            i.max = u32::MAX;
            i.flags = 0;
        }
        p.rmask = u32::MAX;
        p
    }
}

const IOC_NRBITS: u32 = 8;
const IOC_TYPEBITS: u32 = 8;
const IOC_SIZEBITS: u32 = 14;
const IOC_NRSHIFT: u32 = 0;
const IOC_TYPESHIFT: u32 = IOC_NRSHIFT + IOC_NRBITS;
const IOC_SIZESHIFT: u32 = IOC_TYPESHIFT + IOC_TYPEBITS;
const IOC_DIRSHIFT: u32 = IOC_SIZESHIFT + IOC_SIZEBITS;
const IOC_WRITE: u32 = 1;
const IOC_READ: u32 = 2;

pub const fn ioc(dir: u32, ty: u32, nr: u32, size: usize) -> c_ulong {
    ((dir << IOC_DIRSHIFT) | ((size as u32) << IOC_SIZESHIFT) | (ty << IOC_TYPESHIFT) | nr)
        as c_ulong
}

pub const CTL_ELEM_LIST: c_ulong = ioc(
    IOC_READ | IOC_WRITE,
    b'U' as u32,
    0x10,
    size_of::<ElemList>(),
);
pub const CTL_ELEM_INFO: c_ulong = ioc(
    IOC_READ | IOC_WRITE,
    b'U' as u32,
    0x11,
    size_of::<ElemInfo>(),
);
pub const CTL_ELEM_READ: c_ulong = ioc(
    IOC_READ | IOC_WRITE,
    b'U' as u32,
    0x12,
    size_of::<ElemValue>(),
);
pub const CTL_ELEM_WRITE: c_ulong = ioc(
    IOC_READ | IOC_WRITE,
    b'U' as u32,
    0x13,
    size_of::<ElemValue>(),
);
pub const CTL_SUBSCRIBE_EVENTS: c_ulong =
    ioc(IOC_READ | IOC_WRITE, b'U' as u32, 0x16, size_of::<i32>());
pub const PCM_HW_REFINE: c_ulong = ioc(
    IOC_READ | IOC_WRITE,
    b'A' as u32,
    0x10,
    size_of::<PcmHwParams>(),
);

/// `struct snd_pcm_info` of the kernel's sound/asound.h.
#[repr(C)]
pub struct PcmInfo {
    pub device: u32,
    pub subdevice: u32,
    pub stream: i32,
    pub card: i32,
    pub id: [u8; 64],
    pub name: [u8; 80],
    pub subname: [u8; 32],
    pub dev_class: i32,
    pub dev_subclass: i32,
    pub subdevices_count: u32,
    pub subdevices_avail: u32,
    pub sync: [u8; 16],
    pub reserved: [u8; 64],
}

const PCM_STREAM_PLAYBACK: i32 = 0;
pub const CTL_PCM_INFO: c_ulong = ioc(
    IOC_READ | IOC_WRITE,
    b'U' as u32,
    0x31,
    size_of::<PcmInfo>(),
);

// Measured against the NDK's sound/asound.h on both Android targets (_Static_assert on the struct's
// size and its fields' offsets, and on SNDRV_CTL_IOCTL_PCM_INFO's value). A wrong layout makes the
// ioctl fail with ENOTTY, which reads as "cannot tell" and so never shows up as an error.
const _: () = assert!(size_of::<PcmInfo>() == 288);
const _: () = assert!(std::mem::offset_of!(PcmInfo, stream) == 8);
const _: () = assert!(std::mem::offset_of!(PcmInfo, subdevices_count) == 200);
const _: () = assert!(std::mem::offset_of!(PcmInfo, subdevices_avail) == 204);
const _: () = assert!(CTL_PCM_INFO == 0xc120_5531);

/// Is this PCM device's playback side held open by someone: `Some(true)` / `Some(false)`, `None`
/// when it cannot be told (no sound card, no such device, no subdevices). Read-only: the count
/// `aplay -l` shows as subdevices in use.
pub fn pcm_held(ctl: RawFd, device: i32) -> Option<bool> {
    if ctl < 0 || device < 0 {
        return None;
    }
    let mut info: PcmInfo = unsafe { std::mem::zeroed() };
    info.device = device as u32;
    info.stream = PCM_STREAM_PLAYBACK;
    if ioctl_ptr(ctl, CTL_PCM_INFO, &mut info) != 0 || info.subdevices_count == 0 {
        return None;
    }
    Some(info.subdevices_avail < info.subdevices_count)
}

/// `struct snd_pcm_status` of the kernel's sound/asound.h.
#[repr(C)]
pub struct PcmStatus {
    pub state: c_int,
    pub trigger_tstamp: libc::timespec,
    pub tstamp: libc::timespec,
    pub appl_ptr: libc::c_ulong,
    pub hw_ptr: libc::c_ulong,
    pub delay: libc::c_long,
    pub avail: libc::c_ulong,
    pub avail_max: libc::c_ulong,
    pub overrange: libc::c_ulong,
    pub suspended_state: c_int,
    pub audio_tstamp_data: u32,
    pub audio_tstamp: libc::timespec,
    pub driver_tstamp: libc::timespec,
    pub audio_tstamp_accuracy: u32,
    pub reserved: [u8; 52 - 2 * size_of::<libc::timespec>()],
}

pub const PCM_STATUS: c_ulong = ioc(IOC_READ, b'A' as u32, 0x20, size_of::<PcmStatus>());
const PCM_STATE_PREPARED: c_int = 2;
const PCM_STATE_RUNNING: c_int = 3;
const PCM_STATE_PAUSED: c_int = 6;

// Measured against the NDK's sound/asound.h on both Android targets (_Static_assert on sizeof, the offset of
// trigger_tstamp and SNDRV_PCM_IOCTL_STATUS). A wrong size changes the ioctl's number: ENOTTY, which reads as "cannot
// be asked" and so never shows up as an error.
const _: () = {
    if size_of::<usize>() == 8 {
        assert!(size_of::<PcmStatus>() == 152);
        assert!(std::mem::offset_of!(PcmStatus, trigger_tstamp) == 8);
        assert!(PCM_STATUS == 0x8098_4120);
    } else {
        assert!(size_of::<PcmStatus>() == 108);
        assert!(std::mem::offset_of!(PcmStatus, trigger_tstamp) == 4);
        assert!(PCM_STATUS == 0x806c_4120);
    }
};

/// A PCM's playback side that someone else has open, asked through itself: ALSA lets a second opener join an open
/// stream (O_APPEND: no driver call is made for it, at the open or at the close) and ask for its status. Whether it is
/// set up (prepared, running, xrun, draining or paused) and, while it runs, the time of its start in ns (else 0);
/// `Some((false, 0))` when nobody has it open (EBADFD), None when it can't be asked this way.
pub fn pcm_attach(card: i32, device: i32) -> Option<(bool, i64)> {
    let path = std::ffi::CString::new(format!("/dev/snd/pcmC{}D{}p", card, device)).ok()?;
    let fd = unsafe {
        libc::open(
            path.as_ptr(),
            libc::O_RDWR | libc::O_APPEND | libc::O_NONBLOCK | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        let errno = std::io::Error::last_os_error().raw_os_error();
        return (errno == Some(libc::EBADFD)).then_some((false, 0));
    }
    let mut st: PcmStatus = unsafe { std::mem::zeroed() };
    let r = ioctl_ptr(fd, PCM_STATUS, &mut st);
    unsafe { libc::close(fd) };
    if r < 0 {
        return None;
    }
    let started = if st.state == PCM_STATE_RUNNING {
        st.trigger_tstamp.tv_sec as i64 * 1_000_000_000 + st.trigger_tstamp.tv_nsec as i64
    } else {
        0
    };
    Some((
        (PCM_STATE_PREPARED..=PCM_STATE_PAUSED).contains(&st.state),
        started,
    ))
}

pub const fn eviocgname(len: usize) -> c_ulong {
    ioc(IOC_READ, b'E' as u32, 0x06, len)
}
pub const fn eviocgbit(ev: u32, len: usize) -> c_ulong {
    ioc(IOC_READ, b'E' as u32, 0x20 + ev, len)
}
pub const EVIOCGRAB: c_ulong = ioc(IOC_WRITE, b'E' as u32, 0x90, size_of::<i32>());
// linux/uinput.h: a virtual input device (boxmode.rs, the sleep key)
pub const UI_DEV_CREATE: c_ulong = ioc(0, b'U' as u32, 1, 0);
pub const UI_SET_EVBIT: c_ulong = ioc(IOC_WRITE, b'U' as u32, 100, size_of::<i32>());
pub const UI_SET_KEYBIT: c_ulong = ioc(IOC_WRITE, b'U' as u32, 101, size_of::<i32>());

pub fn ioctl_ptr<T>(fd: RawFd, request: c_ulong, value: &mut T) -> i32 {
    unsafe { libc::ioctl(fd, request as libc::c_int, value as *mut T) }
}

pub fn open_ctl(path: &str) -> Option<RawFd> {
    let c = std::ffi::CString::new(path).ok()?;
    let fd = unsafe {
        libc::open(
            c.as_ptr(),
            libc::O_RDWR | libc::O_NONBLOCK | libc::O_CLOEXEC,
        )
    };
    (fd >= 0).then_some(fd)
}

/// SNDRV_CTL_IOCTL_ELEM_INFO by control name.
pub fn ctl_info(fd: RawFd, name: &[u8]) -> Option<ElemInfo> {
    if fd < 0 || name.is_empty() {
        return None;
    }
    let mut info: ElemInfo = unsafe { std::mem::zeroed() };
    info.id.iface = ELEM_IFACE_MIXER;
    info.id.name = crate::platform::name_bytes(name);
    (ioctl_ptr(fd, CTL_ELEM_INFO, &mut info) == 0).then_some(info)
}

pub fn ctl_info_numid(fd: RawFd, numid: u32) -> Option<ElemInfo> {
    let mut info: ElemInfo = unsafe { std::mem::zeroed() };
    info.id.numid = numid;
    (ioctl_ptr(fd, CTL_ELEM_INFO, &mut info) == 0).then_some(info)
}

pub fn ctl_read(fd: RawFd, numid: u32) -> Option<ElemValue> {
    let mut v: ElemValue = unsafe { std::mem::zeroed() };
    v.id.numid = numid;
    (ioctl_ptr(fd, CTL_ELEM_READ, &mut v) == 0).then_some(v)
}

pub fn ctl_write(fd: RawFd, value: &mut ElemValue) -> bool {
    ioctl_ptr(fd, CTL_ELEM_WRITE, value) == 0
}

pub fn subscribe_events(fd: RawFd) -> bool {
    let mut on: i32 = 1;
    ioctl_ptr(fd, CTL_SUBSCRIBE_EVENTS, &mut on) == 0
}

pub fn elem_integer(v: &ElemValue, i: usize) -> c_long {
    unsafe { v.value.integer[i] }
}
pub fn elem_enum(v: &ElemValue, i: usize) -> u32 {
    unsafe { v.value.enumerated[i] }
}
pub fn set_elem_integer(v: &mut ElemValue, i: usize, value: c_long) {
    unsafe { v.value.integer[i] = value };
}
pub fn set_elem_enum(v: &mut ElemValue, i: usize, value: u32) {
    unsafe { v.value.enumerated[i] = value };
}

/// c_long is 64-bit on arm64 and 32-bit on armv7; one generic widening compiles on both without a cast.
fn widen<T: Into<i64>>(v: T) -> i64 {
    v.into()
}

pub fn info_integer(info: &ElemInfo) -> (i64, i64) {
    unsafe { (widen(info.value.integer.min), widen(info.value.integer.max)) }
}
pub fn info_enum_items(info: &ElemInfo) -> u32 {
    unsafe { info.value.enumerated.items }
}

/// The C daemon's value_ok: only boolean, integer and enum controls are written; n <= count;
/// integers inside [min,max] unless max <= min; enum items < items.
pub fn value_ok(name: &[u8], info: &ElemInfo, values: &[i64], n: usize) -> bool {
    let name = crate::protocol::shown(name);
    if n < 1 || n as u32 > info.count {
        crate::loge!(
            "'{}': {} value(s) for a {}-value control: not written",
            name,
            n,
            info.count
        );
        return false;
    }
    for &v in values.iter().take(n) {
        let Some(ok) = value_fits(info, v) else {
            crate::loge!("'{}': control type {} is never written", name, info.type_);
            return false;
        };
        if !ok {
            crate::loge!(
                "'{}': value {} is outside the control's range: not written",
                name,
                v
            );
            return false;
        }
    }
    true
}

/// Whether `v` is inside the control's range; None for a type the daemon never writes. An integer
/// control with max <= min takes any value.
fn value_fits(info: &ElemInfo, v: i64) -> Option<bool> {
    match info.type_ {
        ELEM_TYPE_BOOLEAN => Some(v == 0 || v == 1),
        ELEM_TYPE_INTEGER => {
            let (min, max) = info_integer(info);
            Some(max <= min || (v >= min && v <= max))
        }
        ELEM_TYPE_ENUMERATED => Some(v >= 0 && v < info_enum_items(info) as i64),
        _ => None,
    }
}

/// Enum item names joined with '|', cut at a whole item. The C daemon reads one ELEM_INFO per
/// index (the names are not all present in the first reply on old kernels).
pub fn enum_items(fd: RawFd, info: &ElemInfo, max_len: usize) -> Vec<u8> {
    if max_len == 0 {
        return Vec::new();
    }
    let mut named = Vec::new();
    for k in 0..info_enum_items(info).min(64) {
        let mut e = *info;
        e.value.enumerated.item = k;
        if ioctl_ptr(fd, CTL_ELEM_INFO, &mut e) != 0 {
            continue;
        }
        named.push((
            k,
            crate::platform::kernel_name(unsafe { &e.value.enumerated.name }),
        ));
    }
    crate::protocol::enum_join(&named, max_len)
}

/// The PCM accepts these parameters right now (HW_REFINE on the device node). Returns the refined
/// rate/channels, or None when the node is busy/absent.
pub fn pcm_negotiate(
    card: i32,
    device: i32,
    playback: bool,
    want_rate: i32,
    want_ch: i32,
) -> Option<(i32, i32)> {
    let p = pcm_refine(card, device, playback)?;
    let dir = if playback { "out" } else { "in" };
    let ri = &p.intervals[PCM_PARAM_RATE - PCM_PARAM_FIRST_INTERVAL];
    let rate = match crate::protocol::accepted_rate(want_rate, ri.min, ri.max) {
        Some(best) if best != want_rate => {
            crate::logw!(
                "pcm {} {}: profile rate {} not accepted now ({}..{} Hz): using {}",
                device,
                dir,
                want_rate,
                ri.min,
                ri.max,
                best
            );
            best
        }
        _ => want_rate,
    };
    let ci = &p.intervals[PCM_PARAM_CHANNELS - PCM_PARAM_FIRST_INTERVAL];
    let ch = crate::protocol::accepted_channels(want_ch, ci.min, ci.max);
    if ch != want_ch {
        crate::logw!(
            "pcm {} {}: {} channel(s) not accepted: using {}",
            device,
            dir,
            want_ch,
            ch
        );
    }
    // The log names the PCM's own count; at most stereo is played.
    Some((rate, ch.min(2)))
}

/// HW_REFINE on the PCM device node: the parameter space it accepts right now, or None when the
/// node is busy or absent.
fn pcm_refine(card: i32, device: i32, playback: bool) -> Option<PcmHwParams> {
    let path = format!(
        "/dev/snd/pcmC{}D{}{}",
        card,
        device,
        if playback { 'p' } else { 'c' }
    );
    let c = std::ffi::CString::new(path).ok()?;
    let fd = unsafe {
        libc::open(
            c.as_ptr(),
            libc::O_RDWR | libc::O_NONBLOCK | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        return None;
    }
    let mut p = PcmHwParams::full();
    let ok = ioctl_ptr(fd, PCM_HW_REFINE, &mut p) == 0;
    unsafe { libc::close(fd) };
    ok.then_some(p)
}

const _: () = {
    assert!(size_of::<ElemId>() == 64);
    assert!(size_of::<ElemInfo>() == 272);
    assert!(size_of::<ElemEvent>() == 72);
    assert!(size_of::<SndMask>() == 32);
    assert!(size_of::<SndInterval>() == 12);
    if size_of::<usize>() == 8 {
        assert!(size_of::<ElemList>() == 80);
        assert!(size_of::<ElemValue>() == 1224);
        assert!(size_of::<PcmHwParams>() == 608);
    } else {
        assert!(size_of::<ElemList>() == 72);
        assert!(size_of::<ElemValue>() == 712);
        assert!(size_of::<PcmHwParams>() == 604);
    }
};
