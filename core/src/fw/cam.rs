//! The camera (Tahap 4b): the computer's webcam, lent to the intent photo
//! screen and to Camera2 (java/tinydroid/Cam.java). The host captures on its
//! own thread and hands over the newest frame as I420; here it is scaled to
//! whoever asked for it and queued into their surfaces: RGBA for a preview,
//! planar YUV for an ImageReader, JPEG bytes for a still. Frames that come
//! while a reader is full are dropped, never queued up.
//!
//! CameraMetadataNative lives here too: its values are marshaled by the
//! framework Java into byte arrays under a tag, and this is the store they
//! land in. Tags are ours (a hash of the key name): set and get both come
//! through here, so they agree, and the type table below says how each key
//! marshals, as libcamera_metadata would on a phone.
use super::os::{wake_looper, Cb};
use super::view::{queue_at, SurfRc};
use crate::gfx::paint::{Bmp, Fmt};
use crate::video::Frame;
use crate::vm::*;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

pub const PRIVATE: i32 = 0x22;
pub const YUV: i32 = 0x23;
pub const BLOB: i32 = 0x21;

/// Who wants frames: a surface, the size and format it was configured
/// with, and whether one frame is all it wants (a still capture).
struct Consumer { id: u32, surf: SurfRc, w: i32, h: i32, fmt: i32, once: bool }
/// One metadata object: tag to marshaled bytes.
#[derive(Default, Clone)]
struct Meta { values: HashMap<i32, Vec<u8>> }

#[derive(Default)]
pub struct Cam {
    /* who has it open, by the numbers Java gave them */
    owners: HashSet<u32>,
    on: bool, dead: bool, since: u64,
    /* the newest frame: I420, its size, its number, when it was here */
    frame: Vec<u8>, w: i32, h: i32, seq: u64, stamp: i64,
    consumers: Vec<Consumer>, next_id: u32,
    meta: HashMap<i64, Meta>, next_meta: i64,
    legacy: Option<Legacy>,
}

/// The legacy Camera API (android.hardware.Camera), over the same webcam.
/// WhatsApp's VoIP stack still enumerates and captures through it: it asks
/// getNumberOfCameras, opens the camera, reads the flattened parameters,
/// then wants preview frames in callback buffers (NV21) and on a texture.
/// Without this it finds "0 cameras" and never starts the preview, however
/// good the Camera2 side is.
struct Legacy {
    /* the weak reference the framework posts events to, as a global */
    peer: u32,
    params: String,
    w: i32, h: i32,
    previewing: bool,
    flag: i32,
    consumer: u32,
    /* callback buffers the app lent us, as globals, until filled */
    buffers: Vec<u32>,
    frames: u64,
}
const OWNER_LEGACY: u32 = 3;
const LEGACY_PARAMS: &str = "preview-size=640x480;preview-size-values=640x480,854x480,320x240;preview-format=yuv420sp;preview-format-values=yuv420sp,yuv420p,jpeg;preview-frame-rate=15;preview-frame-rate-values=15,24;preview-fps-range=15000,24000;preview-fps-range-values=(15000,24000),(15000,15000);picture-size=960x540;picture-size-values=960x540,640x480,320x240;picture-format=jpeg;picture-format-values=jpeg;jpeg-quality=90;jpeg-thumbnail-quality=90;jpeg-thumbnail-size=320x240;jpeg-thumbnail-size-values=320x240,0x0;focus-mode=auto;focus-mode-values=auto,fixed;flash-mode=off;flash-mode-values=off;white-balance=auto;white-balance-values=auto;scene-mode=auto;scene-mode-values=auto;effect=none;effect-values=none;antibanding=auto;antibanding-values=auto;exposure-compensation=0;exposure-compensation-step=1;min-exposure-compensation=0;max-exposure-compensation=0;zoom=0;max-zoom=0;zoom-ratios=100;smooth-zoom-supported=false;zoom-supported=false;video-stabilization-supported=false;auto-exposure-lock-supported=false;auto-white-balance-lock-supported=false;max-num-detected-faces-hw=0;max-num-detected-faces-sw=0;focal-length=4.0;horizontal-view-angle=60;vertical-view-angle=40;video-size=640x480;video-size-values=640x480,854x480,320x240;preferred-preview-size-for-video=640x480;max-num-focus-areas=0;max-num-metering-areas=0;focus-areas=(0,0,0,0,0);metering-areas=(0,0,0,0,0);rotation=0;gps-timestamp=0;video-frame-format=yuv420sp;recording-hint=false";
fn legacy_merge(old: &str, new: &str) -> String {
    let mut kv: Vec<(String, String)> = old.split(';').filter_map(|e| e.split_once('=')).map(|(k, v)| (k.to_string(), v.to_string())).collect();
    for e in new.split(';') {
        if let Some((k, v)) = e.split_once('=') {
            match kv.iter_mut().find(|x| x.0 == k) { Some(x) => x.1 = v.to_string(), None => kv.push((k.to_string(), v.to_string())) }
        }
    }
    kv.iter().map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join(";")
}
fn legacy_size(params: &str) -> (i32, i32) {
    for e in params.split(';') {
        if let Some(v) = e.strip_prefix("preview-size=") {
            if let Some((w, h)) = v.split_once('x') {
                if let (Ok(w), Ok(h)) = (w.parse(), h.parse()) { return (w, h); }
            }
        }
    }
    (640, 480)
}
/// The frame as NV21 (Y, then V and U interleaved), centre-cropped and
/// scaled to the preview size the app asked for.
fn nv21(f: &[u8], w: usize, h: usize, dw: usize, dh: usize, out: &mut [u8]) {
    if dw == w && dh == h {
        out[..dw * dh].copy_from_slice(&f[..dw * dh]);
        let base = dw * dh;
        for y in 0..dh / 2 {
            for x in 0..dw / 2 {
                out[base + y * dw + x * 2] = f[base * 5 / 4 + y * dw / 2 + x];
                out[base + y * dw + x * 2 + 1] = f[base + y * dw / 2 + x];
            }
        }
        return;
    }
    let (cw, ch) = crop(w, h, dw, dh);
    let (ox, oy) = ((w - cw) / 2, (h - ch) / 2);
    for y in 0..dh {
        let sy = oy + y * ch / dh;
        for x in 0..dw { out[y * dw + x] = f[sy * w + ox + x * cw / dw]; }
    }
    let base = dw * dh;
    for y in 0..dh / 2 {
        let sy = oy + (y * 2) * ch / dh;
        for x in 0..dw / 2 {
            let sx = ox + (x * 2) * cw / dw;
            let (_, u, v) = sample(f, w, h, sx, sy);
            out[base + y * dw + x * 2] = v as u8;
            out[base + y * dw + x * 2 + 1] = u as u8;
        }
    }
}
/// One preview frame to the legacy callback, if it wants one: into a
/// buffer the app lent, or a fresh array when it lends none.
fn legacy_frame(vm: &mut Vm, frame: &[u8]) {
    let (w, h) = (vm.ext.fw.cam.w, vm.ext.fw.cam.h);
    if w == 0 { return; }
    let Some(l) = &vm.ext.fw.cam.legacy else { return };
    if !l.previewing || l.flag == 0 || l.peer == 0 { return; }
    let (dw, dh, peer) = (l.w.max(2) as usize & !1, l.h.max(2) as usize & !1, l.peer);
    let need = dw * dh * 3 / 2;
    let buf_global = vm.ext.fw.cam.legacy.as_mut().and_then(|l| if l.buffers.is_empty() { None } else { Some(l.buffers.remove(0)) });
    let buf = match buf_global {
        Some(g) => { let r = vm.globals[g as usize]; if r == 0 || vm.heap.bytes(r).len() < need { vm.drop_global(g); return; } r }
        None => vm.arr_bytes(&vec![0u8; need]),
    };
    nv21(frame, w as usize, h as usize, dw, dh, vm.heap.bytes(buf));
    if let Some(l) = &mut vm.ext.fw.cam.legacy { l.frames += 1; if l.frames % 150 == 1 { let n = l.frames; vm.log(4, "cam", &format!("legacy callback frames {n} at {dw}x{dh}")); } }
    // CAMERA_MSG_PREVIEW_FRAME; the weak reference goes first, as the
    // framework's postEventFromNative expects
    let looper = vm.ext.fw.main_looper;
    if looper == 0 { return; }
    let weak = vm.globals[peer as usize];
    let g2 = vm.global(weak);
    vm.ext.fw.loopers[looper as usize].cbs.push_back(Cb::Call(g2, "Landroid/hardware/Camera;", "postEventFromNative(Ljava/lang/Object;IIILjava/lang/Object;)V", vec![0x010, 0, 0, buf]));
    wake_looper(vm, looper);
}
fn legacy_close(vm: &mut Vm) {
    if let Some(l) = vm.ext.fw.cam.legacy.take() {
        if l.consumer != 0 { vm.ext.fw.cam.consumers.retain(|c| c.id != l.consumer); }
        for g in l.buffers { vm.drop_global(g); }
        if l.peer != 0 { vm.drop_global(l.peer); }
        vm.ext.fw.cam.owners.remove(&OWNER_LEGACY);
        follow(vm);
    }
}

