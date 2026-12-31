//! The H.264 encoder (Tahap 4c): the computer's own, through Media
//! Foundation, lent to MediaCodec while an app encodes (a video call's
//! outgoing picture). Hardware first (Quick Sync and friends, which are
//! asynchronous transforms), the Microsoft software encoder after that.
//! It runs on its own thread: the core hands NV12 frames over and polls
//! for pictures, and never waits on the computer. Nothing is logged but
//! which encoder was chosen, when it starts and stops.
//! Media Foundation is loaded with the first probe and costs nothing before.
//! GUIDs and vtable places are as the Windows headers have them.
use super::api::*;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicI64, AtomicU32, Ordering::SeqCst};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::Duration;

#[repr(C)]
#[derive(Clone, Copy, PartialEq)]
struct Guid { a: u32, b: u16, c: u16, d: [u8; 8] }
const fn guid(a: u32, b: u16, c: u16, d: [u8; 8]) -> Guid { Guid { a, b, c, d } }
// mfapi.h / mftransform.h / codecapi.h, as Windows has them
const CATEGORY: Guid = guid(0xf79eac7d, 0xe545, 0x4387, [0xbd, 0xee, 0xd6, 0x47, 0xd7, 0xbd, 0xe4, 0x2a]); // MFT_CATEGORY_VIDEO_ENCODER
const MT_MAJOR: Guid = guid(0x48eba18e, 0xf8c9, 0x4687, [0xbf, 0x11, 0x0a, 0x74, 0xc9, 0xf9, 0x6a, 0x8f]);
const MT_SUBTYPE: Guid = guid(0xf7e34c9a, 0x42e8, 0x4714, [0xb7, 0x4b, 0xcb, 0x29, 0xd7, 0x2c, 0x35, 0xe5]);
const MT_FRAME_SIZE: Guid = guid(0x1652c33d, 0xd6b2, 0x4012, [0xb8, 0x34, 0x72, 0x03, 0x08, 0x49, 0xa3, 0x7d]);
const MT_FRAME_RATE: Guid = guid(0xc459a2e8, 0x3d2c, 0x4e44, [0xb1, 0x32, 0xfe, 0xe5, 0x15, 0x6c, 0x7b, 0xb0]);
const MT_ASPECT: Guid = guid(0xc6376a1e, 0x8d0a, 0x4027, [0xbe, 0x45, 0x6d, 0x9a, 0x0a, 0xd3, 0x9b, 0xb6]);
const MT_INTERLACE: Guid = guid(0xe2724bb8, 0xe676, 0x4806, [0xb4, 0xb2, 0xa8, 0xd6, 0xef, 0xb4, 0x4c, 0xcd]);
const MT_BITRATE: Guid = guid(0x20332624, 0xfb0d, 0x4d9e, [0xbd, 0x0d, 0xcb, 0xf6, 0x78, 0x6c, 0x10, 0x2e]);
const MT_STRIDE: Guid = guid(0x644b4e48, 0x1e02, 0x4516, [0xb0, 0xeb, 0xc0, 0x1c, 0xa9, 0xd4, 0x9a, 0xc6]);
const MT_PROFILE: Guid = guid(0xad76a80b, 0x2d5c, 0x4e0b, [0xb3, 0x75, 0x64, 0xe5, 0x20, 0x13, 0x70, 0x36]);
const MT_SEQ_HEADER: Guid = guid(0x3c036de7, 0x3ad0, 0x4c9e, [0x92, 0x16, 0xee, 0x6d, 0x6a, 0xc2, 0x1c, 0xb3]);
const MEDIA_VIDEO: Guid = guid(0x73646976, 0x0000, 0x0010, [0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71]);
const FMT_NV12: Guid = guid(0x3231564e, 0x0000, 0x0010, [0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71]);
const FMT_H264: Guid = guid(0x34363248, 0x0000, 0x0010, [0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71]);
const TRANSFORM_ASYNC: Guid = guid(0xf81a699a, 0x649a, 0x497d, [0x8c, 0x73, 0x29, 0xf8, 0xfe, 0xd6, 0xad, 0x7a]);
const TRANSFORM_ASYNC_UNLOCK: Guid = guid(0xe5666d6b, 0x3422, 0x4eb6, [0xa4, 0x21, 0xda, 0x7d, 0xb1, 0xf8, 0xe2, 0x07]);
const FRIENDLY_NAME: Guid = guid(0x314ffbae, 0x5b41, 0x4c95, [0x9c, 0x19, 0x4e, 0x7d, 0x58, 0x6f, 0xac, 0xe3]);
const CLEAN_POINT: Guid = guid(0x9cdf01d8, 0xa0f0, 0x43ba, [0xb0, 0x77, 0xea, 0xa0, 0x6c, 0xbd, 0x72, 0x8a]);
const IID_TRANSFORM: Guid = guid(0xbf94c121, 0x5b05, 0x4e6f, [0x80, 0x00, 0xba, 0x59, 0x89, 0x61, 0x41, 0x4d]);
const IID_EVENT_GENERATOR: Guid = guid(0x2cd0bd52, 0xbcd5, 0x4b89, [0xb6, 0x2c, 0xea, 0xdc, 0x0c, 0x03, 0x1e, 0x7d]);
const IID_CODEC_API: Guid = guid(0x901db4c7, 0x31ce, 0x41a2, [0x85, 0xdc, 0x8f, 0xa0, 0xbf, 0x41, 0xb8, 0xda]);
// codecapi.h properties
const API_RATE_MODE: Guid = guid(0x1c0608e9, 0x370c, 0x4710, [0x8a, 0x58, 0xcb, 0x61, 0x81, 0xc4, 0x24, 0x23]);
const API_MEAN_BITRATE: Guid = guid(0xf7222374, 0x2144, 0x4815, [0xb5, 0x50, 0xa3, 0x7f, 0x8e, 0x12, 0xee, 0x52]);
const API_MAX_BITRATE: Guid = guid(0x9651eae4, 0x39b9, 0x4ebf, [0x85, 0xef, 0xd7, 0xf4, 0x44, 0xec, 0x74, 0x65]);
const API_LOW_LATENCY: Guid = guid(0x9c27891a, 0xed7a, 0x40e1, [0x88, 0xe8, 0xb2, 0x27, 0x27, 0xa0, 0x24, 0xee]);
const API_COMMON_LOW_LATENCY: Guid = guid(0x9d3ecd55, 0x89e8, 0x490a, [0x97, 0x0a, 0x0c, 0x95, 0x48, 0xd5, 0xa5, 0x6e]);
const API_GOP_SIZE: Guid = guid(0x95f31b26, 0x95a4, 0x41aa, [0x93, 0x03, 0x24, 0x6a, 0x7f, 0xc6, 0xee, 0xf1]);
const API_MAX_KEYFRAME_DISTANCE: Guid = guid(0x2987123a, 0xba93, 0x4704, [0xb4, 0x89, 0xec, 0x1e, 0x5f, 0x25, 0x29, 0x2c]);
const API_B_PICTURE_COUNT: Guid = guid(0x8d390aac, 0xdc5c, 0x4200, [0xb5, 0x7f, 0x81, 0x4d, 0x04, 0xba, 0xba, 0xb2]);
const API_CABAC: Guid = guid(0xee6cad62, 0xd305, 0x4248, [0xa5, 0x0e, 0xe1, 0xb2, 0x55, 0xf7, 0xca, 0xf8]);
const API_FORCE_KEY_FRAME: Guid = guid(0x398c1b98, 0x8353, 0x475a, [0x9e, 0xf2, 0x8f, 0x26, 0x5d, 0x26, 0x03, 0x45]);

