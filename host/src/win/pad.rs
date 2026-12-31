//! A gamepad on the computer (Tahap 3): XInput, loaded when it is there,
//! polled on the beat of the window. Buttons become Android keycodes, the
//! sticks axes -1..1. No controller is the normal case and costs one call.
//! A DS4 reaches XInput through the usual wrappers; Northriq Pad already
//! presents itself as an Xbox pad.
use super::api::far;
use std::time::{Duration, Instant};

/// What the pad says now: buttons as a bitmask of Android keycodes is too
/// wide, so buttons travel as (keycode, down) changes and axes as values.
#[derive(Clone, Copy, PartialEq, Debug, Default)]
pub struct Axes { pub lx: f32, pub ly: f32, pub rx: f32, pub ry: f32, pub hat_x: f32, pub hat_y: f32, pub lt: f32, pub rt: f32 }

/// XInput button bit -> Android keycode.
const BUTTONS: [(u16, i32); 14] = [
    (0x0001, 19),  // dpad up
    (0x0002, 20),  // dpad down
    (0x0004, 21),  // dpad left
    (0x0008, 22),  // dpad right
    (0x0010, 108), // start
    (0x0020, 109), // back/select
    (0x0040, 106), // left thumb
    (0x0080, 107), // right thumb
    (0x0100, 102), // left shoulder
    (0x0200, 103), // right shoulder
    (0x1000, 96),  // A
    (0x2000, 97),  // B
    (0x4000, 99),  // X
    (0x8000, 100), // Y
];
const KEY_LT: i32 = 104;
const KEY_RT: i32 = 105;

fn stick(v: i16) -> f32 {
    let x = v as f32 / 32767.0;
    let x = x.clamp(-1.0, 1.0);
    if x.abs() < 0.18 { 0.0 } else { (x - x.signum() * 0.18) / 0.82 }
}
/// One XInput state -> axes and the full set of pressed Android keycodes.
pub fn translate(buttons: u16, lt: u8, rt: u8, lx: i16, ly: i16, rx: i16, ry: i16) -> (Axes, Vec<i32>) {
    let mut keys: Vec<i32> = BUTTONS.iter().filter(|(bit, _)| buttons & bit != 0).map(|(_, k)| *k).collect();
    if lt > 30 { keys.push(KEY_LT); }
    if rt > 30 { keys.push(KEY_RT); }
    let axes = Axes {
        lx: stick(lx), ly: -stick(ly), rx: stick(rx), ry: -stick(ry),
        hat_x: (buttons & 0x0008 != 0) as i32 as f32 - (buttons & 0x0004 != 0) as i32 as f32,
        hat_y: (buttons & 0x0002 != 0) as i32 as f32 - (buttons & 0x0001 != 0) as i32 as f32,
        lt: lt as f32 / 255.0, rt: rt as f32 / 255.0,
    };
    (axes, keys)
}

#[repr(C)]
#[derive(Default)]
struct State { packet: u32, buttons: u16, lt: u8, rt: u8, lx: i16, ly: i16, rx: i16, ry: i16 }

pub struct Pad {
    get: Option<unsafe extern "system" fn(u32, *mut State) -> u32>,
    tried: bool,
    at: Option<Instant>,
    connected: bool,
    keys: Vec<i32>,
    axes: Axes,
}
impl Default for Pad {
    fn default() -> Pad { Pad { get: None, tried: false, at: None, connected: false, keys: Vec::new(), axes: Axes::default() } }
}
impl Pad {
    /// Lines for the guest ("b 0 96", "a ...") and whether one just arrived.
    /// Empty most of the time: nothing changed, or there is no pad.
    pub fn poll(&mut self) -> (Vec<String>, Option<bool>) {
        if self.at.is_some_and(|t| t.elapsed() < Duration::from_millis(8)) { return (Vec::new(), None); }
        self.at = Some(Instant::now());
        if !self.tried {
            self.tried = true;
            for dll in ["xinput1_4.dll", "xinput1_3.dll", "xinput9_1_0.dll"] {
                let f = far(dll, c"XInputGetState");
                if f != 0 { self.get = Some(unsafe { std::mem::transmute(f) }); break; }
            }
        }
        let Some(get) = self.get else { return (Vec::new(), None) };
        let mut st = State::default();
        // the first pad that answers wins
        let ok = (0..4).any(|i| unsafe { get(i, &mut st) } == 0);
        if !ok {
            if self.connected {
                self.connected = false;
                let mut out: Vec<String> = self.keys.drain(..).map(|k| format!("b 1 {k}")).collect();
                out.push("a 0 0 0 0 0 0 0 0".into());
                self.axes = Axes::default();
                return (out, Some(false));
            }
            return (Vec::new(), None);
        }
        let arrived = if self.connected { None } else { self.connected = true; Some(true) };
        let (axes, keys) = translate(st.buttons, st.lt, st.rt, st.lx, st.ly, st.rx, st.ry);
        let mut out = Vec::new();
        for k in &keys { if !self.keys.contains(k) { out.push(format!("b 0 {k}")); } }
        for k in &self.keys { if !keys.contains(k) { out.push(format!("b 1 {k}")); } }
        self.keys = keys;
        let moved = [axes.lx - self.axes.lx, axes.ly - self.axes.ly, axes.rx - self.axes.rx, axes.ry - self.axes.ry, axes.hat_x - self.axes.hat_x, axes.hat_y - self.axes.hat_y, axes.lt - self.axes.lt, axes.rt - self.axes.rt].iter().any(|d| d.abs() > 0.01);
        if moved || arrived == Some(true) {
            self.axes = axes;
            out.push(format!("a {:.3} {:.3} {:.3} {:.3} {:.0} {:.0} {:.3} {:.3}", axes.lx, axes.ly, axes.rx, axes.ry, axes.hat_x, axes.hat_y, axes.lt, axes.rt));
        }
        (out, arrived)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn buttons_and_sticks_translate() {
        let (a, k) = translate(0x1000 | 0x0008 | 0x0100, 200, 0, 32767, -32767, 1000, 0);
        assert_eq!(k, vec![22, 102, 96, 104]);
        assert_eq!(a.lx, 1.0);
        assert_eq!(a.ly, 1.0); // pushed up is -1 in Android
        assert_eq!(a.rx, 0.0); // inside the deadzone
        assert_eq!(a.hat_x, 1.0);
        assert!(a.lt > 0.7 && a.rt == 0.0);
        let (a, k) = translate(0, 0, 0, 0, 0, 0, 0);
        assert!(k.is_empty() && a == Axes::default());
    }
}
