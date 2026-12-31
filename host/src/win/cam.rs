//! The camera (Tahap 4b): the computer's webcam through Media Foundation,
//! on its own thread, latest frame only. Frames land as I420 (planar
//! Y, U, V, at most 1280x720) in grabbed pages, double-buffered, so the
//! core can take the newest without locks and the capture thread never
//! touches the heap. It is open only while somebody looks; stop asks the
//! thread to close it, which it does after the frame it is waiting for.
//! Media Foundation is loaded with the first probe and costs nothing before.
use super::api::*;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering::SeqCst};

const MAXW: usize = 1280;
const MAXH: usize = 720;
const FRAME: usize = MAXW * MAXH * 3 / 2;
const HEAD_AT: usize = 4096;
/// 0: nobody, 1: being opened, 2: there, 3: there is none (or Windows said
/// no), 4: being closed
static STEP: AtomicU32 = AtomicU32::new(0);
static WANT: AtomicU32 = AtomicU32::new(0);
static mut MEM: usize = 0;
static SEQ: AtomicU64 = AtomicU64::new(0);
/// width, height and which of the two frame buffers is whole, in one word
static SHAPE: AtomicU64 = AtomicU64::new(0);
/// the probe: 0 not asked, 1 there is one, 2 there is none; and when
static PROBE: AtomicU32 = AtomicU32::new(0);
static PROBED: AtomicU64 = AtomicU64::new(0);

#[repr(C)]
#[derive(Clone, Copy, PartialEq)]
struct Guid { a: u32, b: u16, c: u16, d: [u8; 8] }
const fn guid(a: u32, b: u16, c: u16, d: [u8; 8]) -> Guid { Guid { a, b, c, d } }
// mfapi.h / mfidl.h, as Windows has them
const DEVSOURCE_TYPE: Guid = guid(0xc60ac5fe, 0x252a, 0x478f, [0xa0, 0xef, 0xbc, 0x8f, 0xa5, 0xf7, 0xca, 0xd3]);
const DEVSOURCE_VIDCAP: Guid = guid(0x8ac3587a, 0x4ae7, 0x42d8, [0x99, 0xe0, 0x0a, 0x60, 0x13, 0xee, 0xf9, 0x0f]);
const MT_MAJOR: Guid = guid(0x48eba18e, 0xf8c9, 0x4687, [0xbf, 0x11, 0x0a, 0x74, 0xc9, 0xf9, 0x6a, 0x8f]);
const MT_SUBTYPE: Guid = guid(0xf7e34c9a, 0x42e8, 0x4714, [0xb7, 0x4b, 0xcb, 0x29, 0xd7, 0x2c, 0x35, 0xe5]);
const MT_FRAME_SIZE: Guid = guid(0x1652c33d, 0xd6b2, 0x4012, [0xb8, 0x34, 0x72, 0x03, 0x08, 0x49, 0xa3, 0x7d]);
const MT_FRAME_RATE: Guid = guid(0xc459a2e8, 0x3d2c, 0x4e44, [0xb1, 0x32, 0xfe, 0xe5, 0x15, 0x6c, 0x7b, 0xb0]);
const MT_STRIDE: Guid = guid(0x644b4e48, 0x1e02, 0x4516, [0xb0, 0xeb, 0xc0, 0x1c, 0xa9, 0xd4, 0x9a, 0xc6]);
const MEDIA_VIDEO: Guid = guid(0x73646976, 0x0000, 0x0010, [0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71]);
const FMT_NV12: Guid = guid(0x3231564e, 0x0000, 0x0010, [0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71]);
const FMT_YUY2: Guid = guid(0x32595559, 0x0000, 0x0010, [0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71]);
const FMT_RGB32: Guid = guid(0x00000016, 0x0000, 0x0010, [0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71]);