/// Open or close the host camera, and say so where somebody can see it:
/// the dot in the status bar, and the host window through `cam 1` / `cam 0`.
/// Only start/stop is logged, never what was seen.
fn switch(vm: &mut Vm, on: bool) {
    if vm.ext.fw.cam.on == on { return; }
    vm.ext.fw.cam.on = on;
    vm.host.cam(on);
    vm.ext.fw.cmds.push(if on { "cam 1".into() } else { "cam 0".into() });
    vm.ext.fw.ui.cam = on;
    super::sysui::damage_bar(vm);
    vm.log(4, "cam", if on { "camera on" } else { "camera off" });
}
fn follow(vm: &mut Vm) {
    let want = !vm.ext.fw.cam.owners.is_empty();
    if want && !vm.ext.fw.cam.on && !vm.ext.fw.cam.dead {
        vm.ext.fw.cam.since = vm.host.now();
        switch(vm, true);
    }
    if !want && vm.ext.fw.cam.on { switch(vm, false); }
}

/// The frame scaled (and centre-cropped to the shape asked for, never
/// stretched) as RGBA pixels, 0xAABBGGRR.
fn rgba(f: &[u8], w: usize, h: usize, dw: usize, dh: usize) -> Vec<u8> {
    let (cw, ch) = crop(w, h, dw, dh);
    let (ox, oy) = ((w - cw) / 2, (h - ch) / 2);
    let mut out = vec![0u8; dw * dh * 4];
    for y in 0..dh {
        let sy = oy + y * ch / dh;
        for x in 0..dw {
            let sx = ox + x * cw / dw;
            let (yy, u, v) = sample(f, w, h, sx, sy);
            let p = yuv_rgb(yy, u, v);
            out[(y * dw + x) * 4..(y * dw + x) * 4 + 4].copy_from_slice(&p.to_le_bytes());
        }
    }
    out
}
fn crop(w: usize, h: usize, dw: usize, dh: usize) -> (usize, usize) {
    if w * dh > h * dw { ((h * dw / dh).max(2) & !1, h) } else { (w, (w * dh / dw).max(2) & !1) }
}
fn sample(f: &[u8], w: usize, h: usize, x: usize, y: usize) -> (i32, i32, i32) {
    let yy = f[y * w + x] as i32;
    let u = f[w * h + (y / 2) * (w / 2) + x / 2] as i32;
    let v = f[w * h * 5 / 4 + (y / 2) * (w / 2) + x / 2] as i32;
    (yy, u, v)
}
/// BT.601 limited, as the host converted it
fn yuv_rgb(y: i32, u: i32, v: i32) -> u32 {
    let (y, u, v) = ((y - 16) * 298, u - 128, v - 128);
    let r = ((y + 409 * v + 128) >> 8).clamp(0, 255) as u32;
    let g = ((y - 100 * u - 208 * v + 128) >> 8).clamp(0, 255) as u32;
    let b = ((y + 516 * u + 128) >> 8).clamp(0, 255) as u32;
    0xff00_0000 | b << 16 | g << 8 | r
}
/// The frame as a planar YUV picture of the size asked for.
fn yuv_bmp(f: &[u8], w: usize, h: usize, dw: usize, dh: usize) -> Rc<Bmp> {
    let (cw, ch) = crop(w, h, dw, dh);
    let (ox, oy) = ((w - cw) / 2, (h - ch) / 2);
    // Frame::empty is YV12: V before U, and plane() knows it
    let fr = Frame::empty(dw, dw, dh);
    {
        let p = unsafe { std::slice::from_raw_parts_mut(fr.px.as_ptr() as *mut u8, dw * dh * 3 / 2) };
        let (uo, vo) = (dw * dh, dw * dh * 5 / 4);
        // in a YV12 frame the first chroma plane is V
        for y in 0..dh {
            let sy = oy + y * ch / dh;
            for x in 0..dw { p[y * dw + x] = f[sy * w + ox + x * cw / dw]; }
            if y % 2 == 0 {
                for x in 0..dw / 2 {
                    let sx = ox + (x * 2 * cw / dw);
                    let (u, v) = (f[w * h + (sy / 2) * (w / 2) + sx / 2], f[w * h * 5 / 4 + (sy / 2) * (w / 2) + sx / 2]);
                    p[uo + y / 2 * dw / 2 + x] = v;
                    p[vo + y / 2 * dw / 2 + x] = u;
                }
            }
        }
    }
    Rc::new(Bmp::video(fr.shot()))
}
fn jpeg(f: &[u8], w: usize, h: usize, quality: i32) -> Vec<u8> {
    crate::gfx::jpeg::encode(w, h, quality, &|x, y| {
        let (yy, u, v) = sample(f, w, h, x, y);
        yuv_rgb(yy, u, v)
    })
}

