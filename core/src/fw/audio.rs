// Some texts follow Android (Apache-2.0), see NOTICE
//! Sound. Every AudioTrack keeps its samples here. A clock eats them at the right
//! speed, mixes them, and hands the result to the host if somebody listens; nobody
//! listening makes no difference to the app, which only sees time pass.
use super::os::*;
use crate::heap::*;
use crate::natives::lang::err;
use crate::vm::*;
use std::cell::RefCell;
use std::collections::VecDeque;
use std::rc::Rc;

pub const RATE: u32 = 48000;
#[derive(PartialEq, Clone, Copy)]
enum St { Stopped, Playing, Paused, Draining }
/// Samples that are all there, one or two for each moment. Several tracks can play them at the same time.
#[derive(Clone, Default)]
pub struct Pcm { pub ch: usize, pub v: Vec<i16> }
impl Pcm {
    fn len(&self) -> usize { self.v.len() / self.ch.max(1) }
    fn get(&self, i: usize) -> Option<[i16; 2]> { if self.ch == 1 { self.v.get(i).map(|v| [*v, *v]) } else { self.v.get(i * 2..i * 2 + 2).map(|v| [v[0], v[1]]) } }
}
pub struct Track {
    rate: u32, own_rate: u32, ch: u32, fmt: u32, cap: usize, st: St,
    q: VecDeque<[i16; 2]>, // stream mode
    fixed: Option<Rc<Pcm>>, // static mode
    at: usize, loops: (usize, usize, i32),
    part: f64, last: [i16; 2], before: [i16; 2], pos: u64, written: u64, vol: [f32; 2], under: u32, dry: bool,
    marker: u32, period: u32, peer: u32, params: u32,
    kind: usize, /* how loud each side was at last: what changes does so within a moment, or it would crack */ loud: Option<[f32; 2]>,
    session: u32, chain: Option<Box<super::effects::Chain>>,
}
/// A recording (Tahap 4a): the host microphone at 48 kHz stereo lands in `q`
/// while `on`, and read() resamples it to what the app asked for.
#[allow(dead_code)] // session/dir/field are kept for the getters that may come
pub struct Rec {
    rate: u32, ch: u32, fmt: u32, cap: usize, on: bool,
    q: VecDeque<[i16; 2]>, // 48 kHz stereo, as captured
    part: f64, last: [i16; 2], before: [i16; 2], have: bool, pos: u64,
    marker: u32, period: u32, peer: u32, session: u32, device: i32, dir: i32, field: f32,
}
impl Rec {
    /// One frame as the app wants it: mono is the average of the two sides.
    fn frame(&self, v: [i16; 2]) -> [i16; 2] { if self.ch == 1 { let m = ((v[0] as i32 + v[1] as i32) / 2) as i16; [m, m] } else { v } }
    /// Make up to `want` frames at the app's rate out of the captured ones.
    /// Fewer come back when the microphone has not said that much yet.
    fn emit(&mut self, want: usize, out: &mut Vec<[i16; 2]>) {
        let step = RATE as f64 / self.rate as f64;
        while out.len() < want {
            if !self.have {
                match self.q.front() { Some(v) => { self.before = *v; self.last = *v; self.have = true; self.part = 0.; } None => break }
            }
            // how many captured frames the next frame needs
            if (self.part + step).floor() as usize > self.q.len() { break; }
            self.part += step;
            while self.part >= 1. {
                match self.q.pop_front() {
                    Some(v) => { self.before = self.last; self.last = v; self.part -= 1.; }
                    None => { self.part = 0.; break; }
                }
            }
            let f = if step == 1. { 1. } else { self.part as f32 };
            let v = std::array::from_fn(|c| { let (b, l) = (self.before[c] as f32, self.last[c] as f32); (b + (l - b) * f).clamp(-32768., 32767.) as i16 });
            out.push(self.frame(v));
            self.pos += 1;
        }
    }
    /// How many captured frames to keep at most: the app's buffer, or a second.
    fn keep(&self) -> usize { (self.cap as u64 * RATE as u64 / self.rate as u64).max(RATE as u64) as usize }
}
#[derive(Default)]
pub struct Audio { pub effects: super::effects::Effects, tracks: Vec<Rc<RefCell<Track>>>, recs: Vec<Rc<RefCell<Rec>>>, /* the host microphone is open for us; it failed and stays shut until the next startRecording */ mic_on: bool, mic_dead: bool, mic_buf: Vec<i16>, at: u64, session: u32, out: Vec<i16>, /* how loud each kind of sound is: 0 to 1 */ levels: Option<[f32; 12]> }
impl Audio {
    /// The file with the volumes is another one.
    pub fn again(&mut self) { self.levels = None; }
}
/// Steps of each kind, as in java/tinydroid/Loud.java
const MOST: [f32; 12] = [5., 7., 7., 15., 7., 7., 15., 7., 15., 15., 15., 15.];
const MUSIC: usize = 3;
fn levels(vm: &mut Vm) -> [f32; 12] {
    let mut l = [1.; 12];
    if let Some(b) = vm.ext.files.slurp("/data/system/volume") {
        for (i, w) in String::from_utf8_lossy(&b).split_whitespace().take(12).enumerate() { if let Ok(n) = w.parse::<f32>() { let x = (n / MOST[i]).clamp(0., 1.); l[i] = x * x; } }
    }
    l
}
/// Which kind of sound this is for: the numbers of AudioManager.STREAM_*
fn kind(vm: &Vm, attrs: Ref) -> usize {
    if attrs == 0 { return MUSIC; }
    match vm.get_field(attrs, "mUsage") as i32 { 2 => 0, 3 => 8, 4 => 4, 5 | 7..=10 => 5, 6 => 2, 11 => 10, 13 => 1, 16 => 11, _ => MUSIC }
}

