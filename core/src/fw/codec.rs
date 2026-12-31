//! The runtime's side of java/tinydroid/Codec.java, and the way natives of the framework's
//! media classes get there.
use super::view::*;
use crate::class::*;
use crate::gfx::paint::Bmp;
use crate::video::*;
use crate::vm::*;
use std::rc::Rc;

/// Answer a native method with the static Java method of the same name in a class of ours.
fn java(vm: &mut Vm, a: A) -> NRes { ours(vm, a, "Ltinydroid/Codec;") }
fn player(vm: &mut Vm, a: A) -> NRes { ours(vm, a, "Ltinydroid/Player;") }
fn extract(vm: &mut Vm, a: A) -> NRes { ours(vm, a, "Ltinydroid/Extract;") }
fn mux(vm: &mut Vm, a: A) -> NRes { ours(vm, a, "Ltinydroid/Muxer;") }
fn meta(vm: &mut Vm, a: A) -> NRes { ours(vm, a, "Ltinydroid/Meta;") }
pub fn ours(vm: &mut Vm, a: A, class: &str) -> NRes {
    let m = vm.cm;
    let to = match vm.ext.fw.java.get(&m) { Some(t) => *t, None => {
        let n = String::from_utf8_lossy(vm.mname(m)).into_owned();
        let d = String::from_utf8_lossy(&vm.mdesc(m)).into_owned();
        let d = if vm.mth(m).access() & ACC_STATIC != 0 { d } else { format!("({}{}", String::from_utf8_lossy(vm.cls(vm.mth(m).class).desc()), &d[1..]) };
        let c = vm.boot(class);
        let t = vm.method(c, &n, &d);
        vm.ext.fw.java.insert(m, t);
        t
    } };
    let c = vm.mth(to).class;
    let t = vm.t();
    vm.ensure_init(t, c)?;
    let n: usize = vm.mshorty(to)[1..].iter().map(|c| if matches!(c, b'J' | b'D') { 2 } else { 1 }).sum();
    let args: Vec<u32> = (0..n).map(|i| a.u(i)).collect();
    Err(Trap::call(to, &args))
}
fn dec(h: i64) -> &'static mut Decoder { unsafe { &mut *(h as usize as *mut Decoder) } }
fn pic(h: i64) -> &'static Rc<Shot> { unsafe { &*(h as usize as *const Rc<Shot>) } }
pub fn register(n: &mut Nats) {
    n.class("Landroid/media/MediaCodecList;");
    for s in ["native_init", "native_getCodecCount", "getCodecName", "getCanonicalName", "getAttributes", "getSupportedTypes", "findCodecByName", "native_getGlobalSettings", "getCodecCapabilities"] { n.n(s, java); }
    n.class("Landroid/media/MediaCodec;");
    for s in ["native_init", "native_setup", "native_finalize", "native_release", "native_reset", "native_setCallback", "native_enableOnFrameRenderedListener", "native_configure", "native_setSurface", "native_setInputSurface", "native_start", "native_stop", "native_flush",
        "native_dequeueInputBuffer", "native_queueInputBuffer", "native_dequeueOutputBuffer", "releaseOutputBuffer(IZZJ)V", "getBuffer", "getBuffers", "getImage", "getFormatNative", "getOutputFormatNative", "native_getMetrics", "getOwnCodecInfo", "getCanonicalName"] { n.n(s, java); }
    n.n("setParameters([Ljava/lang/String;[Ljava/lang/Object;)V", java);
    n.n("setVideoScalingMode", |_, _| Ok(0));

    n.class("Landroid/media/MediaPlayer;");
    n.n("native_init", |_, _| Ok(0));
    for s in ["_getAudioStreamType", "_notifyAt", "_pause", "_prepare", "_release", "_reset", "_seekTo", "_setAudioStreamType", "_setAuxEffectSendLevel", "_setDataSource(Landroid/media/MediaDataSource;)V", "_setDataSource(Ljava/io/FileDescriptor;JJ)V", "_setVideoSurface", "_setVolume", "_start", "_stop",
        "nativeSetDataSource", "native_applyVolumeShaper", "native_enableDeviceCallback", "native_finalize", "native_getMetadata", "native_getMetrics", "native_getRoutedDeviceId", "native_getVolumeShaperState", "native_invoke", "native_setMetadataFilter", "native_setOutputDevice", "native_setRetransmitEndpoint",
        "native_setup", "setParameter", "attachAuxEffect", "getAudioSessionId", "getCurrentPosition", "getDuration", "getPlaybackParams", "getSyncParams", "getVideoHeight", "getVideoWidth", "isLooping", "isPlaying", "prepareAsync", "setAudioSessionId", "setLooping(Z)V", "setNextMediaPlayer", "setPlaybackParams", "setSyncParams"] { n.n(s, player); }

    n.class("Landroid/media/MediaExtractor;");
    n.n("native_init", |_, _| Ok(0));
    for s in ["getFileFormatNative", "getTrackFormatNative", "nativeSetDataSource", "nativeSetMediaCas", "native_finalize", "native_getAudioPresentations", "native_getMetrics", "native_setup", "advance", "getCachedDuration", "getSampleCryptoInfo", "getSampleFlags", "getSampleSize", "getSampleTime",
        "getSampleTrackIndex", "getTrackCount", "hasCacheReachedEndOfStream", "readSampleData", "release", "seekTo", "selectTrack", "setDataSource(Landroid/media/MediaDataSource;)V", "setDataSource(Ljava/io/FileDescriptor;JJ)V", "unselectTrack"] { n.n(s, extract); }

    n.class("Landroid/media/MediaMuxer;");
    for s in ["nativeSetup", "nativeRelease", "nativeStart", "nativeStop", "nativeAddTrack", "nativeSetOrientationHint", "nativeSetLocation", "nativeWriteSampleData"] { n.n(s, mux); }

    n.class("Landroid/media/MediaMetadataRetriever;");
    n.n("native_init", |_, _| Ok(0));
    for s in ["_setDataSource", "setDataSource(Ljava/io/FileDescriptor;JJ)V", "nativeExtractMetadata", "getEmbeddedPicture(I)[B", "native_setup", "native_finalize", "release",
        "_getFrameAtTime", "_getFrameAtIndex", "_getImageAtIndex", "getThumbnailImageAtIndex"] { n.n(s, meta); }

    n.class("Ltinydroid/Codec;");
    n.n("open", |_, a| Ok(crate::handle(if a.u(0) == 1 { Decoder::hevc() } else { Decoder::new() })));
    n.n("fits", |_, a| { let d = dec(a.j(0)); Ok(if d.size().is_some() { 1 } else if d.bad() > 0 { -1i64 as u64 } else { 0 }) });
    n.n("close", |_, a| { unsafe { drop(Box::from_raw(dec(a.j(0)))) } Ok(0) });
    n.n("push", |_, a| { dec(a.j(0)).push(unsafe { std::slice::from_raw_parts(a.j(2) as usize as *const u8, a.u(4) as usize) }, a.j(5)); Ok(0) });
    n.n("work", |_, a| Ok(dec(a.j(0)).work(a.u(2) as usize) as u64));
    n.n("due", |_, a| Ok(dec(a.j(0)).due() as u64));
    n.n("drain", |_, a| { dec(a.j(0)).drain(); Ok(0) });
    n.n("flush", |_, a| { dec(a.j(0)).flush(); Ok(0) });
    n.n("next", |_, a| Ok(dec(a.j(0)).frame().map_or(0, crate::handle)));
    n.n("time", |_, a| Ok(pic(a.j(0)).pts as u64));
    n.n("size", |vm, a| { let f = pic(a.j(0)); let c = f.crop; Ok(vm.arr_ints(&[f.w as i32, f.h as i32, c[0] as i32, c[1] as i32, c[2] as i32, c[3] as i32]) as u64) });
    n.n("want", |_, a| { pic(a.j(0)).want(); Ok(0) });
    // as a bitmap, which holds on to the picture
    n.n("picture", |vm, a| { let f = pic(a.j(0)).clone(); f.look(); super::graphics::new_bitmap(vm, Bmp::video(f), 160, None, false) });
    n.n("free(J)V", |_, a| { unsafe { drop(Box::from_raw(a.j(0) as usize as *mut Rc<Shot>)) } Ok(0) });
    n.n("show(JLandroid/view/Surface;JI)V", |vm, a| {
        let h = vm.get_field(a.r(2), "mNativeObject") as usize;
        if h == 0 { return Ok(0); }
        let s = unsafe { &*(h as *const SurfRc) }.clone();
        let now = vm.host.now();
        // an app that looks at every picture is given the time for it
        if s.borrow().line.as_ref().is_some_and(|l| l.full(now)) { vm.t().wake_at = now + 1_000_000; return Err(Trap::Block(Wait::Sleep)); }
        // an ImageReader gets it as it is
        let turn = if s.borrow().line.is_some() { 0 } else { (a.i(5) / 90) as u8 & 3 };
        let f = pic(a.j(0));
        queue_at(vm, &s, Rc::new(Bmp::video(if turn != 0 { f.turned(turn) } else { f.clone() })), a.j(3));
        Ok(0)
    });
    n.n("beat", |vm, a| Ok(super::pulse::near(vm, a.j(0).max(0) as u64)));
    n.n("every", |vm, _| { super::pulse::next(vm); Ok(vm.ext.fw.pulse.every()) });
    n.n("rest(Landroid/view/Surface;)V", |vm, a| { let h = if a.r(0) == 0 { 0 } else { vm.get_field(a.r(0), "mNativeObject") as usize }; if h != 0 { super::view::rest(unsafe { &*(h as *const SurfRc) }); } Ok(0) });
    // ---- the H.264 encoder (Tahap 4c): the host's, through vm::Host ----
    n.n("encHas", |vm, _| Ok(vm.host.has_enc() as u64));
    n.n("encOpen", |vm, a| Ok(vm.host.enc_open(a.i(0), a.i(1), a.i(2), a.i(3), a.i(4), a.i(5), a.u(6) != 0) as u64));
    // which: 0 the SPS (csd-0), 1 the PPS (csd-1), each with its start code
    n.n("encCsd", |vm, a| {
        let mut all = vec![];
        if !vm.host.enc_csd(a.j(0), &mut all) { return Ok(0); }
        let (sps, pps) = split_csd(&all);
        let b = if a.u(2) == 0 { sps } else { pps };
        Ok(if b.is_empty() { 0 } else { vm.arr_bytes(b) as u64 })
    });
    // one input picture, as the app laid it out; tight NV12 goes to the host.
    // The size it must have was settled when the encoder opened, so the
    // picture is taken from the format the Java side holds: width and height
    // ride in the stride and slice height it was given, and the buffer the
    // app filled is at least that large (checked there).
    n.n("encPush", |vm, a| {
        let (w, h) = (a.i(11), a.i(12));
        let src = unsafe { std::slice::from_raw_parts(a.j(2) as usize as *const u8, a.u(4) as usize) };
        let nv12 = to_nv12(src, w as usize, h as usize, a.i(5), a.i(6) as usize, a.i(7) as usize);
        Ok(match nv12 { Some(f) => vm.host.enc_push(a.j(0), &f, a.j(8), a.u(10) != 0), None => a.u(10) != 0 && vm.host.enc_push(a.j(0), &[], a.j(8), true) } as u64)
    });
    // the next picture, and in meta its time (us) and flags; null: none yet
    n.n("encPoll", |vm, a| {
        let mut out = vec![];
        match vm.host.enc_poll(a.j(0), &mut out) {
            Some((pts, flags)) => {
                if a.r(2) != 0 && vm.heap.len(a.r(2)) >= 2 { vm.heap.w64(a.r(2), 8, pts as u64); vm.heap.w64(a.r(2), 16, flags as u64); }
                Ok(vm.arr_bytes(&out) as u64)
            }
            None => Ok(0),
        }
    });
    n.n("encName", |vm, a| { let mut s = String::new(); vm.host.enc_name(a.j(0), &mut s); Ok(vm.str_new(&s) as u64) });
    n.n("encParam", |vm, a| { vm.host.enc_param(a.j(0), a.i(2), a.u(3) != 0); Ok(0) });
    n.n("encClose", |vm, a| { vm.host.enc_close(a.j(0)); Ok(0) });
    n.n("copy", |vm, a| {
        let f = pic(a.j(0));
        f.look();
        let p = vm.get_field(a.r(2), "address") as usize;
        let [l, t, w, h] = f.crop;
        if (vm.get_field(a.r(2), "capacity") as usize) < w * h * 3 / 2 { return Ok(0); }
        let o = unsafe { std::slice::from_raw_parts_mut(p as *mut u8, w * h * 3 / 2) };
        let mut at = 0;
        for k in 0..3 { let s = (k > 0) as usize; let (b, st) = f.plane(k); for y in 0..h >> s { let n = w >> s; o[at..at + n].copy_from_slice(&f.px[b + ((t >> s) + y) * st + (l >> s)..][..n]); at += n; } }
        Ok(at as u64)
    });
}