/// Hand the newest frame to everybody who asked for one. A reader that is
/// full drops this frame; a still capture waits for the next one instead.
fn deliver(vm: &mut Vm, frame: &[u8]) {
    let (w, h, stamp) = (vm.ext.fw.cam.w, vm.ext.fw.cam.h, vm.ext.fw.cam.stamp);
    if w == 0 { return; }
    let mut done = vec![];
    let consumers: Vec<(u32, SurfRc, i32, i32, i32, bool)> = vm.ext.fw.cam.consumers.iter().map(|c| (c.id, c.surf.clone(), c.w, c.h, c.fmt, c.once)).collect();
    for (id, surf, cw, ch, fmt, once) in consumers {
        if surf.borrow().dead || surf.borrow().id == 0 { done.push(id); continue; }
        let full = surf.borrow().line.as_ref().is_some_and(|l| l.full(vm.host.now()));
        if full && !once { continue; }
        if full { continue; } // a still waits: the next frame is soon
        let (mut dw, mut dh) = if cw > 0 && ch > 0 { (cw as usize & !1, ch as usize & !1) } else { (w as usize, h as usize) };
        // preview consumers are capped at 480p: on a small processor the
        // conversion, not the webcam, is the lag; stills keep full size
        if fmt != BLOB && (dw > 854 || dh > 480) {
            let k = (854f32 / dw as f32).min(480f32 / dh as f32);
            dw = ((dw as f32 * k) as usize).max(2) & !1;
            dh = ((dh as f32 * k) as usize).max(2) & !1;
        }
        // never bigger than the frame: the compositor stretches it the rest
        if dw > w as usize || dh > h as usize {
            let k = (w as f32 / dw as f32).min(h as f32 / dh as f32);
            dw = ((dw as f32 * k) as usize).max(2) & !1;
            dh = ((dh as f32 * k) as usize).max(2) & !1;
        }
        let bmp = match fmt {
            YUV => yuv_bmp(frame, w as usize, h as usize, dw.max(2), dh.max(2)),
            BLOB => {
                let j = jpeg(frame, w as usize, h as usize, 90);
                Rc::new(Bmp::with(j.len() as i32, 1, Fmt::A8, j))
            }
            _ => Rc::new(Bmp::with(dw as i32, dh as i32, Fmt::Rgba, rgba(frame, w as usize, h as usize, dw.max(1), dh.max(1)))),
        };
        queue_at(vm, &surf, bmp, stamp);
        if once { done.push(id); }
    }
    vm.ext.fw.cam.consumers.retain(|c| !done.contains(&c.id));
}

/// Called by the machine; returns when it wants to be called again.
pub fn tick(vm: &mut Vm) -> u64 {
    follow(vm);
    if !vm.ext.fw.cam.on { return u64::MAX; }
    let mut buf = std::mem::take(&mut vm.ext.fw.cam.frame);
    let since = vm.ext.fw.cam.seq;
    let (alive, got) = vm.host.cam_frame(&mut buf, since);
    match got {
        Some((w, h, seq)) => {
            vm.ext.fw.cam.frame = buf;
            vm.ext.fw.cam.w = w;
            vm.ext.fw.cam.h = h;
            vm.ext.fw.cam.seq = seq;
            vm.ext.fw.cam.stamp = vm.host.now() as i64;
            let frame = std::mem::take(&mut vm.ext.fw.cam.frame);
            deliver(vm, &frame);
            legacy_frame(vm, &frame);
            vm.ext.fw.cam.frame = frame;
        }
        None => {
            vm.ext.fw.cam.frame = buf;
            // opening takes a moment; after that, no frame and not alive
            // means there is no camera to be had (or Windows said no)
            if (!alive && vm.host.now() > vm.ext.fw.cam.since + 3_000_000_000)
                || (vm.ext.fw.cam.seq == 0 && vm.host.now() > vm.ext.fw.cam.since + 8_000_000_000) {
                vm.ext.fw.cam.dead = true;
                switch(vm, false);
                return u64::MAX;
            }
        }
    }
    16_000_000
}

/// How the camera is: 1 frames are coming, 0 opening (or nobody asked),
/// -1 there is none to be had.
fn state(vm: &Vm) -> i32 {
    if vm.ext.fw.cam.dead { -1 } else if vm.ext.fw.cam.seq != 0 && vm.ext.fw.cam.on { 1 } else { 0 }
}