type Com = *mut *const usize; // an interface: first its vtable
unsafe fn call(o: Com, i: usize) -> usize { *(*o).add(i) }
unsafe fn release(o: Com) {
    if !o.is_null() {
        let f: unsafe extern "system" fn(Com) -> u32 = std::mem::transmute(call(o, 2));
        f(o);
    }
}
// IMFAttributes, behind IUnknown: the ones used here
unsafe fn set_guid(o: Com, k: &Guid, v: &Guid) -> i32 {
    let f: unsafe extern "system" fn(Com, *const Guid, *const Guid) -> i32 = std::mem::transmute(call(o, 24));
    f(o, k, v)
}
unsafe fn set_u64(o: Com, k: &Guid, v: u64) -> i32 {
    let f: unsafe extern "system" fn(Com, *const Guid, u64) -> i32 = std::mem::transmute(call(o, 22));
    f(o, k, v)
}
unsafe fn get_guid(o: Com, k: &Guid, v: *mut Guid) -> i32 {
    let f: unsafe extern "system" fn(Com, *const Guid, *mut Guid) -> i32 = std::mem::transmute(call(o, 10));
    f(o, k, v)
}
unsafe fn get_u64(o: Com, k: &Guid, v: *mut u64) -> i32 {
    let f: unsafe extern "system" fn(Com, *const Guid, *mut u64) -> i32 = std::mem::transmute(call(o, 8));
    f(o, k, v)
}
unsafe fn get_u32(o: Com, k: &Guid, v: *mut u32) -> i32 {
    let f: unsafe extern "system" fn(Com, *const Guid, *mut u32) -> i32 = std::mem::transmute(call(o, 7));
    f(o, k, v)
}

struct Mf {
    startup: unsafe extern "system" fn(u32, u32) -> i32,
    create_attrs: unsafe extern "system" fn(*mut Com, u32) -> i32,
    enum_sources: unsafe extern "system" fn(Com, *mut *mut Com, *mut u32) -> i32,
    create_type: unsafe extern "system" fn(*mut Com) -> i32,
    create_reader: unsafe extern "system" fn(Com, Com, *mut Com) -> i32,
    co_init: unsafe extern "system" fn(usize, u32) -> i32,
    co_uninit: unsafe extern "system" fn(),
    co_free: unsafe extern "system" fn(usize),
}
fn mf() -> Option<&'static Mf> {
    static mut MF: Option<Mf> = None;
    static ONCE: AtomicU32 = AtomicU32::new(0);
    unsafe {
        if ONCE.load(SeqCst) == 0 {
            let f = |libs: &[&str], n: &std::ffi::CStr| libs.iter().map(|l| far(l, n)).find(|a| *a != 0).unwrap_or(0);
            let a = [
                f(&["mfplat.dll"], c"MFStartup"),
                f(&["mfplat.dll"], c"MFCreateAttributes"),
                f(&["mf.dll", "mfplat.dll", "mfreadwrite.dll"], c"MFEnumDeviceSources"),
                f(&["mfplat.dll"], c"MFCreateMediaType"),
                f(&["mfreadwrite.dll"], c"MFCreateSourceReaderFromMediaSource"),
                f(&["ole32.dll"], c"CoInitializeEx"),
                f(&["ole32.dll"], c"CoUninitialize"),
                f(&["ole32.dll"], c"CoTaskMemFree"),
            ];
            if !a.contains(&0) {
                MF = Some(Mf {
                    startup: std::mem::transmute(a[0]), create_attrs: std::mem::transmute(a[1]),
                    enum_sources: std::mem::transmute(a[2]), create_type: std::mem::transmute(a[3]),
                    create_reader: std::mem::transmute(a[4]), co_init: std::mem::transmute(a[5]),
                    co_uninit: std::mem::transmute(a[6]), co_free: std::mem::transmute(a[7]),
                });
                // MF_VERSION: SDK 2, API 0x70. Started once and left: starting
                // and stopping it around every look costs more than it saves,
                // and enumeration alone opens no camera.
                (MF.as_ref().unwrap().startup)(0x0002_0070, 0);
            }
            ONCE.store(1, SeqCst);
        }
        MF.as_ref()
    }
}