fn tr(h: u64) -> &'static Rc<RefCell<Track>> { unsafe { &*(h as usize as *const Rc<RefCell<Track>>) } }
fn of(vm: &Vm, a: A) -> Option<Rc<RefCell<Track>>> { let h = vm.get_field(a.r(0), "mNativeTrackInJavaObj"); if h == 0 { None } else { Some(tr(h).clone()) } }
fn size(fmt: u32) -> usize { match fmt { 3 => 1, 4 => 4, _ => 2 } }
impl Track {
    fn frame(&self) -> usize { self.ch as usize * size(self.fmt) }
    /// Turn raw samples into 16-bit stereo.
    fn conv(&self, d: &[u8], out: &mut dyn FnMut([i16; 2])) {
        let (n, s) = (self.ch as usize, size(self.fmt));
        let get = |p: usize| -> i16 { match self.fmt { 3 => (d[p] as i16 - 128) << 8, 4 => (f32::from_le_bytes(d[p..p + 4].try_into().unwrap()).clamp(-1., 1.) * 32767.) as i16, _ => i16::from_le_bytes([d[p], d[p + 1]]) } };
        for f in 0..d.len() / (n * s) { let l = get(f * n * s); out([l, if n > 1 { get(f * n * s + s) } else { l }]); }
    }
    fn next(&mut self) -> Option<[i16; 2]> {
        match &self.fixed {
            None => self.q.pop_front(),
            Some(d) => {
                if self.loops.2 != 0 && self.at >= self.loops.1 && self.loops.1 > self.loops.0 { self.at = self.loops.0; if self.loops.2 > 0 { self.loops.2 -= 1; } }
                let v = d.get(self.at);
                if v.is_some() { self.at += 1; }
                v
            }
        }
    }
}
/// Let time pass: `n` frames of output are due since last time.
fn advance(vm: &mut Vm) {
    let now = vm.host.now();
    if vm.ext.fw.audio.levels.is_none() && !vm.ext.fw.audio.tracks.is_empty() { let l = levels(vm); vm.ext.fw.audio.levels = Some(l); }
    let au = &mut vm.ext.fw.audio;
    if !au.tracks.iter().any(|t| matches!(t.borrow().st, St::Playing | St::Draining)) { au.at = now; return; }
    // after a pause of the whole machine nothing is caught up
    if now - au.at > 1_000_000_000 { au.at = now - 100_000_000; }
    let n = ((now - au.at) as u128 * RATE as u128 / 1_000_000_000) as usize;
    if n == 0 { return; }
    au.at += n as u64 * 1_000_000_000 / RATE as u64;
    let mut mix = vec![0i32; n * 2];
    let mut say: Vec<(u32, i32)> = vec![];
    let levels = au.levels.unwrap_or([1.; 12]);
    let fx = au.effects.any();
    for t in &au.tracks {
        let mut t = t.borrow_mut();
        if !matches!(t.st, St::Playing | St::Draining) { continue; }
        let step = t.rate as f64 / RATE as f64;
        if fx { let s = t.session; au.effects.chain(s, &mut t.chain); } else { t.chain = None; }
        let p0 = t.pos;
        let goal = t.vol.map(|v| v * levels[t.kind]);
        let mut vol = t.loud.replace(goal).unwrap_or(goal);
        let turn = [(goal[0] - vol[0]) / n as f32, (goal[1] - vol[1]) / n as f32];
        for k in 0..n {
            vol[0] += turn[0]; vol[1] += turn[1];
            t.part += step;
            while t.part >= 1. {
                match t.next() {
                    Some(v) => { t.before = t.last; t.last = v; t.pos += 1; t.part -= 1.; t.dry = false; }
                    None => {
                        t.part = 0.; t.last = [0, 0]; t.before = [0, 0];
                        if t.st == St::Draining || t.fixed.is_some() { t.st = St::Stopped; say.push((t.peer, 7)); } else if !t.dry { t.dry = true; t.under += 1; }
                        break;
                    }
                }
            }
            // between two samples lies a straight line; at the rate of the output there is nothing between them
            if t.chain.is_some() {
                let f = if step == 1. { 1. } else { t.part as f32 };
                let (b, l) = (t.before, t.last);
                let v = t.chain.as_mut().unwrap().pass(std::array::from_fn(|c| b[c] as f32 + (l[c] as f32 - b[c] as f32) * f));
                for c in 0..2 { mix[k * 2 + c] += (v[c] * vol[c]) as i32; }
            }
            else if step == 1. { mix[k * 2] += (t.last[0] as f32 * vol[0]) as i32; mix[k * 2 + 1] += (t.last[1] as f32 * vol[1]) as i32; }
            else { let f = t.part as f32; for c in 0..2 { let (a, b) = (t.before[c] as f32, t.last[c] as f32); mix[k * 2 + c] += ((a + (b - a) * f) * vol[c]) as i32; } }
            if t.st == St::Stopped { break; }
        }
        let p1 = t.pos;
        if t.marker != 0 && p0 < t.marker as u64 && p1 >= t.marker as u64 { say.push((t.peer, 3)); }
        if t.period != 0 && p0 / t.period as u64 != p1 / t.period as u64 { say.push((t.peer, 4)); }
    }
    if vm.host.listening() {
        au.out.clear();
        au.out.extend(mix.iter().map(|v| (*v).clamp(-32768, 32767) as i16));
        let o = std::mem::take(&mut au.out);
        vm.host.audio(&o);
        vm.ext.fw.audio.out = o;
    }
    for (p, what) in say {
        // tell the track's own event handler
        let l = vm.ext.fw.main_looper;
        if l == 0 || p == 0 { continue; }
        let g = vm.globals[p as usize];
        let g2 = vm.global(g);
        vm.ext.fw.loopers[l as usize].cbs.push_back(Cb::Call(g2, "Landroid/media/AudioTrack;", "postEventFromNative(Ljava/lang/Object;IIILjava/lang/Object;)V", vec![what as u32, 0, 0, 0]));
        wake_looper(vm, l);
    }
}
/// Open or close the host microphone, and say so where somebody can see it:
/// the dot in the status bar, and the host window through `mic 1` / `mic 0`.
/// Only start/stop is logged, never what was heard.
fn mic_switch(vm: &mut Vm, on: bool) {
    if vm.ext.fw.audio.mic_on == on { return; }
    vm.ext.fw.audio.mic_on = on;
    vm.host.mic(on);
    vm.ext.fw.cmds.push(if on { "mic 1".into() } else { "mic 0".into() });
    vm.ext.fw.ui.mic = on;
    super::sysui::damage_bar(vm);
    vm.log(4, "mic", if on { "microphone on" } else { "microphone off" });
}
fn rec_any_on(vm: &Vm) -> bool { vm.ext.fw.audio.recs.iter().any(|r| r.borrow().on) }
/// The microphone follows the recordings: first start opens it, last
/// stop/release closes it.
fn mic_follow(vm: &mut Vm) {
    let on = rec_any_on(vm);
    if on && !vm.ext.fw.audio.mic_on && !vm.ext.fw.audio.mic_dead { mic_switch(vm, true); }
    if !on && vm.ext.fw.audio.mic_on { mic_switch(vm, false); }
}
/// Take what the microphone heard and give it to every recording that is on.
/// If capture is not there any more, the indicator goes off with it.
fn capture(vm: &mut Vm) {
    mic_follow(vm);
    if !vm.ext.fw.audio.mic_on { return; }
    let mut buf = std::mem::take(&mut vm.ext.fw.audio.mic_buf);
    buf.clear();
    let alive = vm.host.mic_pcm(&mut buf);
    if !alive {
        vm.ext.fw.audio.mic_buf = buf;
        vm.ext.fw.audio.mic_dead = true;
        mic_switch(vm, false);
        return;
    }
    if !buf.is_empty() {
        let recs: Vec<_> = vm.ext.fw.audio.recs.iter().filter(|r| r.borrow().on).cloned().collect();
        for r in recs {
            let mut r = r.borrow_mut();
            for f in buf.chunks_exact(2) { r.q.push_back([f[0], f[1]]); }
            let keep = r.keep();
            while r.q.len() > keep { r.q.pop_front(); }
        }
    }
    vm.ext.fw.audio.mic_buf = buf;
}
/// Called by the machine; returns when it wants to be called again.
pub fn tick(vm: &mut Vm) -> u64 {
    if vm.ext.fw.audio.tracks.is_empty() && vm.ext.fw.audio.recs.is_empty() { return u64::MAX; }
    advance(vm);
    capture(vm);
    if vm.ext.fw.audio.tracks.iter().any(|t| matches!(t.borrow().st, St::Playing | St::Draining)) || rec_any_on(vm) { 10_000_000 } else { u64::MAX }
}
fn rec_of(vm: &Vm, a: A) -> Option<Rc<RefCell<Rec>>> { let h = vm.get_field(a.r(0), "mNativeRecorderInJavaObj"); if h == 0 { None } else { Some(unsafe { &*(h as usize as *const Rc<RefCell<Rec>>) }.clone()) } }
/// Tell a recording's own event handler (marker 2, new position 3, as in AudioRecord).
fn rec_say(vm: &mut Vm, peer: u32, what: i32) {
    let l = vm.ext.fw.main_looper;
    if l == 0 || peer == 0 { return; }
    let g = vm.globals[peer as usize];
    let g2 = vm.global(g);
    vm.ext.fw.loopers[l as usize].cbs.push_back(Cb::Call(g2, "Landroid/media/AudioRecord;", "postEventFromNative(Ljava/lang/Object;IIILjava/lang/Object;)V", vec![what as u32, 0, 0, 0]));
    wake_looper(vm, l);
}
/// Copy recorded samples out; `size` is in the units of the array kind:
/// 0 byte, 1 short, 2 float, 3 direct buffer (bytes). Returns units taken
/// (negative: an AudioRecord error), or waits for the microphone to say more.
fn read(vm: &mut Vm, a: A, dst: &dyn Fn(&Vm) -> *mut u8, units: usize, block: bool, kind: u8) -> Result<i64, Trap> {
    vm.hurry(-16);
    let r = match rec_of(vm, a) { Some(r) => r, None => {
        // released while this one waited: then what it already has is the answer
        let th = vm.t();
        if th.nstate != 0 { th.wake_at = u64::MAX; return Ok(th.saved as i64); }
        return Ok(-3);
    } };
    capture(vm);
    let th = vm.t();
    if th.nstate == 0 { th.nstate = 1; th.saved = 0; }
    let done_units = th.saved as usize;
    let (frames, frame_units, on, rate, p0, peer, marker, period) = {
        let mut x = r.borrow_mut();
        let fu = match kind { 0 | 3 => x.ch as usize * size(x.fmt), _ => x.ch as usize };
        let want = (units / fu).saturating_sub(done_units / fu);
        let p0 = x.pos;
        let mut frames = Vec::new();
        if x.on { x.emit(want, &mut frames); }
        (frames, fu, x.on, x.rate, p0, x.peer, x.marker, x.period)
    };
    if !frames.is_empty() {
        let (ch, fmt) = { let x = r.borrow(); (x.ch as usize, x.fmt) };
        let base = unsafe { dst(vm).add(match kind { 0 | 3 => done_units, 1 => done_units * 2, _ => done_units * 4 }) };
        for (i, f) in frames.iter().enumerate() {
            for c in 0..ch {
                let v = if c < 2 { f[c] } else { 0 };
                unsafe {
                    match kind {
                        0 | 3 => { let p = base.add((i * ch + c) * size(fmt)); match fmt { 3 => *p = ((v >> 8) + 128) as u8, 4 => std::ptr::copy_nonoverlapping((v as f32 / 32768.).to_le_bytes().as_ptr(), p, 4), _ => std::ptr::copy_nonoverlapping(v.to_le_bytes().as_ptr(), p, 2) } }
                        1 => std::ptr::copy_nonoverlapping(v.to_le_bytes().as_ptr(), base.add((i * ch + c) * 2), 2),
                        _ => std::ptr::copy_nonoverlapping((v as f32 / 32768.).to_le_bytes().as_ptr(), base.add((i * ch + c) * 4), 4),
                    }
                }
            }
        }
        th.saved += (frames.len() * frame_units) as u32;
        let p1 = p0 + frames.len() as u64;
        if marker != 0 && p0 < marker as u64 && p1 >= marker as u64 { rec_say(vm, peer, 2); }
        if period != 0 && p0 / period as u64 != p1 / period as u64 { rec_say(vm, peer, 3); }
    }
    let saved = th.saved as i64;
    if th.saved as usize >= units / frame_units * frame_units || !block { th.wake_at = u64::MAX; return Ok(saved); }
    if !on { th.wake_at = u64::MAX; return Ok(if saved > 0 { saved } else { -3 }); }
    if vm.ext.fw.audio.mic_dead || !vm.ext.fw.audio.mic_on { th.wake_at = u64::MAX; return Ok(if saved > 0 { saved } else { -6 }); }
    // sleep until a good part of the rest has been said, at most 20 ms
    let missing = (units / frame_units).saturating_sub(th.saved as usize / frame_units) as u64;
    th.wake_at = vm.host.now() + (missing * 1_000_000_000 / rate as u64).clamp(1_000_000, 20_000_000);
    Err(Trap::Block(Wait::Sleep))
}
/// Copy samples in; `n` bytes at `p`. Returns bytes taken, or waits for room.
fn write(vm: &mut Vm, a: A, bytes: &dyn Fn(&Vm) -> *const u8, n: usize, block: bool) -> Result<usize, Trap> {
    vm.hurry(-16);
    let t = match of(vm, a) { Some(t) => t, None => {
        // released while this one waited for room: then it is just over
        let th = vm.t();
        if th.nstate != 0 { th.wake_at = u64::MAX; return Ok(th.saved as usize); }
        return Err(Trap::New("Ljava/lang/IllegalStateException;", "Unable to retrieve AudioTrack pointer for write()".into()));
    } };
    advance(vm);
    let d = unsafe { std::slice::from_raw_parts(bytes(vm), n) };
    let th = vm.t();
    if th.nstate == 0 { th.nstate = 1; th.saved = 0; }
    let mut x = t.borrow_mut();
    let x = &mut *x;
    let fb = x.frame();
    if x.fixed.is_some() {
        let mut v = Vec::with_capacity(n / fb * 2);
        x.conv(&d[..n / fb * fb], &mut |f| v.extend(f));
        v.truncate(x.cap.saturating_mul(2));
        let f = Rc::make_mut(x.fixed.as_mut().unwrap());
        let k = v.len().min(f.v.len());
        f.v[..k].copy_from_slice(&v[..k]);
        f.v.extend_from_slice(&v[k..]);
        return Ok(n / fb * fb);
    }
    let done = th.saved as usize;
    let k = x.cap.saturating_sub(x.q.len()).min((n - done) / fb);
    let mut v = std::mem::take(&mut x.q);
    x.conv(&d[done..done + k * fb], &mut |f| v.push_back(f));
    x.q = v;
    x.written += k as u64;
    th.saved += (k * fb) as u32;
    let left = (n - done) / fb - k;
    if left == 0 || !block || x.st != St::Playing { th.wake_at = u64::MAX; return Ok(done + k * fb); }
    // sleep until a good part of the rest fits, and look now and then whether the track is still there
    let need = left.min(x.cap / 4).max(1) as u64;
    th.wake_at = vm.host.now() + (need * 1_000_000_000 / x.rate as u64).min(200_000_000);
    Err(Trap::Block(Wait::Sleep))
}
pub fn register(n: &mut Nats) {
    n.class("Landroid/media/AudioSystem;");
    n.n("native_get_FCC_8", |_, _| Ok(8));
    n.n("getPrimaryOutputSamplingRate", |_, _| Ok(RATE as u64));
    n.n("getPrimaryOutputFrameCount", |_, _| Ok(480));
    n.n("getMinSampleRate", |_, _| Ok(4000));
    n.n("getMaxSampleRate", |_, _| Ok(192000));
    n.n("getOutputLatency", |_, _| Ok(20));
    // is something of this kind to be heard?
    n.n("isStreamActive", |vm, a| { let k = a.i(0) as usize; Ok(vm.ext.fw.audio.tracks.iter().any(|t| { let t = t.borrow(); t.kind == k && !t.dry && matches!(t.st, St::Playing | St::Draining) }) as u64) });
    n.n("newAudioSessionId", |vm, _| { vm.ext.fw.audio.session += 8; Ok(vm.ext.fw.audio.session as u64) });

    n.class("Landroid/media/AudioTrack;");
    n.n("native_get_output_sample_rate", |_, _| Ok(RATE as u64));
    n.n("native_get_min_buff_size", |_, a| {
        let (r, c, f) = (a.i(0), a.i(1), a.u(2));
        if !(4000..=192000).contains(&r) || !matches!(f, 2 | 3 | 4) || !(1..=8).contains(&c) { return Ok(-1i64 as u64); }
        Ok((r as usize / 25 * c as usize * size(f)) as u64)
    });
    n.n("native_is_direct_output_supported", |_, _| Ok(0));
    n.n("native_setup", |vm, a| {
        // this, weak this, attributes, int[] rate, channel mask, index mask, format, bytes, mode, int[] session, track J, offload...
        let r = vm.heap.r32(a.r(3), 8);
        let r = if r == 0 { RATE } else { r };
        vm.heap.w32(a.r(3), 8, r);
        let ch = if a.u(5) != 0 { a.u(5).count_ones() } else { a.u(4).count_ones() }.max(1);
        let fmt = match a.u(6) { 0 | 1 => 2, f => f };
        if !matches!(fmt, 2 | 3 | 4) { return Ok(-17i64 as u64); }
        if vm.heap.r32(a.r(9), 8) == 0 { vm.ext.fw.audio.session += 8; let s = vm.ext.fw.audio.session; vm.heap.w32(a.r(9), 8, s); }
        let peer = vm.global(a.r(1));
        let mut t = Track { rate: r, own_rate: r, ch, fmt, cap: 0, st: St::Stopped, q: VecDeque::new(), fixed: if a.i(8) == 0 { Some(Rc::new(Pcm { ch: 2, v: vec![] })) } else { None }, at: 0, loops: (0, 0, 0), part: 0., last: [0; 2], before: [0; 2], pos: 0, written: 0, vol: [1.; 2], under: 0, dry: false, marker: 0, period: 0, peer, params: 0, kind: kind(vm, a.r(2)), loud: None, session: vm.heap.r32(a.r(9), 8), chain: None };
        t.cap = (a.u(7) as usize / t.frame()).max(r as usize / 50);
        let t = Rc::new(RefCell::new(t));
        vm.ext.fw.audio.tracks.push(t.clone());
        vm.set_field(a.r(0), "mNativeTrackInJavaObj", crate::handle(t));
        Ok(0)
    });
    fn free(vm: &mut Vm, a: A) -> NRes {
        let h = vm.get_field(a.r(0), "mNativeTrackInJavaObj");
        if h == 0 { return Ok(0); }
        vm.set_field(a.r(0), "mNativeTrackInJavaObj", 0);
        let t = *unsafe { Box::from_raw(h as usize as *mut Rc<RefCell<Track>>) };
        vm.ext.fw.audio.tracks.retain(|x| !Rc::ptr_eq(x, &t));
        let p = std::mem::take(&mut t.borrow_mut().peer);
        t.borrow_mut().st = St::Stopped;
        if p != 0 { vm.drop_global(p); }
        Ok(0)
    }
    n.n("native_release", free);
    n.n("native_finalize", free);
    fn with(vm: &mut Vm, a: A, f: impl FnOnce(&mut Track) -> i64) -> NRes { advance(vm); Ok(of(vm, a).map_or(-3, |t| f(&mut t.borrow_mut())) as u64) }
    n.n("native_start", |vm, a| with(vm, a, |t| { if t.st != St::Playing { t.loud = None; } if t.st == St::Stopped { t.pos = 0; t.part = 0.; if t.fixed.as_ref().map_or(false, |f| t.at >= f.len()) { t.at = 0; } } t.st = St::Playing; 0 }));
    n.n("native_stop", |vm, a| with(vm, a, |t| { if t.fixed.is_some() { t.st = St::Stopped; t.at = 0; t.pos = 0; } else if t.st == St::Playing && !t.q.is_empty() { t.st = St::Draining; } else { t.st = St::Stopped; } 0 }));
    n.n("native_pause", |vm, a| with(vm, a, |t| { if t.st != St::Stopped { t.st = St::Paused; } 0 }));
    n.n("native_flush", |vm, a| with(vm, a, |t| { if t.st != St::Playing { t.q.clear(); t.pos = 0; t.written = 0; t.part = 0.; } 0 }));
    n.n("native_reload_static", |vm, a| with(vm, a, |t| { t.at = 0; t.pos = 0; 0 }));
    n.n("native_write_byte", |vm, a| { let r = a.r(1); let o = a.u(2) as usize; write(vm, a, &move |vm| unsafe { vm.heap.ptr(r).add(8 + o) }, a.u(3) as usize, a.z(5)).map(|n| n as u64) });
    n.n("native_write_short", |vm, a| { let r = a.r(1); let o = a.u(2) as usize; write(vm, a, &move |vm| unsafe { vm.heap.ptr(r).add(8 + o * 2) }, a.u(3) as usize * 2, a.z(5)).map(|n| n as u64 / 2) });
    n.n("native_write_float", |vm, a| { let r = a.r(1); let o = a.u(2) as usize; write(vm, a, &move |vm| unsafe { vm.heap.ptr(r).add(8 + o * 4) }, a.u(3) as usize * 4, a.z(5)).map(|n| n as u64 / 4) });
    n.n("native_write_native_bytes", |vm, a| { let r = a.r(1); let o = a.u(2) as usize; if vm.get_field(r, "address") == 0 { return err("Ljava/lang/IllegalArgumentException;", "ByteBuffer is not direct"); } write(vm, a, &move |vm| (vm.get_field(r, "address") as usize + o) as *const u8, a.u(3) as usize, a.z(5)).map(|n| n as u64) });
    n.n("native_get_buffer_size_frames", |vm, a| with(vm, a, |t| t.cap as i64));
    n.n("native_get_buffer_capacity_frames", |vm, a| with(vm, a, |t| t.cap as i64));
    n.n("native_set_buffer_size_frames", |vm, a| with(vm, a, |t| { t.cap = (a.i(1).max(1) as usize).clamp(t.own_rate as usize / 100, t.cap.max(t.own_rate as usize / 100)); t.cap as i64 }));
    n.n("native_setVolume", |vm, a| with(vm, a, |t| { t.vol = [a.f(1).clamp(0., 1.), a.f(2).clamp(0., 1.)]; 0 }));
    n.n("native_set_playback_rate", |vm, a| with(vm, a, |t| { if !(4000..=384000).contains(&a.i(1)) { return -2; } t.rate = a.u(1); 0 }));
    n.n("native_get_playback_rate", |vm, a| with(vm, a, |t| t.rate as i64));
    n.n("native_set_playback_params", |vm, a| {
        // speed changes the pitch too: samples just go by quicker
        let s = f32::from_bits(vm.get_field(a.r(1), "mSpeed") as u32);
        let set = vm.get_field(a.r(1), "mSet") as u32;
        let g = vm.global(a.r(1));
        let old = of(vm, a).map_or(0, |t| { let mut t = t.borrow_mut(); if set & 1 != 0 && s > 0. { t.rate = ((t.own_rate as f32 * s) as u32).max(1); } std::mem::replace(&mut t.params, g) });
        if old != 0 { vm.drop_global(old); }
        Ok(0)
    });
    n.n("native_get_playback_params", |vm, a| {
        let g = of(vm, a).map_or(0, |t| t.borrow().params);
        if g != 0 { return Ok(vm.globals[g as usize] as u64); }
        let c = vm.boot("Landroid/media/PlaybackParams;");
        let o = vm.heap.new_obj(c);
        for (k, v) in [("mSet", 7u64), ("mSpeed", 1f32.to_bits() as u64), ("mPitch", 1f32.to_bits() as u64)] { vm.set_field(o, k, v); }
        Ok(o as u64)
    });
    n.n("native_set_marker_pos", |vm, a| with(vm, a, |t| { t.marker = a.u(1); 0 }));
    n.n("native_get_marker_pos", |vm, a| with(vm, a, |t| t.marker as i64));
    n.n("native_set_pos_update_period", |vm, a| with(vm, a, |t| { t.period = a.u(1); 0 }));
    n.n("native_get_pos_update_period", |vm, a| with(vm, a, |t| t.period as i64));
    n.n("native_set_position", |vm, a| with(vm, a, |t| { t.at = a.u(1) as usize; t.pos = a.u(1) as u64; 0 }));
    n.n("native_get_position", |vm, a| with(vm, a, |t| t.pos as u32 as i64));
    n.n("native_set_loop", |vm, a| with(vm, a, |t| { t.loops = (a.u(1) as usize, a.u(2) as usize, a.i(3)); 0 }));
    n.n("native_get_latency", |vm, a| with(vm, a, |t| 20 + (t.cap as i64 * 1000 / t.rate as i64)));
    n.n("native_get_underrun_count", |vm, a| with(vm, a, |t| t.under as i64));
    n.n("native_get_timestamp", |vm, a| {
        advance(vm);
        let t = match of(vm, a) { Some(t) => t, None => return Ok(-3i64 as u64) };
        if t.borrow().pos == 0 || t.borrow().st == St::Stopped { return Ok(-7i64 as u64); }
        let (p, at) = (t.borrow().pos, vm.ext.fw.audio.at);
        for (i, v) in [p, at].into_iter().enumerate() { vm.heap.w32(a.r(1), 8 + i as u32 * 8, v as u32); vm.heap.w32(a.r(1), 12 + i as u32 * 8, (v >> 32) as u32); }
        Ok(0)
    });
    n.n("native_setOutputDevice", |_, _| Ok(1));
    n.n("native_getPortId", |_, _| Ok(1));

    // Recording (Tahap 4a): the Windows microphone, lent to AudioRecord.
    // Signatures as in the framework image (classes2.dex, AudioRecord).
    n.class("Landroid/media/AudioRecord;");
    n.n("native_get_min_buff_size", |_, a| { let b = match a.i(2) { 3 => 1, 2 => 2, 4 => 4, _ => return Ok(-2i32 as u32 as u64) }; if !(4000..=192_000).contains(&a.i(0)) { return Ok(-2i32 as u32 as u64); } Ok(((a.i(0) / 25).max(256) * a.i(1).max(1) * b) as u64) });
    n.n("native_setup", |vm, a| {
        // this, weak this, attributes, int[] rate, channel mask, index mask, format, bytes, int[] session, op package, native object
        // No permission or no microphone: fail as when the microphone is taken (-20).
        let pkg = vm.ext.fw.pkg.clone();
        let granted = !pkg.is_empty() && vm.ext.files.slurp(&format!("/data/system/grants/{pkg}")).map_or(false, |b| String::from_utf8_lossy(&b).lines().any(|l| l.trim() == "android.permission.RECORD_AUDIO"));
        if !granted || !vm.host.has_mic() { return Ok(-20i32 as u32 as u64); }
        let r = vm.heap.r32(a.r(3), 8);
        let r = if r == 0 { RATE } else { r };
        if !(4000..=192000).contains(&r) { return Ok(-20i32 as u32 as u64); }
        vm.heap.w32(a.r(3), 8, r);
        let ch = if a.u(5) != 0 { a.u(5).count_ones() } else { a.u(4).count_ones() };
        if ch == 0 || ch > 8 { return Ok(-17i32 as u32 as u64); }
        let fmt = match a.u(6) { 0 | 1 => 2, f => f };
        if !matches!(fmt, 2 | 3 | 4) { return Ok(-18i32 as u32 as u64); }
        if a.u(7) == 0 { return Ok(-16i32 as u32 as u64); }
        if vm.heap.r32(a.r(8), 8) == 0 { vm.ext.fw.audio.session += 8; let s = vm.ext.fw.audio.session; vm.heap.w32(a.r(8), 8, s); }
        let peer = vm.global(a.r(1));
        let cap = (a.u(7) as usize / (ch as usize * size(fmt))).max(r as usize / 50);
        let rec = Rc::new(RefCell::new(Rec { rate: r, ch, fmt, cap, on: false, q: VecDeque::new(), part: 0., last: [0; 2], before: [0; 2], have: false, pos: 0, marker: 0, period: 0, peer, session: vm.heap.r32(a.r(8), 8), device: 2, dir: 0, field: 0. }));
        vm.ext.fw.audio.recs.push(rec.clone());
        vm.set_field(a.r(0), "mNativeRecorderInJavaObj", crate::handle(rec));
        Ok(0)
    });
    fn rec_free(vm: &mut Vm, a: A) -> NRes {
        let h = vm.get_field(a.r(0), "mNativeRecorderInJavaObj");
        if h == 0 { return Ok(0); }
        vm.set_field(a.r(0), "mNativeRecorderInJavaObj", 0);
        let r = *unsafe { Box::from_raw(h as usize as *mut Rc<RefCell<Rec>>) };
        vm.ext.fw.audio.recs.retain(|x| !Rc::ptr_eq(x, &r));
        let p = std::mem::take(&mut r.borrow_mut().peer);
        r.borrow_mut().on = false;
        r.borrow_mut().q.clear();
        if p != 0 { vm.drop_global(p); }
        mic_follow(vm);
        Ok(0)
    }
    n.n("native_release", rec_free);
    n.n("native_finalize", rec_free);
    n.n("native_start", |vm, a| {
        let r = match rec_of(vm, a) { Some(r) => r, None => return Ok(-3i32 as u32 as u64) };
        if !vm.host.has_mic() { return Ok(-20i32 as u32 as u64); }
        { let mut x = r.borrow_mut(); if !x.on { x.on = true; x.q.clear(); x.part = 0.; x.have = false; x.pos = 0; } }
        // a new recording may try the microphone again after a failure
        if !vm.ext.fw.audio.mic_on { vm.ext.fw.audio.mic_dead = false; }
        mic_follow(vm);
        Ok(0)
    });
    n.n("native_stop", |vm, a| {
        if let Some(r) = rec_of(vm, a) { let mut x = r.borrow_mut(); x.on = false; x.q.clear(); }
        mic_follow(vm);
        Ok(0)
    });
    n.n("native_read_in_byte_array", |vm, a| { let r = a.r(1); let o = a.u(2) as usize; read(vm, a, &move |vm| unsafe { vm.heap.ptr(r).add(8 + o) }, a.u(3) as usize, a.z(4), 0).map(|n| n as u64) });
    n.n("native_read_in_short_array", |vm, a| { let r = a.r(1); let o = a.u(2) as usize; read(vm, a, &move |vm| unsafe { vm.heap.ptr(r).add(8 + o * 2) }, a.u(3) as usize, a.z(4), 1).map(|n| n as u64) });
    n.n("native_read_in_float_array", |vm, a| { let r = a.r(1); let o = a.u(2) as usize; read(vm, a, &move |vm| unsafe { vm.heap.ptr(r).add(8 + o * 4) }, a.u(3) as usize, a.z(4), 2).map(|n| n as u64) });
    n.n("native_read_in_direct_buffer", |vm, a| { let r = a.r(1); if vm.get_field(r, "address") == 0 { return err("Ljava/lang/IllegalArgumentException;", "ByteBuffer is not direct"); } read(vm, a, &move |vm| (vm.get_field(r, "address") as usize + vm.get_field(r, "position") as usize) as *mut u8, a.u(2) as usize, a.z(3), 3).map(|n| n as u64) });
    fn rec_with(vm: &mut Vm, a: A, f: impl FnOnce(&mut Rec) -> i64) -> NRes { Ok(rec_of(vm, a).map_or(-3, |r| f(&mut r.borrow_mut())) as u64) }
    n.n("native_get_buffer_size_in_frames", |vm, a| rec_with(vm, a, |r| r.cap as i64));
    n.n("native_getBufferSizeInFrames", |vm, a| rec_with(vm, a, |r| r.cap as i64));
    n.n("native_set_marker_pos", |vm, a| rec_with(vm, a, |r| { r.marker = a.u(1); 0 }));
    n.n("native_get_marker_pos", |vm, a| rec_with(vm, a, |r| r.marker as i64));
    n.n("native_set_pos_update_period", |vm, a| rec_with(vm, a, |r| { r.period = a.u(1); 0 }));
    n.n("native_get_pos_update_period", |vm, a| rec_with(vm, a, |r| r.period as i64));
    n.n("native_setInputDevice", |vm, a| rec_with(vm, a, |r| { r.device = a.i(1); 1 }));
    n.n("native_getInputDevice", |vm, a| rec_with(vm, a, |r| r.device as i64));
    n.n("native_getRoutedDeviceId", |vm, a| rec_with(vm, a, |r| r.device as i64));
    n.n("native_getPortId", |_, _| Ok(2));
    n.n("native_get_timestamp", |vm, a| {
        capture(vm);
        let r = match rec_of(vm, a) { Some(r) => r, None => return Ok(-3i32 as u32 as u64) };
        let (p, on) = { let x = r.borrow(); (x.pos, x.on) };
        if p == 0 || !on { return Ok(-7i32 as u32 as u64); }
        let at = vm.host.now();
        for (i, v) in [p, at].into_iter().enumerate() { vm.heap.w32(a.r(1), 8 + i as u32 * 8, v as u32); vm.heap.w32(a.r(1), 12 + i as u32 * 8, (v >> 32) as u32); }
        Ok(0)
    });
    n.n("native_set_preferred_microphone_direction", |vm, a| rec_with(vm, a, |r| { r.dir = a.i(1); 0 }));
    n.n("native_set_preferred_microphone_field_dimension", |vm, a| rec_with(vm, a, |r| { r.field = a.f(1); 0 }));
    n.n("native_get_active_microphones", |_, _| Ok(0));
    n.n("native_get_hal_frame_count", |_, _| Ok(480));
    n.n("native_get_hal_sample_rate", |_, _| Ok(RATE as u64));
    n.n("native_enableDeviceCallback", |_, _| Ok(0));
    n.n("native_disableDeviceCallback", |_, _| Ok(0));
    n.n("native_getMetrics", |_, _| Ok(0));
}