/// The SPS and the PPS of an Annex B sequence header, each with its start
/// code, as Android wants them in csd-0 and csd-1. Either is empty when the
/// header has none of it.
fn split_csd(all: &[u8]) -> (&[u8], &[u8]) {
    // where each NAL unit begins (at its start code) and what kind it is
    let mut units: Vec<(usize, u8)> = vec![];
    let mut i = 0;
    while i + 3 < all.len() {
        let n = if all[i..].starts_with(&[0, 0, 0, 1]) { 4 } else if all[i..].starts_with(&[0, 0, 1]) { 3 } else { 0 };
        if n > 0 && i + n < all.len() { units.push((i, all[i + n] & 0x1f)); i += n + 1; } else { i += 1; }
    }
    let pick = |kind: u8| -> &[u8] {
        for (k, &(at, t)) in units.iter().enumerate() {
            if t == kind { return &all[at..units.get(k + 1).map_or(all.len(), |u| u.0)]; }
        }
        &[]
    };
    (pick(7), pick(8))
}

/// One picture as an app laid it out, as tight NV12 for the host encoder.
/// Colour formats are MediaCodecInfo's: 19 planar (I420), 21 semi-planar
/// (NV12 already, but maybe with padding between the lines). Anything else
/// was already reported to the app as semi-planar, so it is read as that.
/// None: the buffer is too small for the picture it claims to be.
fn to_nv12(src: &[u8], w: usize, h: usize, color: i32, stride: usize, slice: usize) -> Option<Vec<u8>> {
    if w == 0 || h == 0 || w % 2 != 0 || h % 2 != 0 { return None; }
    let stride = stride.max(w);
    let slice = slice.max(h);
    let mut out = vec![0u8; w * h * 3 / 2];
    let (y, uv) = out.split_at_mut(w * h);
    if src.len() < stride * slice { return None; }
    for row in 0..h { y[row * w..(row + 1) * w].copy_from_slice(&src[row * stride..row * stride + w]); }
    if color == 19 {
        // U then V, each half as wide and half as tall, lines stride/2 apart
        let (cs, ch) = (stride / 2, slice / 2);
        let u = &src[stride * slice..];
        if u.len() < cs * ch * 2 { return None; }
        let v = &u[cs * ch..];
        for row in 0..h / 2 {
            for x in 0..w / 2 {
                uv[row * w + 2 * x] = u[row * cs + x];
                uv[row * w + 2 * x + 1] = v[row * cs + x];
            }
        }
    } else {
        let c = &src[stride * slice..];
        if c.len() < stride * (h / 2 - 1) + w { return None; }
        for row in 0..h / 2 { uv[row * w..(row + 1) * w].copy_from_slice(&c[row * stride..row * stride + w]); }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn csd_splits_sps_and_pps() {
        let all = [0, 0, 0, 1, 0x67, 0x42, 0, 0x1f, 0, 0, 0, 1, 0x68, 0xce, 0x06, 0xe2];
        let (sps, pps) = split_csd(&all);
        assert_eq!(sps, &[0, 0, 0, 1, 0x67, 0x42, 0, 0x1f]);
        assert_eq!(pps, &[0, 0, 0, 1, 0x68, 0xce, 0x06, 0xe2]);
        // three-byte start codes, and a header with only an SPS
        let (sps, pps) = split_csd(&[0, 0, 1, 0x67, 1, 2]);
        assert_eq!(sps, &[0, 0, 1, 0x67, 1, 2]);
        assert!(pps.is_empty());
        assert_eq!(split_csd(&[]), (&[][..], &[][..]));
    }

    #[test]
    fn planar_becomes_semi_planar() {
        // 4x2: Y 1..8, U 10 11, V 20 21
        let src = [1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 20, 21];
        assert_eq!(to_nv12(&src, 4, 2, 19, 4, 2).unwrap(), [1, 2, 3, 4, 5, 6, 7, 8, 10, 20, 11, 21]);
    }

    #[test]
    fn padded_lines_are_tightened() {
        // 4x2 semi-planar with stride 6 and slice height 4
        let mut src = vec![0u8; 6 * 4 + 6];
        src[0..4].copy_from_slice(&[1, 2, 3, 4]);
        src[6..10].copy_from_slice(&[5, 6, 7, 8]);
        src[24..28].copy_from_slice(&[10, 20, 11, 21]);
        assert_eq!(to_nv12(&src, 4, 2, 21, 6, 4).unwrap(), [1, 2, 3, 4, 5, 6, 7, 8, 10, 20, 11, 21]);
        // too small, and odd sizes, are refused rather than read past
        assert!(to_nv12(&src[..10], 4, 2, 21, 6, 4).is_none());
        assert!(to_nv12(&src, 3, 2, 21, 6, 4).is_none());
    }
}
