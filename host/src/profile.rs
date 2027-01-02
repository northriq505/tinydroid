//! What one app gets that the others do not: its own memory budget, density,
//! size, way of holding the device, network and frame rate. One line per app
//! in `data/system/profiles`, written by the home screen's app menu:
//!
//!   com.whatsapp budget=200 dpi=320 landscape=0 net=1 fps=60 size=720x1280
//!
//! Opening an app starts a new process anyway, so this is read once at
//! spawn and laid over the defaults. What the command line says wins.
use tinydroid_core::machine::Config;

/// The package of an opened file. The file is rarely called by its
/// package alone (`com.whatsapp_2.27.1.71-..._apkmirror.com.apk`), so the
/// home screen's note about it (`data/system/apps/<file>.txt`, package on
/// the second line) is asked first; the plain name is the fallback.
pub fn package(data: &str, open: &str) -> Option<String> {
    let open = open.split(" intent:").next()?;
    if let Some(rest) = open.strip_prefix('/') {
        let key = rest.replace('/', "-");
        if let Ok(note) = std::fs::read_to_string(format!("{data}/data/system/apps/{key}.txt")) {
            if let Some(pkg) = note.lines().nth(1).map(str::trim).filter(|p| valid(p)) { return Some(pkg.to_string()); }
        }
    }
    let rest = open.strip_prefix("/data/app/")?;
    let name = rest.split('/').next()?;
    let pkg = name.strip_suffix(".apk").unwrap_or(name);
    valid(pkg).then(|| pkg.to_string())
}
fn valid(pkg: &str) -> bool { pkg.contains('.') && !pkg.starts_with('.') && !pkg.ends_with('.') && pkg.chars().all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '_') }

/// Lay the profile of `pkg` over `cfg`. `given` is what the command line
/// already chose, by option name; those win over the profile. What was
/// laid is returned, so nothing later quietly lays over it again.
pub fn apply(data: &str, pkg: &str, cfg: &mut Config, given: &[&str]) -> Vec<&'static str> {
    let mut laid = Vec::new();
    let Ok(text) = std::fs::read_to_string(format!("{data}/data/system/profiles")) else { return laid };
    let Some(line) = text.lines().find(|l| l.split_whitespace().next() == Some(pkg)) else { return laid };
    for kv in line.split_whitespace().skip(1) {
        let Some((k, v)) = kv.split_once('=') else { continue };
        let opt = match k { "budget" => "--budget", "dpi" => "--dpi", "size" => "--size", "landscape" => "--landscape", "net" => "--net", "fps" => "--fps", "pip" | "root" | "gms" => "", _ => continue };
        if given.contains(&opt) || (k == "net" && given.contains(&"--offline")) { continue; }
        let mut did = true;
        match k {
            "budget" => if let Ok(n) = v.parse::<u32>() { cfg.budget_mb = n.clamp(10, 4096); } else { did = false; },
            "dpi" => if let Ok(n) = v.parse::<i32>() { cfg.dpi = n.clamp(120, 640); } else { did = false; },
            "size" => if let Some((w, h)) = v.split_once('x') { if let (Ok(w), Ok(h)) = (w.parse::<i32>(), h.parse::<i32>()) { if (240..=2160).contains(&w) && (240..=3840).contains(&h) { cfg.w = w; cfg.h = h; } else { did = false; } } else { did = false; } } else { did = false; },
            "landscape" => set_prop(cfg, "tinydroid.rotate", if v == "1" { "1" } else { "0" }),
            "net" => cfg.net = v != "0",
            "fps" => if let Ok(n) = v.parse::<u32>() { set_prop(cfg, "tinydroid.fps", &n.to_string()); } else { did = false; },
            // Tahap 7 helpers, all off unless the profile says 1: a small
            // picture-in-picture window, fake-root presentation (su stub,
            // test-keys; never a real privilege), and microG presentation
            // (signature spoofing for an installed microG, nothing bundled).
            "pip" => set_prop(cfg, "tinydroid.pip", if v == "1" { "1" } else { "0" }),
            "root" => { let on = v == "1"; set_prop(cfg, "tinydroid.root", if on { "1" } else { "0" }); if on { set_prop(cfg, "ro.build.tags", "test-keys"); } },
            "gms" => set_prop(cfg, "tinydroid.gms", if v == "1" { "1" } else { "0" }),
            _ => did = false,
        }
        if did { laid.push(match k { "budget" => "budget", "dpi" => "dpi", "size" => "size", "landscape" => "landscape", "net" => "net", "fps" => "fps", "pip" => "pip", "root" => "root", _ => "gms" }); }
    }
    if !laid.is_empty() { eprintln!("profile of {pkg}: {}", laid.join(" ")); }
    laid
}
fn set_prop(cfg: &mut Config, k: &str, v: &str) {
    cfg.props.retain(|p| p.0 != k);
    cfg.props.push((k.into(), v.into()));
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn packages() {
        assert_eq!(package("", "/data/app/com.whatsapp.apk").as_deref(), Some("com.whatsapp"));
        assert_eq!(package("", "/data/app/com.whatsapp/base.apk").as_deref(), Some("com.whatsapp"));
        assert_eq!(package("", "/data/app/com.whatsapp.apk intent:view").as_deref(), Some("com.whatsapp"));
        assert_eq!(package("", "/system/app/home.apk"), None);
        assert_eq!(package("", ""), None);
        assert_eq!(package("", "/data/app/.hidden.apk"), None);
        // a file named for its version, not its package: the note knows
        let d = std::env::temp_dir().join("tinydroid-profile-test");
        let _ = std::fs::create_dir_all(d.join("data/system/apps"));
        std::fs::write(d.join("data/system/apps/data-app-com.whatsapp_2.27.1.71-270107149_minAPI23(arm64-v8a)(nodpi)_apkmirror.com.apk.txt"), "2 1\ncom.whatsapp\nWhatsApp\n").unwrap();
        assert_eq!(package(d.to_str().unwrap(), "/data/app/com.whatsapp_2.27.1.71-270107149_minAPI23(arm64-v8a)(nodpi)_apkmirror.com.apk").as_deref(), Some("com.whatsapp"));
    }
    #[test]
    fn a_profile_lays_over_defaults_but_not_the_command_line() {
        let d = std::env::temp_dir().join("tinydroid-profile-test");
        let _ = std::fs::create_dir_all(d.join("data/system"));
        std::fs::write(d.join("data/system/profiles"), "com.whatsapp budget=200 dpi=240 landscape=1 net=0 fps=30 size=540x960\norg.other budget=999\n").unwrap();
        let mut cfg = Config::default();
        cfg.net = true;
        apply(d.to_str().unwrap(), "com.whatsapp", &mut cfg, &["--dpi"]);
        assert_eq!(cfg.budget_mb, 200);
        assert_eq!(cfg.dpi, 320); // the command line said so
        assert_eq!((cfg.w, cfg.h), (540, 960));
        assert!(!cfg.net);
        assert!(cfg.props.contains(&("tinydroid.rotate".into(), "1".into())));
        assert!(cfg.props.contains(&("tinydroid.fps".into(), "30".into())));
        let mut cfg = Config::default();
        apply(d.to_str().unwrap(), "org.missing", &mut cfg, &[]);
        assert_eq!(cfg.budget_mb, 50);
        // Tahap 7 helpers ride the same line
        std::fs::write(d.join("data/system/profiles"), "com.video pip=1 root=1 gms=1 size=960x540\n").unwrap();
        let mut cfg = Config::default();
        apply(d.to_str().unwrap(), "com.video", &mut cfg, &[]);
        assert_eq!((cfg.w, cfg.h), (960, 540));
        for (k, v) in [("tinydroid.pip", "1"), ("tinydroid.root", "1"), ("ro.build.tags", "test-keys"), ("tinydroid.gms", "1")] {
            assert!(cfg.props.contains(&(k.into(), v.into())), "{k}");
        }
    }
    #[test]
    fn mapping_is_off_unless_asked() {
        let d = std::env::temp_dir().join("tinydroid-mapping-test");
        let _ = std::fs::create_dir_all(d.join("data/system"));
        std::fs::write(d.join("data/system/profiles"), "com.game keys=1 joy=right look=2 map=E:88,60;Space:88,78;Bad:200,1\ncom.chat budget=100\n").unwrap();
        let m = mapping(d.to_str().unwrap(), "com.game");
        assert!(m.on && m.joy_right && m.look == 2.0);
        assert_eq!(m.points, vec![("E".to_string(), 88.0, 60.0), ("Space".to_string(), 88.0, 78.0)]);
        assert!(!mapping(d.to_str().unwrap(), "com.chat").on);
        assert!(!mapping(d.to_str().unwrap(), "org.missing").on);
    }
}