/// A track without Java, for OpenSL ES and AAudio (a64/sound.rs)
pub struct Voice(Rc<RefCell<Track>>);
impl Voice {
    /// `fmt` as in AudioFormat: 2 for 16 bits, 3 for 8 bits, 4 for floats
    pub fn new(vm: &mut Vm, rate: u32, ch: u32, fmt: u32) -> Voice {
        advance(vm);
        let t = Rc::new(RefCell::new(Track { rate, own_rate: rate, ch: ch.max(1), fmt, cap: usize::MAX, st: St::Stopped, q: VecDeque::new(), fixed: None, at: 0, loops: (0, 0, 0), part: 0., last: [0; 2], before: [0; 2], pos: 0, written: 0, vol: [1.; 2], under: 0, dry: false, marker: 0, period: 0, peer: 0, params: 0, kind: MUSIC, loud: None, session: 0, chain: None }));
        vm.ext.fw.audio.tracks.push(t.clone());
        Voice(t)
    }
    /// Something short that is all there. `loops`: how often more, -1 for ever
    pub fn of(vm: &mut Vm, p: Rc<Pcm>, rate: u32, loops: i32) -> Voice {
        let v = Voice::new(vm, rate, p.ch as u32, 2);
        { let mut t = v.0.borrow_mut(); t.loops = (0, p.len(), loops); t.fixed = Some(p); }
        v
    }
    pub fn over(&self) -> bool { self.0.borrow().st == St::Stopped }
    pub fn loops(&self, n: i32) { self.0.borrow_mut().loops.2 = n; }
    pub fn feed(&self, vm: &mut Vm, d: &[u8]) {
        advance(vm);
        let mut t = self.0.borrow_mut();
        let (n, mut q) = (t.frame(), std::mem::take(&mut t.q));
        t.conv(&d[..d.len() / n * n], &mut |f| q.push_back(f));
        t.q = q;
        t.written += (d.len() / n) as u64;
    }
    pub fn run(&self, vm: &mut Vm, on: bool) { advance(vm); self.0.borrow_mut().st = if on { St::Playing } else { St::Paused }; }
    pub fn clear(&self, vm: &mut Vm) { advance(vm); let mut t = self.0.borrow_mut(); t.q.clear(); t.written = t.pos; }
    /// Frames that have been heard, that were given, and how often there was nothing to play
    pub fn count(&self, vm: &mut Vm) -> (u64, u64, u32) { advance(vm); let t = self.0.borrow(); (t.pos, t.written, t.under) }
    pub fn volume(&self, l: f32, r: f32) { self.0.borrow_mut().vol = [l, r]; }
    pub fn rate(&self, vm: &mut Vm, r: u32) { advance(vm); self.0.borrow_mut().rate = r; }
    pub fn close(self, vm: &mut Vm) { vm.ext.fw.audio.tracks.retain(|x| !Rc::ptr_eq(x, &self.0)); }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn rec(rate: u32, ch: u32) -> Rec { Rec { rate, ch, fmt: 2, cap: 4096, on: true, q: VecDeque::new(), part: 0., last: [0; 2], before: [0; 2], have: false, pos: 0, marker: 0, period: 0, peer: 0, session: 0, device: 2, dir: 0, field: 0. } }
    #[test]
    fn resample_down_to_16k_mono() {
        let mut r = rec(16000, 1);
        for i in 0..48 { r.q.push_back([i * 100, i * 100 + 50]); }
        let mut out = vec![];
        r.emit(16, &mut out);
        assert_eq!(out.len(), 16);
        // mono is the average; frames go forward in time
        assert!(out.windows(2).all(|w| w[1][0] > w[0][0]));
        assert_eq!(out[0][0], out[0][1]);
        assert_eq!(r.pos, 16);
    }
    #[test]
    fn resample_up_and_stereo() {
        let mut r = rec(96000, 2);
        for i in 0..10 { r.q.push_back([i * 1000, -i * 1000]); }
        let mut out = vec![];
        r.emit(12, &mut out);
        assert_eq!(out.len(), 12);
        assert!(out.windows(2).all(|w| w[1][0] >= w[0][0] && w[1][1] <= w[0][1]));
    }
    #[test]
    fn emit_waits_for_more() {
        let mut r = rec(48000, 2);
        r.q.push_back([7, -7]);
        let mut out = vec![];
        r.emit(4, &mut out);
        assert_eq!(out.len(), 1);
        assert_eq!(out[0], [7, -7]);
    }
}