// ---- CameraMetadataNative: tags and types ----
// TYPE_BYTE 0, TYPE_INT32 1, TYPE_FLOAT 2, TYPE_INT64 3, TYPE_DOUBLE 4, TYPE_RATIONAL 5
// Stream configurations are int32 quadruples (format, width, height,
// input); only the durations beside them are int64. Marking the
// configurations int64 makes the framework throw "no marshaler for
// StreamConfiguration and TYPE_INT64", and WhatsApp then finds no
// front camera at all.
const KEYS: &[(&str, i32)] = &[
    // characteristics
    ("android.colorCorrection.availableAberrationModes", 1), ("android.control.aeAvailableAntibandingModes", 1),
    ("android.control.aeAvailableModes", 1), ("android.control.aeAvailableTargetFpsRanges", 1),
    ("android.control.aeCompensationRange", 1), ("android.control.aeCompensationStep", 5),
    ("android.control.afAvailableModes", 1), ("android.control.availableEffects", 1),
    ("android.control.availableSceneModes", 1), ("android.control.availableVideoStabilizationModes", 1),
    ("android.control.awbAvailableModes", 1), ("android.control.maxRegions", 1),
    ("android.control.maxRegionsAe", 1), ("android.control.maxRegionsAf", 1), ("android.control.maxRegionsAwb", 1),
    ("android.control.availableHighSpeedVideoConfigurations", 1), ("android.control.aeLockAvailable", 0),
    ("android.control.awbLockAvailable", 0), ("android.control.availableModes", 1),
    ("android.control.postRawSensitivityBoostRange", 1), ("android.control.zoomRatioRange", 2),
    ("android.edge.availableEdgeModes", 1), ("android.flash.info.available", 0),
    ("android.distortionCorrection.availableModes", 1),
    ("android.hotPixel.availableHotPixelModes", 1), ("android.jpeg.availableThumbnailSizes", 1),
    ("android.lens.info.availableApertures", 2), ("android.lens.info.availableFilterDensities", 2),
    ("android.lens.info.availableFocalLengths", 2), ("android.lens.info.availableOpticalStabilization", 1),
    ("android.lens.info.hyperfocalDistance", 2), ("android.lens.info.minimumFocusDistance", 2),
    ("android.lens.info.shadingMapSize", 1), ("android.lens.info.focusDistanceCalibration", 0),
    ("android.lens.facing", 0), ("android.lens.poseRotation", 2), ("android.lens.poseTranslation", 2),
    ("android.lens.intrinsicCalibration", 2), ("android.lens.radialDistortion", 2),
    ("android.lens.poseReference", 0), ("android.lens.distortion", 2),
    ("android.noiseReduction.availableNoiseReductionModes", 1), ("android.quirks.usePartialResult", 0),
    ("android.request.maxNumOutputStreams", 1), ("android.request.maxNumOutputRaw", 1),
    ("android.request.maxNumOutputProc", 1), ("android.request.maxNumOutputProcStalling", 1),
    ("android.request.maxNumInputStreams", 1), ("android.request.pipelineMaxDepth", 0),
    ("android.request.partialResultCount", 1), ("android.request.availableCapabilities", 1),
    ("android.request.availableRequestKeys", 1), ("android.request.availableResultKeys", 1),
    ("android.request.availablePhysicalCameraRequestKeys", 1),
    ("android.request.characteristicKeysNeedingPermission", 1),
    ("android.request.availableCharacteristicsKeys", 1), ("android.request.availableSessionKeys", 1),
    ("android.scaler.availableFormats", 1), ("android.scaler.availableJpegMinDurations", 3),
    ("android.scaler.availableJpegSizes", 1), ("android.scaler.availableMaxDigitalZoom", 2),
    ("android.scaler.availableProcessedMinDurations", 3), ("android.scaler.availableProcessedSizes", 1),
    ("android.scaler.availableStreamConfigurations", 1), ("android.scaler.availableMinFrameDurations", 3),
    ("android.scaler.availableStallDurations", 3), ("android.scaler.croppingType", 0),
    ("android.scaler.availableRotateAndCropModes", 1),
    ("android.sensor.info.activeArraySize", 1), ("android.sensor.info.preCorrectionActiveArraySize", 1), ("android.sensor.info.sensitivityRange", 1),
    ("android.sensor.info.colorFilterArrangement", 0), ("android.sensor.info.exposureTimeRange", 3),
    ("android.sensor.info.maxFrameDuration", 3), ("android.sensor.info.physicalSize", 2),
    ("android.sensor.info.pixelArraySize", 1), ("android.sensor.info.whiteLevel", 1),
    ("android.sensor.info.timestampSource", 0), ("android.sensor.orientation", 1),
    ("android.sensor.maxAnalogSensitivity", 1), ("android.sensor.referenceIlluminant1", 0),
    ("android.sensor.referenceIlluminant2", 0), ("android.sensor.calibrationTransform1", 5),
    ("android.sensor.calibrationTransform2", 5), ("android.sensor.colorTransform1", 5),
    ("android.sensor.colorTransform2", 5), ("android.sensor.forwardMatrix1", 5),
    ("android.sensor.forwardMatrix2", 5), ("android.sensor.baseGainFactor", 5),
    ("android.sensor.blackLevelPattern", 1), ("android.sensor.opticalBlackRegions", 1),
    ("android.shading.availableModes", 1), ("android.statistics.info.availableFaceDetectModes", 1),
    ("android.statistics.info.maxFaceCount", 1), ("android.statistics.info.availableHotPixelMapModes", 0),
    ("android.statistics.info.availableLensShadingMapModes", 1), ("android.statistics.info.availableOisDataModes", 1),
    ("android.sync.maxLatency", 1), ("android.tonemap.maxCurvePoints", 1),
    ("android.tonemap.availableToneMapModes", 1), ("android.info.supportedHardwareLevel", 0),
    ("android.info.version", 0), ("android.depth.depthIsExclusive", 0),
    ("android.logicalMultiCamera.physicalIds", 0), ("android.lens.info.available... ", 2),
    // request
    ("android.blackLevel.lock", 0), ("android.colorCorrection.aberrationMode", 0),
    ("android.colorCorrection.gains", 2), ("android.colorCorrection.mode", 0),
    ("android.colorCorrection.transform", 5), ("android.control.aeAntibandingMode", 0),
    ("android.control.aeExposureCompensation", 1), ("android.control.aeLock", 0),
    ("android.control.aeMode", 0), ("android.control.aePrecaptureTrigger", 0),
    ("android.control.aeRegions", 1), ("android.control.aeTargetFpsRange", 1),
    ("android.control.afMode", 0), ("android.control.afRegions", 1), ("android.control.afTrigger", 0),
    ("android.control.awbLock", 0), ("android.control.awbMode", 0), ("android.control.awbRegions", 1),
    ("android.control.captureIntent", 0), ("android.control.effectMode", 0),
    ("android.control.enableZsl", 0), ("android.control.mode", 0), ("android.control.postRawSensitivityBoost", 1),
    ("android.control.sceneMode", 0), ("android.control.videoStabilizationMode", 0),
    ("android.control.zoomRatio", 2), ("android.distortionCorrection.mode", 0),
    ("android.edge.mode", 0), ("android.flash.mode", 0), ("android.hotPixel.mode", 0),
    ("android.jpeg.gpsCoordinates", 4), ("android.jpeg.orientation", 1), ("android.jpeg.quality", 0),
    ("android.jpeg.thumbnailQuality", 0), ("android.jpeg.thumbnailSize", 1),
    ("android.led.transmit", 0), ("android.lens.aperture", 2), ("android.lens.filterDensity", 2),
    ("android.lens.focalLength", 2), ("android.lens.focusDistance", 2),
    ("android.lens.opticalStabilizationMode", 0), ("android.noiseReduction.mode", 0),
    ("android.request.id", 1), ("android.request.frameCount", 1),
    ("android.scaler.cropRegion", 1), ("android.scaler.rotateAndCrop", 0),
    ("android.sensor.exposureTime", 3), ("android.sensor.frameDuration", 3),
    ("android.sensor.sensitivity", 1), ("android.sensor.testPatternMode", 1),
    ("android.shading.mode", 0), ("android.statistics.faceDetectMode", 0),
    ("android.statistics.hotPixelMapMode", 0), ("android.statistics.lensShadingMapMode", 0),
    ("android.statistics.oisDataMode", 0), ("android.tonemap.curve", 2), ("android.tonemap.curveRed", 2),
    ("android.tonemap.curveGreen", 2), ("android.tonemap.curveBlue", 2),
    ("android.tonemap.gamma", 2), ("android.tonemap.mode", 0), ("android.tonemap.presetCurve", 0),
    // result
    ("android.control.aeState", 0), ("android.control.afState", 0), ("android.control.awbState", 0),
    ("android.control.afSceneChange", 0), ("android.flash.state", 0), ("android.lens.state", 0),
    ("android.sensor.timestamp", 3), ("android.sync.frameNumber", 3),
    ("android.statistics.faces", 1), ("android.statistics.faceIds", 1),
    ("android.statistics.faceScores", 0), ("android.statistics.hotPixelMap", 1),
    ("android.statistics.sceneFlicker", 0), ("android.jpeg.gpsTimestamp", 3),
    ("android.sensor.greenSplit", 2), ("android.sensor.noiseProfile", 4),
    ("android.sensor.testPatternData", 1), ("android.reprocess.effectiveExposureFactor", 2),
    ("android.scaler.cropRegionSet", 0), ("android.control.aeRegionsSet", 0),
    ("android.control.afRegionsSet", 0), ("android.control.awbRegionsSet", 0),
    ("android.statistics.lensShadingCorrectionMap", 2),
    ("android.statistics.faceRectangles", 1),
    ("android.sensor.rollingShutterSkew", 3),
];
fn tag_of(name: &str) -> i32 {
    // a stable number of our own; the high bits keep it clear of 0 and -1
    let mut h = 0x811c_9dc5u32;
    for b in name.bytes() { h = (h ^ b as u32).wrapping_mul(0x0100_0193); }
    (h & 0x3fff_ffff) as i32 | 0x4000_0000
}
fn type_of(name: &str) -> i32 { KEYS.iter().find(|k| k.0 == name).map_or(1, |k| k.1) }
fn name_of(tag: i32) -> Option<&'static str> { KEYS.iter().find(|k| tag_of(k.0) == tag).map(|k| k.0) }