/// The first video device, as an IMFActivate the caller releases, or null.
unsafe fn first_device(m: &Mf) -> Com {
    let mut attrs: Com = std::ptr::null_mut();
    if (m.create_attrs)(&mut attrs, 1) < 0 { return std::ptr::null_mut(); }
    set_guid(attrs, &DEVSOURCE_TYPE, &DEVSOURCE_VIDCAP);
    let (mut devs, mut n) = (std::ptr::null_mut::<Com>(), 0u32);
    let hr = (m.enum_sources)(attrs, &mut devs, &mut n);
    release(attrs);
    if hr < 0 || n == 0 || devs.is_null() {
        if !devs.is_null() { (m.co_free)(devs as usize); }
        return std::ptr::null_mut();
    }
    let first = *devs;
    for i in 1..n as usize { release(*devs.add(i)); }
    (m.co_free)(devs as usize);
    first
}

/// Is there a camera at all? (Windows privacy can still say no when it is
/// opened; then capture fails and the indicator goes off.) Asked at most
/// every five seconds, and a yes is remembered.
pub fn has() -> bool {
    match PROBE.load(SeqCst) {
        1 => return true,
        _ => {
            let now = unsafe { GetTickCount64() };
            if PROBE.load(SeqCst) == 2 && now - PROBED.load(SeqCst) < 5000 { return false; }
            PROBED.store(now, SeqCst);
            let yes = match mf() {
                Some(m) => unsafe {
                    (m.co_init)(0, 0);
                    let d = first_device(m);
                    let yes = !d.is_null();
                    release(d);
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

#[derive(Clone, Copy)]
struct In { end: H }
unsafe fn open() -> bool {
    if mf().is_none() { return false; }
    // grabbed once and kept: the core may be copying a frame out of it
    // while the capture thread closes, and 3 MB is cheaper than that race
    let mem = if MEM != 0 { MEM } else { super::page::grab(HEAD_AT + FRAME * 2) };
    if mem == 0 { return false; }
    let o = (mem + 2048) as *mut In;
    o.write(In { end: CreateEventW(0, 0, 0, std::ptr::null()) });
    SEQ.store(0, SeqCst);
    SHAPE.store(0, SeqCst);
    MEM = mem;
    STEP.store(1, SeqCst);
    let t = CreateThread(0, 512 << 10, capture, o as *mut _, 0x1_0000, std::ptr::null_mut());
    if t != 0 { CloseHandle(t); } else { STEP.store(3, SeqCst); }
    t != 0
}

/// What a frame is: subtype, width, height, stride (0: packed)
#[derive(Clone, Copy, PartialEq)]
struct Kind { fmt: Guid, w: usize, h: usize, stride: i32 }
unsafe fn kind_of(t: Com) -> Option<Kind> {
    let (mut sub, mut size, mut stride) = (guid(0, 0, 0, [0; 8]), 0u64, 0u32);
    if get_guid(t, &MT_SUBTYPE, &mut sub) < 0 || get_u64(t, &MT_FRAME_SIZE, &mut size) < 0 { return None; }
    let _ = get_u32(t, &MT_STRIDE, &mut stride);
    let (w, h) = ((size >> 32) as usize, size as u32 as usize);
    if w == 0 || h == 0 || w > 4096 || h > 4096 { return None; }
    Some(Kind { fmt: sub, w, h, stride: stride as i32 })
}

/// Ask the reader for NV12 (then YUY2, then RGB32) at the best size the
/// camera itself offers up to 720p. Media Foundation puts a decoder in
/// between for MJPEG cameras, which is why NV12 is asked first.
unsafe fn negotiate(m: &Mf, reader: Com) -> Option<Kind> {
    // the sizes it offers, whatever the format
    let mut sizes: Vec<(usize, usize)> = vec![];
    for i in 0..64u32 {
        let mut t: Com = std::ptr::null_mut();
        let f: unsafe extern "system" fn(Com, u32, u32, *mut Com) -> i32 = std::mem::transmute(call(reader, 5));
        if f(reader, 0xffff_fffc, i, &mut t) < 0 { break; }
        if let Some(k) = kind_of(t) { if !sizes.contains(&(k.w, k.h)) { sizes.push((k.w, k.h)); } }
        release(t);
    }
    // largest that fits, else the smallest there is (it is shrunk on the way in)
    sizes.sort_by_key(|s| s.0 * s.1);
    let pick = sizes.iter().rev().find(|s| s.0 <= MAXW && s.1 <= MAXH).copied().or_else(|| sizes.first().copied());
    for fmt in [FMT_NV12, FMT_YUY2, FMT_RGB32] {
        for size in [pick, None] {
            let mut t: Com = std::ptr::null_mut();
            if (m.create_type)(&mut t) < 0 { continue; }
            set_guid(t, &MT_MAJOR, &MEDIA_VIDEO);
            set_guid(t, &MT_SUBTYPE, &fmt);
            if let Some((w, h)) = size {
                set_u64(t, &MT_FRAME_SIZE, ((w as u64) << 32) | h as u64);
                set_u64(t, &MT_FRAME_RATE, (30u64 << 32) | 1);
            }
            let f: unsafe extern "system" fn(Com, u32, usize, Com) -> i32 = std::mem::transmute(call(reader, 7));
            let hr = f(reader, 0xffff_fffc, 0, t);
            release(t);
            if hr < 0 { continue; }
            // what it really is now
            let mut now: Com = std::ptr::null_mut();
            let g: unsafe extern "system" fn(Com, u32, *mut Com) -> i32 = std::mem::transmute(call(reader, 6));
            if g(reader, 0xffff_fffc, &mut now) >= 0 {
                let k = kind_of(now);
                release(now);
                if let Some(k) = k { if k.fmt == fmt { return Some(k); } }
            }
            return Some(Kind { fmt, w: size.map_or(640, |s| s.0), h: size.map_or(480, |s| s.1), stride: 0 });
        }
    }
    None
}

/// One frame into I420 at `dst`, shrunk to fit 1280x720 and made even.
/// Nearest neighbour: a webcam frame at 30 a second on this processor
/// wants simple, and the sizes usually already fit.
unsafe fn convert(src: *const u8, len: usize, k: Kind, dst: *mut u8) -> Option<(usize, usize)> {
    let (sw, sh) = (k.w & !1, k.h & !1);
    if sw == 0 || sh == 0 { return None; }
    let scale = (MAXW as f32 / sw as f32).min(MAXH as f32 / sh as f32).min(1.0);
    let (dw, dh) = (((sw as f32 * scale) as usize) & !1, ((sh as f32 * scale) as usize) & !1);
    if dw == 0 || dh == 0 { return None; }
    let stride: i32 = if k.stride == 0 { (match k.fmt { f if f == FMT_YUY2 => sw * 2, f if f == FMT_RGB32 => sw * 4, _ => sw }) as i32 } else { k.stride };
    let row = |y: usize| -> *const u8 {
        // a negative stride: the first line in memory is the bottom one
        if stride < 0 { src.add((sh - 1 - y) * (-stride) as usize) } else { src.add(y * stride as usize) }
    };
    let need = (stride.unsigned_abs() as usize) * sh + if k.fmt == FMT_NV12 { (stride.unsigned_abs() as usize) * sh / 2 } else { 0 };
    if len < need.min(sw * sh) { return None; }
    let (y_at, u_at, v_at) = (dst, dst.add(dw * dh), dst.add(dw * dh * 5 / 4));
    let at = |x: usize, y: usize| (x * sw / dw, y * sh / dh);
    if k.fmt == FMT_NV12 {
        let uv = src.add(stride.unsigned_abs() as usize * sh);
        for y in 0..dh {
            let (_, sy) = at(0, y);
            let r = row(sy);
            for x in 0..dw { *y_at.add(y * dw + x) = *r.add(x * sw / dw); }
        }
        for y in 0..dh / 2 {
            let sy = (y * 2 * sh / dh) / 2;
            let r = uv.add(sy * stride.unsigned_abs() as usize);
            for x in 0..dw / 2 {
                let sx = (x * 2 * sw / dw) & !1;
                *u_at.add(y * dw / 2 + x) = *r.add(sx);
                *v_at.add(y * dw / 2 + x) = *r.add(sx + 1);
            }
        }
    } else if k.fmt == FMT_YUY2 {
        for y in 0..dh {
            let (_, sy) = at(0, y);
            let r = row(sy);
            for x in 0..dw { *y_at.add(y * dw + x) = *r.add((x * sw / dw) * 2); }
            if y % 2 == 0 {
                for x in 0..dw / 2 {
                    let sx = (x * 2 * sw / dw) & !1;
                    *u_at.add(y / 2 * dw / 2 + x) = *r.add(sx * 2 + 1);
                    *v_at.add(y / 2 * dw / 2 + x) = *r.add(sx * 2 + 3);
                }
            }
        }
    } else {
        // RGB32, blue first: to BT.601 limited, as Android cameras speak
        for y in 0..dh {
            let (_, sy) = at(0, y);
            let r = row(sy);
            for x in 0..dw {
                let p = r.add((x * sw / dw) * 4);
                let (b, g, rr) = (*p as i32, *p.add(1) as i32, *p.add(2) as i32);
                *y_at.add(y * dw + x) = (16 + (66 * rr + 129 * g + 25 * b + 128) / 256).clamp(0, 255) as u8;
                if x % 2 == 0 && y % 2 == 0 {
                    *u_at.add(y / 2 * dw / 2 + x / 2) = (128 + (-38 * rr - 74 * g + 112 * b + 128) / 256).clamp(0, 255) as u8;
                    *v_at.add(y / 2 * dw / 2 + x / 2) = (128 + (112 * rr - 94 * g - 18 * b + 128) / 256).clamp(0, 255) as u8;
                }
            }
        }
    }
    Some((dw, dh))
}

unsafe extern "system" fn capture(a: *mut std::ffi::c_void) -> u32 {
    let end = (*(a as *const In)).end;
    let mem = MEM;
    let mut ok = false;
    if let Some(m) = mf() {
        (m.co_init)(0, 0);
        let dev = first_device(m);
        if !dev.is_null() {
            // IMFActivate::ActivateObject(IID_IMFMediaSource)
            let iid = guid(0x279a808d, 0xaec7, 0x40c8, [0x9c, 0x6b, 0xa6, 0xb4, 0x92, 0xc7, 0x8a, 0x66]);
            let mut source: Com = std::ptr::null_mut();
            let f: unsafe extern "system" fn(Com, *const Guid, *mut Com) -> i32 = std::mem::transmute(call(dev, 33));
            if f(dev, &iid, &mut source) >= 0 && !source.is_null() {
                let mut reader: Com = std::ptr::null_mut();
                if (m.create_reader)(source, std::ptr::null_mut(), &mut reader) >= 0 && !reader.is_null() {
                    if let Some(mut kind) = negotiate(m, reader) {
                        ok = true;
                        if STEP.load(SeqCst) == 1 { STEP.store(2, SeqCst); }
                        let mut which = 0usize;
                        loop {
                            if WaitForSingleObject(end, 0) == 0 { break; }
                            let (mut stream, mut flags, mut at) = (0u32, 0u32, 0i64);
                            let mut sample: Com = std::ptr::null_mut();
                            let read: unsafe extern "system" fn(Com, u32, u32, *mut u32, *mut u32, *mut i64, *mut Com) -> i32 = std::mem::transmute(call(reader, 9));
                            let hr = read(reader, 0xffff_fffc, 0, &mut stream, &mut flags, &mut at, &mut sample);
                            if hr < 0 || flags & 0x3 != 0 { break; } // an error, or the end
                            if flags & 0x20 != 0 {
                                // the type changed under us: ask what it is now
                                let mut now: Com = std::ptr::null_mut();
                                let g: unsafe extern "system" fn(Com, u32, *mut Com) -> i32 = std::mem::transmute(call(reader, 6));
                                if g(reader, 0xffff_fffc, &mut now) >= 0 {
                                    if let Some(k) = kind_of(now) { kind = k; }
                                    release(now);
                                }
                            }
                            if !sample.is_null() {
                                let mut buf: Com = std::ptr::null_mut();
                                let conv: unsafe extern "system" fn(Com, *mut Com) -> i32 = std::mem::transmute(call(sample, 41));
                                if conv(sample, &mut buf) >= 0 && !buf.is_null() {
                                    let (mut p, mut most, mut len) = (std::ptr::null_mut::<u8>(), 0u32, 0u32);
                                    let lock: unsafe extern "system" fn(Com, *mut *mut u8, *mut u32, *mut u32) -> i32 = std::mem::transmute(call(buf, 3));
                                    if lock(buf, &mut p, &mut most, &mut len) >= 0 && !p.is_null() {
                                        let dst = (mem + HEAD_AT + which * FRAME) as *mut u8;
                                        if let Some((w, h)) = convert(p, len as usize, kind, dst) {
                                            SHAPE.store((w as u64) | (h as u64) << 16 | (which as u64) << 32, SeqCst);
                                            SEQ.fetch_add(1, SeqCst);
                                            which ^= 1;
                                        }
                                        let unlock: unsafe extern "system" fn(Com) -> i32 = std::mem::transmute(call(buf, 4));
                                        unlock(buf);
                                    }
                                    release(buf);
                                }
                                release(sample);
                            }
                        }
                    }
                    release(reader);
                }
                // IMFMediaSource::Shutdown, then let go
                let shut: unsafe extern "system" fn(Com) -> i32 = std::mem::transmute(call(source, 12));
                shut(source);
                release(source);
            }
            release(dev);
        }
        (m.co_uninit)();
    }
    CloseHandle(end);
    if STEP.load(SeqCst) != 3 { STEP.store(if ok { 0 } else { 3 }, SeqCst); }
    // a reopen was asked for while this was closing
    if WANT.load(SeqCst) != 0 && STEP.load(SeqCst) == 0 { set(true); }
    0
}

/// Open or close the camera. Closing only asks; the capture thread does it
/// after the frame it waits for, and a new opening waits until it is done.
pub fn set(on: bool) {
    WANT.store(on as u32, SeqCst);
    unsafe {
        if on {
            match STEP.load(SeqCst) {
                0 | 3 => { if !open() { STEP.store(3, SeqCst); } }
                _ => {}
            }
        } else {
            match STEP.load(SeqCst) {
                1 | 2 => {
                    STEP.store(4, SeqCst);
                    if MEM != 0 { SetEvent((*(MEM as *const u8).add(2048).cast::<In>()).end); }
                }
                _ => {}
            }
        }
    }
}

/// The newest frame as I420, if it is newer than `since`: (width, height,
/// its number). Alive is false when there is no camera to be had, so no
/// indicator may claim it is on.
pub fn frame(out: &mut Vec<u8>, since: u64) -> (bool, Option<(i32, i32, u64)>) {
    match STEP.load(SeqCst) {
        1 | 4 => (true, None), // opening, or closing for a reopen
        0 if WANT.load(SeqCst) != 0 => { set(true); (STEP.load(SeqCst) != 3, None) }
        2 => unsafe {
            let seq = SEQ.load(SeqCst);
            if seq == 0 || seq == since { return (true, None); }
            let shape = SHAPE.load(SeqCst);
            let (w, h, which) = ((shape & 0xffff) as usize, (shape >> 16 & 0xffff) as usize, (shape >> 32) as usize);
            if w == 0 || h == 0 || MEM == 0 { return (true, None); }
            let n = w * h * 3 / 2;
            out.clear();
            out.resize(n, 0);
            let src = (MEM + HEAD_AT + which * FRAME) as *const u8;
            std::ptr::copy_nonoverlapping(src, out.as_mut_ptr(), n);
            // it was overwritten while being copied: take the newer one instead
            if SEQ.load(SeqCst) != seq { return frame(out, since); }
            (true, Some((w as i32, h as i32, seq)))
        },
        _ => (false, None),
    }
}
/// This process ends or hands over: the camera closes with it, now.
pub fn stop() { set(false); }