const NEED_MORE_INPUT: i32 = 0xc00d6d72u32 as i32;
const NOT_ACCEPTING: i32 = 0xc00d36b5u32 as i32;
const STREAM_CHANGE: i32 = 0xc00d6d61u32 as i32;

type Com = *mut *const usize; // an interface: first its vtable
unsafe fn call(o: Com, i: usize) -> usize { *(*o).add(i) }
unsafe fn release(o: Com) {
    if !o.is_null() {
        let f: unsafe extern "system" fn(Com) -> u32 = std::mem::transmute(call(o, 2));
        f(o);
    }
}
unsafe fn qi(o: Com, iid: &Guid) -> Com {
    let mut r: Com = std::ptr::null_mut();
    let f: unsafe extern "system" fn(Com, *const Guid, *mut Com) -> i32 = std::mem::transmute(call(o, 0));
    if f(o, iid, &mut r) < 0 { std::ptr::null_mut() } else { r }
}
// IMFAttributes, behind IUnknown: the ones used here
unsafe fn set_guid(o: Com, k: &Guid, v: &Guid) -> i32 {
    let f: unsafe extern "system" fn(Com, *const Guid, *const Guid) -> i32 = std::mem::transmute(call(o, 24));
    f(o, k, v)
}
unsafe fn set_u32(o: Com, k: &Guid, v: u32) -> i32 {
    let f: unsafe extern "system" fn(Com, *const Guid, u32) -> i32 = std::mem::transmute(call(o, 21));
    f(o, k, v)
}
unsafe fn set_u64(o: Com, k: &Guid, v: u64) -> i32 {
    let f: unsafe extern "system" fn(Com, *const Guid, u64) -> i32 = std::mem::transmute(call(o, 22));
    f(o, k, v)
}
unsafe fn get_u32(o: Com, k: &Guid, v: *mut u32) -> i32 {
    let f: unsafe extern "system" fn(Com, *const Guid, *mut u32) -> i32 = std::mem::transmute(call(o, 7));
    f(o, k, v)
}
unsafe fn get_blob(o: Com, k: &Guid) -> Vec<u8> {
    let mut n = 0u32;
    let f: unsafe extern "system" fn(Com, *const Guid, *mut u32) -> i32 = std::mem::transmute(call(o, 14));
    if f(o, k, &mut n) < 0 || n == 0 || n > 65536 { return vec![]; }
    let mut b = vec![0u8; n as usize];
    let g: unsafe extern "system" fn(Com, *const Guid, *mut u8, u32, *mut u32) -> i32 = std::mem::transmute(call(o, 15));
    if g(o, k, b.as_mut_ptr(), n, std::ptr::null_mut()) < 0 { return vec![]; }
    b
}

