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
        let opt = match k { "budget" => "--budget", "dpi" => "--dpi", "size" => "--size", "landscape" => "--landscape", "net" => "--net", "fps" => "--fps", _ => continue };
        if given.contains(&opt) || (k == "net" && given.contains(&"--offline")) { continue; }
        let mut did = true;
        match k {
            "budget" => if let Ok(n) = v.parse::<u32>() { cfg.budget_mb = n.clamp(10, 4096); } else { did = false; },
            "dpi" => if let Ok(n) = v.parse::<i32>() { cfg.dpi = n.clamp(120, 640); } else { did = false; },
            "size" => if let Some((w, h)) = v.split_once('x') { if let (Ok(w), Ok(h)) = (w.parse::<i32>(), h.parse::<i32>()) { if (240..=2160).contains(&w) && (240..=3840).contains(&h) { cfg.w = w; cfg.h = h; } else { did = false; } } else { did = false; } } else { did = false; },
            "landscape" => set_prop(cfg, "tinydroid.rotate", if v == "1" { "1" } else { "0" }),
            "net" => cfg.net = v != "0",
            "fps" => if let Ok(n) = v.parse::<u32>() { set_prop(cfg, "tinydroid.fps", &n.to_string()); } else { did = false; },
            _ => did = false,
        }
        if did { laid.push(match k { "budget" => "budget", "dpi" => "dpi", "size" => "size", "landscape" => "landscape", "net" => "net", _ => "fps" }); }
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
    }
}