/// Key mapping for one app (Tahap 3), from the same profile line:
/// `keys=1` starts with mapping on, `joy=right` puts the WASD joystick on
/// the right, `look=2` is mouse-look speed, and `map=E:88,60;Space:88,78`
/// moves single keys (percent of the screen). Off unless asked, so typing
/// in a chat app is never touched.
#[derive(Clone, Debug, PartialEq)]
pub struct Mapping { pub on: bool, pub joy_right: bool, pub look: f32, pub points: Vec<(String, f32, f32)> }
impl Default for Mapping { fn default() -> Mapping { Mapping { on: false, joy_right: false, look: 1.0, points: Vec::new() } } }
pub fn mapping(data: &str, pkg: &str) -> Mapping {
    let mut m = Mapping::default();
    let Ok(text) = std::fs::read_to_string(format!("{data}/data/system/profiles")) else { return m };
    let Some(line) = text.lines().find(|l| l.split_whitespace().next() == Some(pkg)) else { return m };
    for kv in line.split_whitespace().skip(1) {
        let Some((k, v)) = kv.split_once('=') else { continue };
        match k {
            "keys" => m.on = v == "1",
            "joy" => m.joy_right = v == "right",
            "look" => if let Ok(n) = v.parse::<f32>() { m.look = n.clamp(0.25, 4.0); },
            "map" => for one in v.split(';') {
                if let Some((key, at)) = one.split_once(':') {
                    if let Some((x, y)) = at.split_once(',') {
                        if let (Ok(x), Ok(y)) = (x.parse::<f32>(), y.parse::<f32>()) {
                            if (0.0..=100.0).contains(&x) && (0.0..=100.0).contains(&y) && !key.is_empty() { m.points.push((key.to_string(), x, y)); }
                        }
                    }
                }
            },
            _ => {}
        }
    }
    m
}