struct Mf {
    startup: unsafe extern "system" fn(u32, u32) -> i32,
    create_type: unsafe extern "system" fn(*mut Com) -> i32,
    create_sample: unsafe extern "system" fn(*mut Com) -> i32,
    create_buffer: unsafe extern "system" fn(u32, *mut Com) -> i32,
    enum_ex: unsafe extern "system" fn(Guid, u32, *const TypeInfo, *const TypeInfo, *mut *mut Com, *mut u32) -> i32,
    co_init: unsafe extern "system" fn(usize, u32) -> i32,
    co_uninit: unsafe extern "system" fn(),
    co_free: unsafe extern "system" fn(usize),
}
#[repr(C)]
struct TypeInfo { major: Guid, subtype: Guid }
fn mf() -> Option<&'static Mf> {
    static MF: OnceLock<Option<Mf>> = OnceLock::new();
    MF.get_or_init(|| unsafe {
        let f = |libs: &[&str], n: &std::ffi::CStr| libs.iter().map(|l| far(l, n)).find(|a| *a != 0).unwrap_or(0);
        let a = [
            f(&["mfplat.dll"], c"MFStartup"),
            f(&["mfplat.dll"], c"MFCreateMediaType"),
            f(&["mfplat.dll"], c"MFCreateSample"),
            f(&["mfplat.dll"], c"MFCreateMemoryBuffer"),
            f(&["mfplat.dll"], c"MFTEnumEx"),
            f(&["ole32.dll"], c"CoInitializeEx"),
            f(&["ole32.dll"], c"CoUninitialize"),
            f(&["ole32.dll"], c"CoTaskMemFree"),
        ];
        if a.contains(&0) { return None; }
        let m = Mf {
            startup: std::mem::transmute(a[0]), create_type: std::mem::transmute(a[1]),
            create_sample: std::mem::transmute(a[2]), create_buffer: std::mem::transmute(a[3]),
            enum_ex: std::mem::transmute(a[4]), co_init: std::mem::transmute(a[5]),
            co_uninit: std::mem::transmute(a[6]), co_free: std::mem::transmute(a[7]),
        };
        // MF_VERSION: SDK 2, API 0x70. Started once and left, as the camera does.
        (m.startup)(0x0002_0070, 0);
        Some(m)
    }).as_ref()
}

/// The encoders there are, hardware ones first, as IMFActivates the caller
/// releases. Enumeration alone starts no encoder.
unsafe fn candidates(m: &Mf) -> Vec<(Com, bool)> {
    let input = TypeInfo { major: MEDIA_VIDEO, subtype: FMT_NV12 };
    let output = TypeInfo { major: MEDIA_VIDEO, subtype: FMT_H264 };
    let mut all: Vec<(Com, bool)> = vec![];
    // hardware (asynchronous or not), then the rest (the software one)
    for (flags, hardware) in [(0x04 | 0x02 | 0x01, true), (0x02 | 0x01 | 0x10, false)] {
        let (mut devs, mut n) = (std::ptr::null_mut::<Com>(), 0u32);
        let hr = (m.enum_ex)(CATEGORY, flags, &input, &output, &mut devs, &mut n);
        if hr < 0 || devs.is_null() { continue; }
        for i in 0..n as usize {
            let a = *devs.add(i);
            if hardware || !all.iter().any(|(b, _)| name_of(m, *b) == name_of(m, a)) { all.push((a, hardware)); } else { release(a); }
        }
        (m.co_free)(devs as usize);
    }
    all
}
unsafe fn name_of(m: &Mf, activate: Com) -> String {
    let mut p: *mut u16 = std::ptr::null_mut();
    let f: unsafe extern "system" fn(Com, *const Guid, *mut *mut u16, *mut u32) -> i32 = std::mem::transmute(call(activate, 13));
    if f(activate, &FRIENDLY_NAME, &mut p, std::ptr::null_mut()) < 0 || p.is_null() { return String::new(); }
    let mut s = vec![];
    while *p.add(s.len()) != 0 && s.len() < 256 { s.push(*p.add(s.len())); }
    (m.co_free)(p as usize);
    String::from_utf16_lossy(&s)
}