/// A recording without Java, for OpenSL ES (a64/sound.rs): the same
/// microphone and resampler as AudioRecord, taken a buffer at a time.
pub struct Ear(Rc<RefCell<Rec>>);
impl Ear {
    pub fn new(vm: &mut Vm, rate: u32, ch: u32, fmt: u32) -> Ear {
        // eight seconds of queue: a voice-note callback that encodes
        // slower than real time must not lose the oldest samples to a
        // one-second cap, or the note jumps where they were dropped
        let r = Rc::new(RefCell::new(Rec { rate, ch: ch.max(1), fmt, cap: rate as usize * 8, on: false, q: VecDeque::new(), part: 0., last: [0; 2], before: [0; 2], have: false, pos: 0, marker: 0, period: 0, peer: 0, session: 0, device: 2, dir: 0, field: 0. }));
        vm.ext.fw.audio.recs.push(r.clone());
        Ear(r)
    }
    pub fn run(&self, vm: &mut Vm, on: bool) {
        { let mut x = self.0.borrow_mut(); if on && !x.on { x.q.clear(); x.part = 0.; x.have = false; } x.on = on; }
        if on && !vm.ext.fw.audio.mic_on { vm.ext.fw.audio.mic_dead = false; }
        mic_follow(vm);
    }
    pub fn on(&self) -> bool { self.0.borrow().on }
    pub fn pos(&self) -> u64 { self.0.borrow().pos }
    /// Up to `want` frames; fewer when the microphone has not said that
    /// much yet. Silence is never invented here: the caller waits.
    pub fn take(&self, vm: &mut Vm, want: usize) -> Vec<[i16; 2]> {
        capture(vm);
        let mut out = Vec::new();
        let mut x = self.0.borrow_mut();
        if x.on { x.emit(want, &mut out); }
        out
    }
    pub fn clear(&self) { let mut x = self.0.borrow_mut(); x.q.clear(); x.part = 0.; x.have = false; }
    pub fn close(self, vm: &mut Vm) {
        self.0.borrow_mut().on = false;
        vm.ext.fw.audio.recs.retain(|x| !Rc::ptr_eq(x, &self.0));
        mic_follow(vm);
    }
}