/// Swap two metadata objects' contents. This is what the framework's
/// CameraMetadataNative.move() is built on: move into a fresh empty
/// object, leaving the source empty. Getting it wrong empties every
/// characteristics/request/result object on its way to the app.
fn meta_swap(map: &mut HashMap<i64, Meta>, x: i64, y: i64) {
    if x == y { return; }
    let a = map.remove(&x).unwrap_or_default();
    let b = map.remove(&y).unwrap_or_default();
    map.insert(x, b);
    map.insert(y, a);
}
/// Merge src into dst (nativeUpdate): src entries win, dst-only entries
/// stay, src itself is unchanged.
fn meta_update(map: &mut HashMap<i64, Meta>, dst: i64, src: i64) {
    if dst == src { return; }
    let Some(src) = map.get(&src).cloned() else { return };
    map.entry(dst).or_default().values.extend(src.values);
}
/// A generous size for the marshaled form: entry overhead plus values.
/// Only ever a capacity hint, so erring large is safe.
fn meta_buffer_size(map: &HashMap<i64, Meta>, ptr: i64) -> usize {
    map.get(&ptr).map_or(0, |m| 64 + m.values.values().map(|v| 32 + v.len()).sum::<usize>())
}

fn legacy_attach(vm: &mut Vm, h: i64) {
    let old = vm.ext.fw.cam.legacy.as_ref().map_or(0, |l| l.consumer);
    if old != 0 { vm.ext.fw.cam.consumers.retain(|c| c.id != old); }
    let mut id = 0;
    if h != 0 {
        let surf = unsafe { &*(h as usize as *const SurfRc) }.clone();
        vm.ext.fw.cam.next_id += 1;
        id = vm.ext.fw.cam.next_id;
        let (w, hh) = vm.ext.fw.cam.legacy.as_ref().map_or((640, 480), |l| (l.w.min(640), l.h.min(480)));
        vm.ext.fw.cam.consumers.push(Consumer { id, surf, w, h: hh, fmt: PRIVATE, once: false });
    }
    if let Some(l) = &mut vm.ext.fw.cam.legacy { l.consumer = id; }
}