/// Is there an encoder at all? Asked once and remembered: one does not
/// come and go while the program runs, and the list of codecs an app sees
/// must not promise what is not there.
pub fn has() -> bool {
    static PROBE: AtomicU32 = AtomicU32::new(0);
    match PROBE.load(SeqCst) {
        1 => true,
        2 => false,
        _ => {
            let yes = match mf() {
                Some(m) => unsafe {
                    (m.co_init)(0, 0);
                    let all = candidates(m);
                    let yes = !all.is_empty();
                    for (a, _) in all { release(a); }
                    (m.co_uninit)();
                    yes
                },
                None => false,
            };
            PROBE.store(if yes { 1 } else { 2 }, SeqCst);
            yes
        }
    }
}

struct Frame { nv12: Vec<u8>, pts: i64, eos: bool }
struct Shared {
    input: Mutex<VecDeque<Frame>>,
    output: Mutex<VecDeque<(Vec<u8>, i64, i32)>>,
    params: Mutex<VecDeque<(i32, bool)>>,
    csd: Mutex<Vec<u8>>,
    name: Mutex<String>,
    ready: Mutex<Option<Result<(), String>>>,
    ready_cv: Condvar,
    closed: AtomicU32,
    dead: AtomicU32,
}
fn all() -> &'static Mutex<Vec<(i64, Arc<Shared>)>> {
    static ALL: OnceLock<Mutex<Vec<(i64, Arc<Shared>)>>> = OnceLock::new();
    ALL.get_or_init(|| Mutex::new(vec![]))
}
fn get(id: i64) -> Option<Arc<Shared>> { all().lock().unwrap().iter().find(|(i, _)| *i == id).map(|(_, s)| s.clone()) }

#[derive(Clone, Copy)]
struct Want { w: i32, h: i32, fps: i32, bitrate: i32, profile: i32, gop: i32, cbr: bool }

pub fn open(w: i32, h: i32, fps: i32, bitrate: i32, profile: i32, gop: i32, cbr: bool) -> i64 {
    if mf().is_none() || w < 16 || h < 16 || w > 1280 || h > 720 { return 0; }
    let shared = Arc::new(Shared {
        input: Mutex::new(VecDeque::new()), output: Mutex::new(VecDeque::new()),
        params: Mutex::new(VecDeque::new()), csd: Mutex::new(vec![]),
        name: Mutex::new(String::new()), ready: Mutex::new(None),
        ready_cv: Condvar::new(), closed: AtomicU32::new(0), dead: AtomicU32::new(0),
    });
    let want = Want { w: w & !1, h: h & !1, fps: fps.clamp(1, 30), bitrate: bitrate.clamp(10_000, 10_000_000), profile, gop, cbr };
    let s = shared.clone();
    if std::thread::Builder::new().name("encoder".into()).stack_size(512 << 10).spawn(move || worker(s, want)).is_err() { return 0; }
    // the encoder is chosen and set up before the app is told it runs, so a
    // failure is a clean start failure and the parameter sets are there
    let outcome = {
        let ready = shared.ready.lock().unwrap();
        let (ready, _) = shared.ready_cv.wait_timeout_while(ready, Duration::from_secs(5), |r| r.is_none()).unwrap();
        match &*ready { Some(Ok(())) => Ok(()), Some(Err(e)) => Err(e.clone()), None => Err(String::new()) }
    };
    match outcome {
        Ok(()) => {
            static NEXT: AtomicI64 = AtomicI64::new(0x454e_4300);
            let id = NEXT.fetch_add(1, SeqCst);
            all().lock().unwrap().push((id, shared));
            id
        }
        Err(e) if e.is_empty() => { eprintln!("encoder: setting it up took too long"); shared.closed.store(1, SeqCst); 0 }
        Err(e) => { eprintln!("encoder: {e}"); shared.closed.store(1, SeqCst); 0 }
    }
}
pub fn csd(id: i64, out: &mut Vec<u8>) -> bool {
    match get(id) { Some(s) => { let c = s.csd.lock().unwrap(); out.clear(); out.extend_from_slice(&c); !c.is_empty() } None => false }
}
pub fn name(id: i64, out: &mut String) {
    if let Some(s) = get(id) { out.clear(); out.push_str(&s.name.lock().unwrap()); }
}
pub fn push(id: i64, nv12: &[u8], pts_us: i64, eos: bool) -> bool {
    match get(id) {
        Some(s) if s.dead.load(SeqCst) == 0 => { s.input.lock().unwrap().push_back(Frame { nv12: nv12.to_vec(), pts: pts_us, eos }); true }
        _ => false,
    }
}
pub fn poll(id: i64, out: &mut Vec<u8>) -> Option<(i64, i32)> {
    let s = get(id)?;
    let mut q = s.output.lock().unwrap();
    match q.pop_front() {
        Some((b, pts, flags)) => { out.clear(); out.extend_from_slice(&b); Some((pts, flags)) }
        None if s.dead.load(SeqCst) != 0 => Some((0, 4)), // it died: the stream is over, not stuck
        None => None,
    }
}
pub fn param(id: i64, bitrate: i32, sync: bool) {
    if let Some(s) = get(id) { s.params.lock().unwrap().push_back((bitrate, sync)); }
}
pub fn close(id: i64) {
    let s = { let mut a = all().lock().unwrap(); a.iter().position(|(i, _)| *i == id).map(|i| a.remove(i).1) };
    if let Some(s) = s { s.closed.store(1, SeqCst); }
}

