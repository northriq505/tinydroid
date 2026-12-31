//! The microphone (Tahap 4a): eight pieces of 20 ms go round, as with the
//! speaker (sound.rs), and what they hear lands in a ring the core drains.
//! It is open only while an app records; stop closes it at once. winmm is
//! loaded with the first recording and does not cost anything before.
use super::api::*;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering::SeqCst};
const N: usize = 8;
const FRAMES: usize = 960; // 20 ms at 48 kHz
const RING: u64 = 96_000; // two seconds of stereo frames
const RING_AT: usize = 65_536;
#[repr(C)] struct Format { tag: u16, ch: u16, rate: u32, bytes: u32, align: u16, bits: u16, more: u16 }
#[repr(C)] struct Head { data: *mut u8, len: u32, rec: u32, user: usize, flags: u32, loops: u32, next: usize, res: usize }
const HEAD: u32 = std::mem::size_of::<Head>() as u32;
type Open = unsafe extern "system" fn(*mut H, u32, *const Format, usize, usize, u32) -> u32;
type Do = unsafe extern "system" fn(H, *mut Head, u32) -> u32;
type End = unsafe extern "system" fn(H) -> u32;
#[derive(Clone, Copy)]
struct In { h: H, mem: usize, data: H, end: H, open: Open, prepare: Do, add: Do, unprepare: Do, start: End, reset: End, close: End }
/// Nothing in here may lie in the heap: the capture thread uses it while pages
/// of the heap are locked, so it takes no lock and allocates nothing either.
/// 0: nobody, 1: being opened, 2: there, 3: there is none (or Windows said
/// no), 4: being closed
static STEP: AtomicU32 = AtomicU32::new(0);
/// Somebody wants it open: a stop and a start close together reopen once
/// the old capture is gone, instead of losing the new recording.
static WANT: AtomicU32 = AtomicU32::new(0);
/// Where its memory is while it is there, and how much the ring holds:
/// frames written by the capture thread, frames taken by the core.
static mut MEM: usize = 0;
static HEAD_AT: AtomicU64 = AtomicU64::new(0);
static TAIL_AT: AtomicU64 = AtomicU64::new(0);
fn head(mem: usize, i: usize) -> *mut Head { (mem + i * HEAD as usize) as *mut Head }
/// Is there a microphone at all? (Windows privacy can still say no when it
/// is opened; then capture fails and the indicator goes off.)
pub fn has() -> bool {
    let f = far("winmm.dll", c"waveInGetNumDevs");
    if f == 0 { return false; }
    let f: unsafe extern "system" fn() -> u32 = unsafe { std::mem::transmute(f) };
    unsafe { f() > 0 }
}
/// Begin to open it. False: there is nothing to do it with.
unsafe fn open() -> bool {
    let f = |n: &std::ffi::CStr| far("winmm.dll", n);
    let (o_, p, a, u, s, r, c) = (f(c"waveInOpen"), f(c"waveInPrepareHeader"), f(c"waveInAddBuffer"), f(c"waveInUnprepareHeader"), f(c"waveInStart"), f(c"waveInReset"), f(c"waveInClose"));
    if [o_, p, a, u, s, r, c].contains(&0) { return false; }
    let mem = super::page::grab(RING_AT + (RING as usize) * 4);
    if mem == 0 { return false; }
    // the first page has the heads, and behind them what `capture` needs to know
    let o = (mem + 2048) as *mut In;
    o.write(In { h: 0, mem, data: CreateEventW(0, 0, 0, std::ptr::null()), end: CreateEventW(0, 0, 0, std::ptr::null()), open: std::mem::transmute(o_), prepare: std::mem::transmute(p), add: std::mem::transmute(a), unprepare: std::mem::transmute(u), start: std::mem::transmute(s), reset: std::mem::transmute(r), close: std::mem::transmute(c) });
    HEAD_AT.store(0, SeqCst);
    TAIL_AT.store(0, SeqCst);
    MEM = mem;
    STEP.store(1, SeqCst);
    let t = CreateThread(0, 256 << 10, capture, o as *mut _, 0x1_0000, std::ptr::null_mut());
    if t != 0 { CloseHandle(t); } else { STEP.store(3, SeqCst); }
    t != 0
}
/// Opens it, hands every piece that comes in to the ring, and closes it the
/// moment nobody wants it any more.
unsafe extern "system" fn capture(a: *mut std::ffi::c_void) -> u32 {
    let o = &mut *(a as *mut In);
    let (mem, data, end) = (o.mem, o.data, o.end);
    // CALLBACK_EVENT: Windows sets `data` when a piece is full
    let ok = (o.open)(&mut o.h, u32::MAX, &Format { tag: 1, ch: 2, rate: 48000, bytes: 192_000, align: 4, bits: 16, more: 0 }, data as usize, 0, 0x0005_0000) == 0;
    if ok {
        for i in 0..N {
            let b = head(mem, i);
            (*b).data = (mem + 4096 + i * FRAMES * 4) as *mut u8;
            (*b).len = FRAMES as u32 * 4;
            (*b).rec = 0;
            (*b).flags = 0;
            (o.prepare)(o.h, b, HEAD);
            (o.add)(o.h, b, HEAD);
        }
        if STEP.load(SeqCst) == 1 { STEP.store(2, SeqCst); }
        (o.start)(o.h);
        let wait = [data, end];
        loop {
            let w = WaitForMultipleObjects(2, wait.as_ptr(), 0, 1000);
            if w == 1 { break; } // the end was asked for
            let mut any = false;
            for i in 0..N {
                let b = head(mem, i);
                if (&raw const (*b).flags).read_volatile() & 1 == 0 { continue; } // not done yet
                any = true;
                let n = ((*b).rec as usize / 4).min(FRAMES);
                if n > 0 && STEP.load(SeqCst) == 2 {
                    let at = HEAD_AT.load(SeqCst);
                    for k in 0..n {
                        let dst = (mem + RING_AT + ((at + k as u64) % RING) as usize * 4) as *mut u8;
                        std::ptr::copy_nonoverlapping((*b).data.add(k * 4), dst, 4);
                    }
                    HEAD_AT.store(at + n as u64, SeqCst);
                }
                // give the piece back for the next round
                (o.unprepare)(o.h, b, HEAD);
                (*b).len = FRAMES as u32 * 4;
                (*b).rec = 0;
                (*b).flags = 0;
                (o.prepare)(o.h, b, HEAD);
                (o.add)(o.h, b, HEAD);
            }
            if w == u32::MAX && !any && STEP.load(SeqCst) != 2 { break; }
        }
        (o.reset)(o.h);
        for i in 0..N { (o.unprepare)(o.h, head(mem, i), HEAD); }
    }
    // a device that is gone may not give its pieces back; then their memory stays, too
    if !ok || (o.close)(o.h) == 0 { VirtualFree(mem, 0, 0x8000); }
    CloseHandle(data);
    CloseHandle(end);
    if STEP.load(SeqCst) != 3 { STEP.store(if ok { 0 } else { 3 }, SeqCst); }
    0
}
/// Open or close the microphone. Closing only asks; the capture thread does
/// it at once, and a new opening waits until it is done (STEP 4).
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
                    if MEM != 0 { let o = (MEM + 2048) as *const In; SetEvent((*o).end); }
                }
                _ => {}
            }
        }
    }
}
/// What was heard since last time, as 48 kHz stereo i16 appended to `out`.
/// False: capture is not there (opening failed, or it is closing/gone).
pub fn pcm(out: &mut Vec<i16>) -> bool {
    match STEP.load(SeqCst) {
        1 | 4 => true, // opening, or closing for a reopen: it is coming
        0 if WANT.load(SeqCst) != 0 => { set(true); STEP.load(SeqCst) != 3 }
        2 => unsafe {
            let mem = MEM;
            if mem == 0 { return false; }
            let head_at = HEAD_AT.load(SeqCst);
            let mut tail = TAIL_AT.load(SeqCst);
            if head_at - tail > RING { tail = head_at - RING; } // lapped: the oldest is gone
            let n = (head_at - tail).min(48_000) as usize;
            out.reserve(n * 2);
            for k in 0..n {
                let src = (mem + RING_AT + ((tail + k as u64) % RING) as usize * 4) as *const i16;
                out.push(src.read_volatile());
                out.push(src.add(1).read_volatile());
            }
            TAIL_AT.store(tail + n as u64, SeqCst);
            true
        },
        _ => false,
    }
}
/// This process ends or hands over: the microphone closes with it, now.
pub fn stop() { set(false); }