pub fn register(n: &mut Nats) {
    // android.hardware.Camera: the legacy API, one front camera
    n.class("Landroid/hardware/Camera;");
    n.n("getNumberOfCameras", |vm, _| Ok(vm.host.has_cam() as u64));
    n.n("_getCameraInfo", |vm, a| {
        if !vm.host.has_cam() || a.i(0) != 0 { return crate::natives::lang::err("Ljava/lang/RuntimeException;", "Fail to get camera info"); }
        vm.set_field(a.r(1), "facing", 1); // CAMERA_FACING_FRONT
        vm.set_field(a.r(1), "orientation", 0);
        vm.set_field(a.r(1), "canDisableShutterSound", 1);
        Ok(0)
    });
    n.n("native_setup", |vm, a| {
        // (weakThis, cameraId, package, attribution) -> 0, or an error code
        if !vm.host.has_cam() || a.i(2) != 0 { return Ok(1); }
        legacy_close(vm);
        let peer = vm.global(a.r(1));
        vm.ext.fw.cam.legacy = Some(Legacy { peer, params: LEGACY_PARAMS.into(), w: 640, h: 480, previewing: false, flag: 0, consumer: 0, buffers: vec![], frames: 0 });
        vm.ext.fw.cam.owners.insert(OWNER_LEGACY);
        vm.ext.fw.cam.dead = false;
        follow(vm);
        vm.log(4, "cam", "legacy camera open");
        Ok(0)
    });
    for name in ["native_release", "release", "native_finalize"] { n.n(name, |vm, _| { legacy_close(vm); Ok(0) }); }
    for name in ["unlock", "lock", "native_reconnect", "reconnect", "startSmoothZoom", "stopSmoothZoom", "native_cancelAutoFocus", "cancelAutoFocus", "enableShutterSound", "native_enableShutterSound", "setDisplayOrientation", "native_setDisplayOrientation", "native_sendCommand"] {
        n.n(name, |_, _| Ok(0));
    }
    for name in ["_startPreview", "startPreview"] {
        n.n(name, |vm, _| { if let Some(l) = &mut vm.ext.fw.cam.legacy { l.previewing = true; } follow(vm); Ok(0) });
    }
    for name in ["_stopPreview", "stopPreview"] {
        n.n(name, |vm, _| { if let Some(l) = &mut vm.ext.fw.cam.legacy { l.previewing = false; } Ok(0) });
    }
    n.n("setPreviewCallbackFlag", |vm, a| { if let Some(l) = &mut vm.ext.fw.cam.legacy { l.flag = a.i(1); } vm.log(4, "cam", &format!("legacy callback flag {}", a.i(1))); Ok(0) });
    // Camera.setHasPreviewCallback(has, manualBuffers): WhatsApp's VoIP
    // capture registers its callback through this hidden method, not
    // setPreviewCallbackFlag. Missing, it was a silent no-op, flag stayed
    // 0, and no NV21 frame ever reached the encoder: local preview (a
    // texture) showed, the far end saw nothing.
    for name in ["setHasPreviewCallback", "_setHasPreviewCallback", "native_setHasPreviewCallback"] {
        n.n(name, |vm, a| { let on = a.z(1); if let Some(l) = &mut vm.ext.fw.cam.legacy { l.flag = if on { 1 } else { 0 }; } vm.log(4, "cam", &format!("legacy has-preview-callback {on}")); Ok(0) });
    }
    for name in ["addCallbackBuffer", "_addCallbackBuffer", "native_addCallbackBuffer"] {
        n.n(name, |vm, a| {
            if a.r(1) != 0 { let g = vm.global(a.r(1)); if let Some(l) = &mut vm.ext.fw.cam.legacy { if l.buffers.len() < 8 { l.buffers.push(g); return Ok(0); } } vm.drop_global(g); }
            Ok(0)
        });
    }
    for name in ["setPreviewSurface", "_setPreviewSurface", "setPreviewDisplay"] {
        n.n(name, |vm, a| {
            let h = if a.r(1) == 0 { 0 } else { vm.get_field(a.r(1), "mNativeObject") as i64 };
            legacy_attach(vm, h);
            Ok(0)
        });
    }
    n.n("setPreviewTexture", |vm, a| {
        let h = if a.r(1) == 0 { 0 } else { vm.get_field(a.r(1), "mSurfaceTexture") as i64 };
        legacy_attach(vm, h);
        Ok(0)
    });
    for name in ["native_setParameters", "_setParameters"] {
        n.n(name, |vm, a| {
            let s = vm.str_get(a.r(1));
            if let Some(l) = &mut vm.ext.fw.cam.legacy { l.params = legacy_merge(&l.params, &s); let (w, h) = legacy_size(&l.params); l.w = w; l.h = h; vm.log(4, "cam", &format!("legacy preview {w}x{h}")); }
            Ok(0)
        });
    }
    for name in ["native_getParameters", "_getParameters"] {
        n.n(name, |vm, _| { let s = vm.ext.fw.cam.legacy.as_ref().map_or_else(|| LEGACY_PARAMS.to_string(), |l| l.params.clone()); Ok(vm.str_new(&s) as u64) });
    }
    for name in ["native_autoFocus", "_autoFocus"] {
        n.n(name, |vm, _| {
            // CAMERA_MSG_FOCUS, success
            if let Some(l) = &vm.ext.fw.cam.legacy {
                let (peer, looper) = (l.peer, vm.ext.fw.main_looper);
                if peer != 0 && looper != 0 {
                    let weak = vm.globals[peer as usize];
                    let g2 = vm.global(weak);
                    vm.ext.fw.loopers[looper as usize].cbs.push_back(Cb::Call(g2, "Landroid/hardware/Camera;", "postEventFromNative(Ljava/lang/Object;IIILjava/lang/Object;)V", vec![0x004, 1, 0, 0]));
                    wake_looper(vm, looper);
                }
            }
            Ok(0)
        });
    }
    for name in ["native_takePicture", "_takePicture"] {
        n.n(name, |vm, _| {
            // CAMERA_MSG_COMPRESSED_IMAGE with the newest frame as JPEG
            let (w, h) = (vm.ext.fw.cam.w, vm.ext.fw.cam.h);
            if w == 0 { return Ok(0); }
            let j = jpeg(&vm.ext.fw.cam.frame.clone(), w as usize, h as usize, 90);
            let buf = vm.arr_bytes(&j);
            if let Some(l) = &vm.ext.fw.cam.legacy {
                let (peer, looper) = (l.peer, vm.ext.fw.main_looper);
                if peer != 0 && looper != 0 {
                    let weak = vm.globals[peer as usize];
                    let g2 = vm.global(weak);
                    vm.ext.fw.loopers[looper as usize].cbs.push_back(Cb::Call(g2, "Landroid/hardware/Camera;", "postEventFromNative(Ljava/lang/Object;IIILjava/lang/Object;)V", vec![0x100, 0, 0, buf]));
                    wake_looper(vm, looper);
                }
            }
            Ok(0)
        });
    }
    // android.hardware.camera2.legacy.LegacyCameraDevice: the framework's
    // own legacy shim asks what a surface is before it configures it.
    // Missing, these answered 0: a size of 0x0 and format 0, which the
    // shim then had to guess around (seen in WhatsApp's log). The type
    // is the surface's pixel format, as on a phone: what an ImageReader
    // asked for, PRIVATE for a preview texture or view.
    n.class("Landroid/hardware/camera2/legacy/LegacyCameraDevice;");
    fn surf_of(vm: &Vm, r: u32) -> Option<SurfRc> {
        if r == 0 { return None; }
        let h = vm.get_field(r, "mNativeObject") as i64;
        if h == 0 { None } else { Some(unsafe { &*(h as usize as *const SurfRc) }.clone()) }
    }
    n.n("nativeDetectSurfaceType", |vm, a| {
        let fmt = surf_of(vm, a.r(0)).and_then(|s| s.borrow().line.as_ref().map(|l| l.fmt())).unwrap_or(PRIVATE);
        Ok(fmt as u32 as u64)
    });
    // dataspace 0 is "unknown", which the framework treats as sRGB
    n.n("nativeDetectSurfaceDataspace", |_, _| Ok(0));
    n.n("nativeDetectSurfaceDimens", |vm, a| {
        if let Some(s) = surf_of(vm, a.r(0)) {
            let (w, h) = { let m = s.borrow(); (m.w, m.h) };
            if a.r(1) != 0 && vm.heap.len(a.r(1)) >= 2 {
                vm.heap.w32(a.r(1), 8, w as u32);
                vm.heap.w32(a.r(1), 12, h as u32);
            }
        }
        Ok(0)
    });
    n.n("nativeDetectTextureDimens", |vm, a| {
        let h = if a.r(0) == 0 { 0 } else { vm.get_field(a.r(0), "mSurfaceTexture") as i64 };
        if h != 0 {
            let s = unsafe { &*(h as usize as *const SurfRc) }.clone();
            let (w, hh) = { let m = s.borrow(); (m.w, m.h) };
            if a.r(1) != 0 && vm.heap.len(a.r(1)) >= 2 {
                vm.heap.w32(a.r(1), 8, w as u32);
                vm.heap.w32(a.r(1), 12, hh as u32);
            }
        }
        Ok(0)
    });
    // usage flags: a preview consumer is what the shim may assume
    n.n("nativeDetectSurfaceUsageFlags", |_, _| Ok(0x100)); // GRALLOC_USAGE_HW_TEXTURE
    n.n("nativeGetSurfaceId", |vm, a| Ok(surf_of(vm, a.r(0)).map_or(0, |s| s.borrow().id)));
    for name in ["nativeConnectSurface", "nativeDisconnectSurface", "nativeSetNextTimestamp", "nativeSetScalingMode", "nativeSetSurfaceDimens", "nativeSetSurfaceFormat", "nativeSetSurfaceOrientation"] {
        n.n(name, |_, _| Ok(0));
    }
    n.n("nativeGetJpegFooterSize", |_, _| Ok(0));
    // the door for java/tinydroid/Cam.java
    n.class("Ltinydroid/Cam;");
    n.n("has", |vm, _| Ok(vm.host.has_cam() as u64));
    n.n("legacyParams", |vm, _| Ok(vm.str_new(LEGACY_PARAMS) as u64));
    n.n("state", |vm, _| Ok(state(vm) as i32 as u32 as u64));
    n.n("seq", |vm, _| Ok(vm.ext.fw.cam.seq));
    n.n("stamp", |vm, _| Ok(vm.ext.fw.cam.stamp as u64));
    n.n("size", |vm, _| { let (w, h) = (vm.ext.fw.cam.w, vm.ext.fw.cam.h); Ok(vm.arr_ints(&[w, h]) as u64) });
    n.n("start", |vm, a| {
        if vm.ext.fw.cam.owners.insert(a.u(0)) && vm.ext.fw.cam.owners.len() == 1 { vm.ext.fw.cam.dead = false; vm.ext.fw.cam.seq = 0; }
        follow(vm);
        Ok(0)
    });
    n.n("stop", |vm, a| { vm.ext.fw.cam.owners.remove(&a.u(0)); follow(vm); Ok(0) });
    // (surface, width, height, format, once) -> the number to detach with
    n.n("attach", |vm, a| {
        let h = if a.r(0) == 0 { 0 } else { vm.get_field(a.r(0), "mNativeObject") as i64 };
        if h == 0 { return Ok(0); }
        let surf = unsafe { &*(h as usize as *const SurfRc) }.clone();
        // format 0: whatever the surface is for (an ImageReader says, a
        // preview texture is PRIVATE); size 0: the surface's own
        let (mut w, mut h, mut fmt) = (a.i(1), a.i(2), a.i(3));
        {
            let m = surf.borrow();
            if fmt == 0 { fmt = m.line.as_ref().map_or(PRIVATE, |l| l.fmt()); }
            if w == 0 { w = m.w; }
            if h == 0 { h = m.h; }
        }
        vm.ext.fw.cam.next_id += 1;
        let id = vm.ext.fw.cam.next_id;
        vm.ext.fw.cam.consumers.push(Consumer { id, surf, w, h, fmt, once: a.z(4) });
        Ok(id as u64)
    });
    n.n("detach", |vm, a| { vm.ext.fw.cam.consumers.retain(|c| c.id != a.u(0)); Ok(0) });
    n.n("jpeg", |vm, a| {
        let c = &vm.ext.fw.cam;
        if c.w == 0 || c.frame.is_empty() { return Ok(0); }
        let j = jpeg(&c.frame.clone(), c.w as usize, c.h as usize, a.i(0));
        Ok(vm.arr_bytes(&j) as u64)
    });

    // CameraMetadataNative: the store behind the framework's marshaling
    n.class("Landroid/hardware/camera2/impl/CameraMetadataNative;");
    n.n("nativeAllocate", |vm, _| {
        vm.ext.fw.cam.next_meta += 1;
        let id = vm.ext.fw.cam.next_meta;
        vm.ext.fw.cam.meta.insert(id, Meta::default());
        Ok(id as u64)
    });
    n.n("nativeAllocateCopy", |vm, a| {
        let from = a.j(0);
        let copy = vm.ext.fw.cam.meta.get(&from).map(|m| Meta { values: m.values.clone() }).unwrap_or_default();
        vm.ext.fw.cam.next_meta += 1;
        let id = vm.ext.fw.cam.next_meta;
        vm.ext.fw.cam.meta.insert(id, copy);
        Ok(id as u64)
    });
    n.n("nativeClose", |vm, a| { vm.ext.fw.cam.meta.remove(&a.j(0)); Ok(0) });
    n.n("nativeDump", |_, _| Ok(0));
    n.n("nativeGetAllVendorKeys", |vm, _| {
        let c = vm.boot("Ljava/util/ArrayList;");
        let t = vm.t();
        vm.ensure_init(t, c)?;
        super::os::mk(vm, c, "()V", &[])
    });
    n.n("nativeGetEntryCount", |vm, a| Ok(vm.ext.fw.cam.meta.get(&a.j(0)).map_or(0, |m| m.values.len()) as u64));
    n.n("nativeGetTagFromKey", |vm, a| Ok(tag_of(&vm.str_get(a.r(0))) as u32 as u64));
    n.n("nativeGetTagFromKeyLocal", |vm, a| Ok(tag_of(&vm.str_get(a.r(2))) as u32 as u64));
    n.n("nativeGetTypeFromTag", |_, a| Ok(name_of(a.i(0)).map_or(1, type_of) as u64));
    n.n("nativeGetTypeFromTagLocal", |_, a| Ok(name_of(a.i(2)).map_or(1, type_of) as u64));
    n.n("nativeIsEmpty", |vm, a| Ok(vm.ext.fw.cam.meta.get(&a.j(0)).map_or(true, |m| m.values.is_empty()) as u64));
    n.n("nativeReadValues", |vm, a| {
        // (tag, ptr)
        match vm.ext.fw.cam.meta.get(&a.j(1)).and_then(|m| m.values.get(&a.i(0))) {
            Some(v) => { let v = v.clone(); Ok(vm.arr_bytes(&v) as u64) }
            None => { if let Some(name) = name_of(a.i(0)) { vm.log(4, "cam", &format!("metadata miss {name}")); } Ok(0) }
        }
    });
    n.n("nativeWriteValues", |vm, a| {
        // (tag, bytes, ptr); no bytes: the key goes away
        let (tag, ptr) = (a.i(0), a.j(2));
        let bytes = if a.r(1) == 0 { None } else { Some(vm.heap.bytes(a.r(1)).to_vec()) };
        let m = vm.ext.fw.cam.meta.entry(ptr).or_default();
        match bytes { Some(b) => { m.values.insert(tag, b); } None => { m.values.remove(&tag); } }
        Ok(0)
    });
    n.n("nativeSwap", |vm, a| {
        // nativeSwap(long, long): arguments are 32-bit slots and a long
        // takes two, so the second long starts at slot 2, not slot 1.
        // Reading a.j(1) swapped with a garbage pointer and left both
        // objects empty: characteristics, requests and results all
        // arrived blank (WhatsApp OneCamera and Discord's
        // Camera2Enumerator died on the nulls).
        let (x, y) = (a.j(0), a.j(2));
        meta_swap(&mut vm.ext.fw.cam.meta, x, y);
        Ok(0)
    });
    n.n("nativeUpdate", |vm, a| {
        // nativeUpdate(long dst, long src): same two-slot rule
        let (dst, src) = (a.j(0), a.j(2));
        meta_update(&mut vm.ext.fw.cam.meta, dst, src);
        Ok(0)
    });
    n.n("nativeGetBufferSize", |vm, a| Ok(meta_buffer_size(&vm.ext.fw.cam.meta, a.j(0)) as u64));
    // vendor ids only namespace vendor tags, which we do not have
    n.n("nativeSetVendorId", |_, _| Ok(0));
    n.n("nativeSetupGlobalVendorTagDescriptor", |_, _| Ok(0));
    // A parcel of metadata: only its entries, in a form of our own. It is
    // written and read in this process (binder here is a direct call), so
    // the form only has to agree with itself.
    n.n("nativeWriteToParcel", |vm, a| {
        let p = vm.get_field(a.r(0), "mNativePtr") as i64;
        let ptr = a.j(1);
        let m = vm.ext.fw.cam.meta.get(&ptr).map(|m| Meta { values: m.values.clone() }).unwrap_or_default();
        super::os::parcel_put(p, Rc::new(m));
        Ok(0)
    });
    n.n("nativeReadFromParcel", |vm, a| {
        let p = vm.get_field(a.r(0), "mNativePtr") as i64;
        if let Some(m) = super::os::parcel_any::<Meta>(p) {
            let ptr = a.j(1);
            let values = m.values.clone();
            vm.ext.fw.cam.meta.entry(ptr).or_default().values = values;
        }
        Ok(0)
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    fn frame(w: usize, h: usize) -> Vec<u8> {
        let mut f = vec![128u8; w * h * 3 / 2];
        for y in 0..h { for x in 0..w { f[y * w + x] = (x * 255 / w) as u8; } }
        f
    }
    #[test]
    fn colours_and_shapes() {
        // grey stays grey, white is white, black is black
        assert_eq!(yuv_rgb(128, 128, 128) & 0xffffff, 0x828282);
        assert_eq!(yuv_rgb(235, 128, 128) & 0xffffff, 0xffffff);
        assert_eq!(yuv_rgb(16, 128, 128) & 0xffffff, 0);
        let f = frame(64, 48);
        let p = rgba(&f, 64, 48, 32, 32);
        assert_eq!(p.len(), 32 * 32 * 4);
        // centre-cropped, not stretched: the left edge is not the frame's
        assert!(p[0] > 5 && p[0] < 60, "{}", p[0]);
        assert!(p[(31 * 32 + 31) * 4] > 180);
        let b = yuv_bmp(&f, 64, 48, 32, 24);
        assert_eq!((b.w, b.h), (32, 24));
        let shot = b.yuv.as_ref().unwrap();
        let (o, st) = shot.plane(0);
        assert_eq!(st, 32);
        assert!(shot.px[o] < shot.px[o + 31]);
        // U and V planes read back as what was put in (128)
        for k in 1..3 { let (o, _) = shot.plane(k); assert_eq!(shot.px[o], 128); }
        let j = jpeg(&f, 64, 48, 90);
        assert_eq!(&j[..2], &[0xff, 0xd8]);
        assert_eq!(&j[j.len() - 2..], &[0xff, 0xd9]);
    }
    #[test]
    fn tags_agree() {
        for (name, _) in KEYS {
            assert_eq!(name_of(tag_of(name)), Some(*name), "{name}");
        }
        assert_ne!(tag_of("android.lens.facing"), tag_of("android.sensor.orientation"));
    }
    #[test]
    fn legacy_params_and_nv21() {
        assert_eq!(legacy_size(LEGACY_PARAMS), (640, 480));
        let m = legacy_merge(LEGACY_PARAMS, "preview-size=640x480;preview-format=yuv420sp");
        assert_eq!(legacy_size(&m), (640, 480));
        assert!(m.contains("picture-size=960x540"));
        let f = frame(64, 48);
        let mut out = vec![0u8; 32 * 24 * 3 / 2];
        nv21(&f, 64, 48, 32, 24, &mut out);
        assert!(out[0] < out[31]);
        assert_eq!(out[32 * 24], 128);
        assert_eq!(out[32 * 24 + 1], 128);
    }
    #[test]
    fn swap_and_move_semantics() {
        // slot layout: nativeSwap(long, long) puts the second long at
        // slot 2; slot 1 is the high half of the first long
        let (x, y) = (0x1_0000_0005i64, 0x2_0000_0007i64);
        let mut slots = vec![0u32; 4];
        slots[0..2].copy_from_slice(&[x as u32, (x >> 32) as u32]);
        slots[2..4].copy_from_slice(&[y as u32, (y >> 32) as u32]);
        let a = A(slots.as_ptr());
        assert_eq!(a.j(0), x);
        assert_eq!(a.j(2), y);
        assert_ne!(a.j(1), y);

        let mut map: HashMap<i64, Meta> = HashMap::new();
        map.insert(1, Meta { values: HashMap::from([(10, vec![1]), (11, vec![2])]) });
        map.insert(2, Meta { values: HashMap::from([(12, vec![3])]) });
        meta_swap(&mut map, 1, 2);
        assert_eq!(map[&1].values.len(), 1);
        assert_eq!(map[&1].values[&12], vec![3]);
        assert_eq!(map[&2].values.len(), 2);
        // move(): swap a full object with a fresh empty one
        meta_swap(&mut map, 2, 3);
        assert!(map[&2].values.is_empty());
        assert_eq!(map[&3].values.len(), 2);
        // swapping with itself, and with a never-allocated pointer
        meta_swap(&mut map, 3, 3);
        assert_eq!(map[&3].values.len(), 2);
        meta_swap(&mut map, 3, 99);
        assert!(map[&3].values.is_empty());
        assert_eq!(map[&99].values.len(), 2);
    }
    #[test]
    fn update_merges_and_buffer_size() {
        let mut map: HashMap<i64, Meta> = HashMap::new();
        map.insert(1, Meta { values: HashMap::from([(10, vec![1]), (11, vec![2])]) });
        map.insert(2, Meta { values: HashMap::from([(11, vec![9]), (12, vec![3, 3])]) });
        meta_update(&mut map, 1, 2);
        assert_eq!(map[&1].values[&10], vec![1]); // dst-only stays
        assert_eq!(map[&1].values[&11], vec![9]); // src wins
        assert_eq!(map[&1].values[&12], vec![3, 3]);
        assert_eq!(map[&2].values.len(), 2); // src unchanged
        meta_update(&mut map, 1, 1);
        meta_update(&mut map, 1, 42); // missing src: no-op
        assert_eq!(map[&1].values.len(), 3);
        assert!(meta_buffer_size(&map, 1) > meta_buffer_size(&map, 2));
        assert_eq!(meta_buffer_size(&map, 42), 0);
    }
    #[test]
    fn region_set_and_friends_types() {
        for name in ["android.scaler.cropRegionSet", "android.control.aeRegionsSet",
                     "android.control.afRegionsSet", "android.control.awbRegionsSet"] {
            assert_eq!(type_of(name), 0, "{name}");
        }
        for name in ["android.tonemap.curveRed", "android.tonemap.curveGreen",
                     "android.tonemap.curveBlue", "android.statistics.lensShadingCorrectionMap"] {
            assert_eq!(type_of(name), 2, "{name}");
        }
        assert_eq!(type_of("android.statistics.faceRectangles"), 1);
        assert_eq!(type_of("android.sensor.rollingShutterSkew"), 3);
        assert_eq!(type_of("android.request.availablePhysicalCameraRequestKeys"), 1);
        assert_eq!(type_of("android.request.characteristicKeysNeedingPermission"), 1);
        assert_eq!(type_of("android.distortionCorrection.availableModes"), 1);
    }
    #[test]
    fn stream_configurations_are_int32() {
        assert_eq!(type_of("android.scaler.availableStreamConfigurations"), 1);
        assert_eq!(type_of("android.scaler.availableMinFrameDurations"), 3);
        assert_eq!(type_of("android.scaler.availableStallDurations"), 3);
    }
}