// ---- the encoder thread ----

#[repr(C)]
struct Variant { vt: u16, r: [u16; 3], v: [u64; 2] }
unsafe fn api_set(api: Com, k: &Guid, vt: u16, v: u64) -> i32 {
    if api.is_null() { return -1; }
    let var = Variant { vt, r: [0; 3], v: [v, 0] };
    let f: unsafe extern "system" fn(Com, *const Guid, *const Variant) -> i32 = std::mem::transmute(call(api, 9));
    f(api, k, &var)
}
const VT_BOOL: u16 = 11;
const VT_UI4: u16 = 19;

unsafe fn media_type(m: &Mf, subtype: &Guid, want: Want, output: bool, full: bool) -> Com {
    let mut t: Com = std::ptr::null_mut();
    if (m.create_type)(&mut t) < 0 { return std::ptr::null_mut(); }
    set_guid(t, &MT_MAJOR, &MEDIA_VIDEO);
    set_guid(t, &MT_SUBTYPE, subtype);
    set_u64(t, &MT_FRAME_SIZE, ((want.w as u64) << 32) | want.h as u64);
    set_u64(t, &MT_FRAME_RATE, ((want.fps as u64) << 32) | 1);
    set_u64(t, &MT_ASPECT, (1u64 << 32) | 1);
    set_u32(t, &MT_INTERLACE, 2); // progressive
    if output {
        set_u32(t, &MT_BITRATE, want.bitrate as u32);
        if full { set_u32(t, &MT_PROFILE, want.profile as u32); }
    } else {
        set_u32(t, &MT_STRIDE, want.w as u32);
    }
    t
}

/// Set the two types, the output first as encoders want it; without the
/// profile if that is what it refuses.
unsafe fn set_types(m: &Mf, enc: Com, want: Want) -> Result<(), i32> {
    let set = |i: usize, t: Com| -> i32 {
        let f: unsafe extern "system" fn(Com, u32, Com, u32) -> i32 = std::mem::transmute(call(enc, i));
        f(enc, 0, t, 0)
    };
    let mut last = -1;
    for profile in [want.profile, 66, 0] {
        let want = Want { profile, ..want };
        let out = media_type(m, &FMT_H264, want, true, profile != 0);
        if out.is_null() { return Err(last); }
        last = set(16, out); // SetOutputType
        release(out);
        if last < 0 { continue; }
        let input = media_type(m, &FMT_NV12, want, false, profile != 0);
        if input.is_null() { return Err(last); }
        last = set(15, input); // SetInputType
        release(input);
        if last >= 0 { return Ok(()); }
    }
    Err(last)
}

unsafe fn seq_header(enc: Com) -> Vec<u8> {
    let mut t: Com = std::ptr::null_mut();
    let f: unsafe extern "system" fn(Com, u32, *mut Com) -> i32 = std::mem::transmute(call(enc, 18)); // GetOutputCurrentType
    if f(enc, 0, &mut t) < 0 || t.is_null() { return vec![]; }
    let b = get_blob(t, &MT_SEQ_HEADER);
    release(t);
    b
}

/// The SPS and PPS at the head of a picture, for an encoder that only
/// tells them in band.
fn head_sets(b: &[u8]) -> Vec<u8> {
    let mut at = vec![];
    let mut i = 0;
    while i + 4 < b.len() {
        let n = if b[i..].starts_with(&[0, 0, 0, 1]) { 4 } else if b[i..].starts_with(&[0, 0, 1]) { 3 } else { 0 };
        if n > 0 { at.push((i, b[i + n] & 0x1f)); i += n + 1; } else { i += 1; }
    }
    let mut out = vec![];
    for (k, &(start, kind)) in at.iter().enumerate() {
        if kind == 7 || kind == 8 { out.extend_from_slice(&b[start..at.get(k + 1).map_or(b.len(), |u| u.0)]); }
        if kind == 5 || kind == 1 { break; }
    }
    out
}

unsafe fn make_sample(m: &Mf, nv12: &[u8], pts_us: i64, fps: i32) -> Com {
    let mut sample: Com = std::ptr::null_mut();
    if (m.create_sample)(&mut sample) < 0 { return std::ptr::null_mut(); }
    let mut buf: Com = std::ptr::null_mut();
    if (m.create_buffer)(nv12.len() as u32, &mut buf) < 0 { release(sample); return std::ptr::null_mut(); }
    let (mut p, mut most, mut len) = (std::ptr::null_mut::<u8>(), 0u32, 0u32);
    let lock: unsafe extern "system" fn(Com, *mut *mut u8, *mut u32, *mut u32) -> i32 = std::mem::transmute(call(buf, 3));
    if lock(buf, &mut p, &mut most, &mut len) < 0 || p.is_null() || (most as usize) < nv12.len() {
        release(buf); release(sample); return std::ptr::null_mut();
    }
    std::ptr::copy_nonoverlapping(nv12.as_ptr(), p, nv12.len());
    let unlock: unsafe extern "system" fn(Com) -> i32 = std::mem::transmute(call(buf, 4));
    unlock(buf);
    let set_len: unsafe extern "system" fn(Com, u32) -> i32 = std::mem::transmute(call(buf, 6));
    set_len(buf, nv12.len() as u32);
    let add: unsafe extern "system" fn(Com, Com) -> i32 = std::mem::transmute(call(sample, 42));
    add(sample, buf);
    release(buf);
    let set_time: unsafe extern "system" fn(Com, i64) -> i32 = std::mem::transmute(call(sample, 36));
    set_time(sample, pts_us * 10); // us to 100 ns
    let set_dur: unsafe extern "system" fn(Com, i64) -> i32 = std::mem::transmute(call(sample, 38));
    set_dur(sample, 10_000_000 / fps.max(1) as i64);
    sample
}

#[repr(C)]
struct OutBuf { stream: u32, sample: Com, status: u32, events: Com }
#[repr(C)]
#[derive(Default)]
struct StreamInfo { flags: u32, min: u32, align: u32 }

fn worker(shared: Arc<Shared>, want: Want) {
    let fail = |shared: &Shared, e: String| {
        *shared.ready.lock().unwrap() = Some(Err(e));
        shared.ready_cv.notify_all();
        shared.dead.store(1, SeqCst);
    };
    let Some(m) = mf() else { fail(&shared, "no Media Foundation here".into()); return; };
    unsafe {
        (m.co_init)(0, 0); // multithreaded: the encoder may call back anywhere
        let mut chosen: Option<(Com, Com, bool, String)> = None; // activate, transform, hardware, name
        let mut last_err = String::new();
        for (activate, hardware) in candidates(m) {
            if chosen.is_some() { release(activate); continue; }
            let name = name_of(m, activate);
            let mut enc: Com = std::ptr::null_mut();
            let f: unsafe extern "system" fn(Com, *const Guid, *mut Com) -> i32 = std::mem::transmute(call(activate, 33)); // ActivateObject
            let hr = f(activate, &IID_TRANSFORM, &mut enc);
            if hr < 0 || enc.is_null() {
                last_err = format!("{name} would not start ({:08x})", hr as u32);
                release(activate);
                continue;
            }
            // an asynchronous transform (hardware) must be unlocked before use
            let mut attrs: Com = std::ptr::null_mut();
            let get_attrs: unsafe extern "system" fn(Com, *mut Com) -> i32 = std::mem::transmute(call(enc, 8));
            if get_attrs(enc, &mut attrs) >= 0 && !attrs.is_null() {
                let mut is_async = 0u32;
                if get_u32(attrs, &TRANSFORM_ASYNC, &mut is_async) >= 0 && is_async != 0 {
                    set_u32(attrs, &TRANSFORM_ASYNC_UNLOCK, 1);
                }
                release(attrs);
            }
            // settings a call wants, before the types where the encoder insists
            let api = qi(enc, &IID_CODEC_API);
            if !api.is_null() {
                api_set(api, &API_LOW_LATENCY, VT_BOOL, 0xffff);
                api_set(api, &API_COMMON_LOW_LATENCY, VT_BOOL, 0xffff);
                if want.cbr || api_set(api, &API_RATE_MODE, VT_UI4, 4) < 0 { api_set(api, &API_RATE_MODE, VT_UI4, 0); } // CBR when asked, else low-delay VBR
                api_set(api, &API_MEAN_BITRATE, VT_UI4, want.bitrate as u64);
                api_set(api, &API_MAX_BITRATE, VT_UI4, want.bitrate as u64);
                api_set(api, &API_B_PICTURE_COUNT, VT_UI4, 0);
                if want.gop > 0 {
                    api_set(api, &API_GOP_SIZE, VT_UI4, (want.gop * want.fps) as u64);
                    api_set(api, &API_MAX_KEYFRAME_DISTANCE, VT_UI4, (want.gop * want.fps) as u64);
                }
                api_set(api, &API_CABAC, VT_BOOL, if want.profile == 66 || want.profile == 256 { 0 } else { 0xffff });
                release(api);
            }
            match set_types(m, enc, want) {
                Ok(()) => chosen = Some((activate, enc, hardware, name)),
                Err(hr) => {
                    last_err = format!("{name} refused {}x{} ({:08x})", want.w, want.h, hr as u32);
                    release(enc);
                    let shut: unsafe extern "system" fn(Com) -> i32 = std::mem::transmute(call(activate, 34)); // ShutdownObject
                    shut(activate);
                    release(activate);
                }
            }
        }
        let Some((activate, enc, hardware, name)) = chosen else {
            fail(&shared, if last_err.is_empty() { "no H.264 encoder on this computer".into() } else { last_err });
            (m.co_uninit)();
            return;
        };
        let label = format!("{}{}", if name.is_empty() { "H.264 encoder".into() } else { name }, if hardware { " (hardware)" } else { " (software)" });
        *shared.name.lock().unwrap() = label.clone();
        *shared.csd.lock().unwrap() = seq_header(enc);
        let api = qi(enc, &IID_CODEC_API);
        let events = qi(enc, &IID_EVENT_GENERATOR);
        let is_async = !events.is_null() && {
            let mut attrs: Com = std::ptr::null_mut();
            let get_attrs: unsafe extern "system" fn(Com, *mut Com) -> i32 = std::mem::transmute(call(enc, 8));
            let mut v = 0u32;
            let yes = get_attrs(enc, &mut attrs) >= 0 && !attrs.is_null() && get_u32(attrs, &TRANSFORM_ASYNC, &mut v) >= 0 && v != 0;
            release(attrs);
            yes
        };
        let message = |what: u32| {
            let f: unsafe extern "system" fn(Com, u32, usize) -> i32 = std::mem::transmute(call(enc, 23)); // ProcessMessage
            f(enc, what, 0)
        };
        message(0x1000_0000); // NOTIFY_BEGIN_STREAMING
        message(0x1000_0003); // NOTIFY_START_OF_STREAM
        // does it hand out its own output samples, or must they be made for it?
        let mut info = StreamInfo::default();
        let get_info: unsafe extern "system" fn(Com, u32, *mut StreamInfo) -> i32 = std::mem::transmute(call(enc, 7)); // GetOutputStreamInfo
        let _ = get_info(enc, 0, &mut info);
        let provides = info.flags & 0x300 != 0;
        eprintln!("encoder: {label}, {}x{} at {} fps, {} bit/s{}", want.w, want.h, want.fps, want.bitrate, if is_async { ", asynchronous" } else { "" });
        *shared.ready.lock().unwrap() = Some(Ok(()));
        shared.ready_cv.notify_all();

        let mut credits = 0i32; // NeedInput events not yet spent (asynchronous only)
        let mut have_output = 0i32;
        let (mut draining, mut drained, mut last_pts) = (false, false, 0i64);
        'run: loop {
            if shared.closed.load(SeqCst) != 0 { break; }
            let mut progress = false;
            // what setParameters asked for since last time
            let params: Vec<_> = shared.params.lock().unwrap().drain(..).collect();
            for (bitrate, sync) in params {
                if bitrate > 0 {
                    let b = bitrate.clamp(10_000, 10_000_000);
                    api_set(api, &API_MEAN_BITRATE, VT_UI4, b as u64);
                    api_set(api, &API_MAX_BITRATE, VT_UI4, b as u64);
                }
                if sync { api_set(api, &API_FORCE_KEY_FRAME, VT_UI4, 1); }
                progress = true;
            }
            if is_async {
                loop {
                    let mut event: Com = std::ptr::null_mut();
                    let get_event: unsafe extern "system" fn(Com, u32, *mut Com) -> i32 = std::mem::transmute(call(events, 3));
                    if get_event(events, 1, &mut event) < 0 || event.is_null() { break; } // MF_EVENT_FLAG_NO_WAIT
                    let mut kind = 0u32;
                    let get_type: unsafe extern "system" fn(Com, *mut u32) -> i32 = std::mem::transmute(call(event, 33));
                    get_type(event, &mut kind);
                    match kind {
                        601 => credits += 1,     // METransformNeedInput
                        602 => have_output += 1, // METransformHaveOutput
                        603 => drained = true,   // METransformDrainComplete
                        _ => {}
                    }
                    release(event);
                    progress = true;
                }
            }
            // pictures in
            while !draining && (!is_async || credits > 0) {
                let frame = shared.input.lock().unwrap().pop_front();
                let Some(frame) = frame else { break; };
                if frame.nv12.len() < (want.w * want.h * 3 / 2) as usize {
                    if frame.eos { draining = true; message(1); progress = true; } // COMMAND_DRAIN
                    continue;
                }
                let sample = make_sample(m, &frame.nv12, frame.pts, want.fps);
                if sample.is_null() { break; }
                let process_input: unsafe extern "system" fn(Com, u32, Com, u32) -> i32 = std::mem::transmute(call(enc, 24));
                let hr = process_input(enc, 0, sample, 0);
                release(sample);
                if hr == NOT_ACCEPTING {
                    shared.input.lock().unwrap().push_front(frame);
                    break;
                }
                if hr < 0 {
                    eprintln!("encoder: {label} stopped taking pictures ({:08x})", hr as u32);
                    shared.dead.store(1, SeqCst);
                    break 'run;
                }
                credits -= 1;
                last_pts = frame.pts;
                progress = true;
                if frame.eos { draining = true; message(1); break; } // COMMAND_DRAIN, after the last picture
            }
            // pictures out
            while !is_async || have_output > 0 {
                let mut out = OutBuf { stream: 0, sample: std::ptr::null_mut(), status: 0, events: std::ptr::null_mut() };
                if !provides {
                    let size = (info.min as usize).max((want.w * want.h) as usize);
                    out.sample = make_sample(m, &vec![0u8; size], 0, want.fps);
                    if out.sample.is_null() { break; }
                }
                let mut status = 0u32;
                let process_output: unsafe extern "system" fn(Com, u32, u32, *mut OutBuf, *mut u32) -> i32 = std::mem::transmute(call(enc, 25));
                let hr = process_output(enc, 0, 1, &mut out, &mut status);
                if hr == NEED_MORE_INPUT {
                    release(out.sample);
                    release(out.events);
                    if draining && !is_async { drained = true; }
                    break;
                }
                if hr == STREAM_CHANGE {
                    release(out.sample);
                    release(out.events);
                    let b = seq_header(enc);
                    if !b.is_empty() { *shared.csd.lock().unwrap() = b; }
                    progress = true;
                    continue;
                }
                if hr < 0 {
                    release(out.sample);
                    release(out.events);
                    if draining { drained = true; break; }
                    eprintln!("encoder: {label} stopped giving pictures ({:08x})", hr as u32);
                    shared.dead.store(1, SeqCst);
                    break 'run;
                }
                have_output -= 1;
                progress = true;
                if out.sample.is_null() { release(out.events); continue; }
                let mut bytes = vec![];
                let mut buf: Com = std::ptr::null_mut();
                let contiguous: unsafe extern "system" fn(Com, *mut Com) -> i32 = std::mem::transmute(call(out.sample, 41)); // ConvertToContiguousBuffer
                if contiguous(out.sample, &mut buf) >= 0 && !buf.is_null() {
                    let (mut p, mut most, mut len) = (std::ptr::null_mut::<u8>(), 0u32, 0u32);
                    let lock: unsafe extern "system" fn(Com, *mut *mut u8, *mut u32, *mut u32) -> i32 = std::mem::transmute(call(buf, 3));
                    if lock(buf, &mut p, &mut most, &mut len) >= 0 && !p.is_null() && len > 0 {
                        bytes = std::slice::from_raw_parts(p, len as usize).to_vec();
                        let unlock: unsafe extern "system" fn(Com) -> i32 = std::mem::transmute(call(buf, 4));
                        unlock(buf);
                    }
                    release(buf);
                }
                let mut time = 0i64;
                let get_time: unsafe extern "system" fn(Com, *mut i64) -> i32 = std::mem::transmute(call(out.sample, 35));
                let pts = if get_time(out.sample, &mut time) >= 0 { time / 10 } else { last_pts };
                let mut clean = 0u32;
                let _ = get_u32(out.sample, &CLEAN_POINT, &mut clean);
                release(out.sample);
                release(out.events);
                if bytes.is_empty() { continue; }
                // a key frame, by the sample's word or by the picture itself
                let key = clean != 0 || bytes.windows(5).any(|w| (w[0] == 0 && w[1] == 0 && w[2] == 0 && w[3] == 1 && w[4] & 0x1f == 5) || (w[0] == 0 && w[1] == 0 && w[2] == 1 && w[3] & 0x1f == 5));
                if shared.csd.lock().unwrap().is_empty() {
                    let sets = head_sets(&bytes);
                    if !sets.is_empty() { *shared.csd.lock().unwrap() = sets; }
                }
                let mut q = shared.output.lock().unwrap();
                if q.len() > 240 { q.pop_front(); } // nobody is taking them: the newest matters
                q.push_back((bytes, pts, if key { 1 } else { 0 }));
            }
            if draining && drained && have_output <= 0 {
                shared.output.lock().unwrap().push_back((vec![], last_pts, 4));
                break;
            }
            if !progress { std::thread::sleep(Duration::from_millis(2)); }
        }
        message(0x1000_0002); // NOTIFY_END_OF_STREAM
        message(0x1000_0001); // NOTIFY_END_STREAMING
        release(api);
        release(events);
        release(enc);
        let shut: unsafe extern "system" fn(Com) -> i32 = std::mem::transmute(call(activate, 34)); // ShutdownObject
        shut(activate);
        release(activate);
        eprintln!("encoder: {label} stopped");
        (m.co_uninit)();
    }
}
