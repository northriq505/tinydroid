//! A shortcut on the Desktop for one app, so it opens like a program of
//! this computer. Plain IShellLinkW through COM, loaded like the rest.
use super::api::*;

type Com = *mut usize; // an interface: a pointer to its vtable
unsafe fn call(obj: Com, slot: usize) -> usize { *((*obj as *const usize).add(slot)) }
unsafe fn release(obj: Com) {
    if !obj.is_null() {
        let f: unsafe extern "system" fn(Com) -> u32 = std::mem::transmute(call(obj, 2));
        f(obj);
    }
}

/// The Desktop folder of this user, wherever Windows keeps it.
fn desktop() -> Option<String> {
    let f = far("shell32.dll", c"SHGetFolderPathW");
    if f == 0 { return std::env::var("USERPROFILE").ok().map(|h| format!("{h}\\Desktop")); }
    let f: unsafe extern "system" fn(H, i32, H, u32, *mut u16) -> i32 = unsafe { std::mem::transmute(f) };
    let mut b = vec![0u16; 32768];
    // CSIDL_DESKTOPDIRECTORY
    if unsafe { f(0, 0x10, 0, 0, b.as_mut_ptr()) } != 0 { return None; }
    let n = b.iter().position(|c| *c == 0).unwrap_or(0);
    Some(String::from_utf16_lossy(&b[..n]))
}

/// The app's picture as an .ico beside the storage: a PNG in an ICO is
/// understood by every Windows that runs this. None if there is no picture.
fn icon(data: &str, pkg: &str, file: &str) -> Option<String> {
    let key = file.trim_start_matches('/').replace('/', "-");
    let png = std::fs::read(format!("{data}\\data\\system\\apps\\{key}.png")).ok()?;
    if png.len() < 24 || &png[..8] != b"\x89PNG\r\n\x1a\n" { return None; }
    let (w, h) = (u32::from_be_bytes(png[16..20].try_into().ok()?), u32::from_be_bytes(png[20..24].try_into().ok()?));
    let dir = format!("{data}\\data\\system\\icons");
    std::fs::create_dir_all(&dir).ok()?;
    let to = format!("{dir}\\{pkg}.ico");
    let mut ico = Vec::with_capacity(22 + png.len());
    ico.extend_from_slice(&[0, 0, 1, 0, 1, 0]); // reserved, icon, one picture
    ico.push(if w >= 256 { 0 } else { w as u8 });
    ico.push(if h >= 256 { 0 } else { h as u8 });
    ico.extend_from_slice(&[0, 0, 1, 0, 32, 0]); // colours, planes, bits
    ico.extend_from_slice(&(png.len() as u32).to_le_bytes());
    ico.extend_from_slice(&22u32.to_le_bytes());
    ico.extend_from_slice(&png);
    std::fs::write(&to, ico).ok()?;
    Some(to)
}

/// Make `Desktop/<label>.lnk` open this app. The profile of the app is read
/// at spawn (profile.rs), so the shortcut only names the app.
pub fn make(data: &str, pkg: &str, label: &str, file: &str) -> Result<String, String> {
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    let desk = desktop().ok_or("no Desktop folder")?;
    let name: String = label.chars().map(|c| if "<>:\"/\\|?*".contains(c) || (c as u32) < 32 { '_' } else { c }).collect();
    let name = name.trim();
    let name = if name.is_empty() { pkg } else { name };
    let to = format!("{desk}\\{name}.lnk");
    let args = format!("--data \"{}\" --open \"{}\"", data.replace('"', ""), file.replace('"', ""));
    unsafe {
        let init = far("ole32.dll", c"CoInitializeEx");
        if init != 0 {
            let init: unsafe extern "system" fn(usize, u32) -> i32 = std::mem::transmute(init);
            init(0, 2 | 4); // apartment, no OLE1
        }
        let create = far("ole32.dll", c"CoCreateInstance");
        if create == 0 { return fallback(&to, &exe.to_string_lossy(), &args, exe.parent().map(|d| d.to_string_lossy().into_owned()).as_deref(), icon(data, pkg, file).as_deref(), "no COM"); }
        // CLSID_ShellLink {00021401-0000-0000-C000-000000000046}, IID_IShellLinkW {000214F9-0000-0000-C000-000000000046}
        // as little-endian words: the C0 byte of Data4 is the low byte of
        // the third word, not the high one
        let clsid: [u32; 4] = [0x00021401, 0x0000_0000, 0x0000_00c0, 0x4600_0000];
        let iid: [u32; 4] = [0x000214f9, 0x0000_0000, 0x0000_00c0, 0x4600_0000];
        let create: unsafe extern "system" fn(*const u32, Com, u32, *const u32, *mut Com) -> i32 = std::mem::transmute(create);
        let mut link: Com = std::ptr::null_mut();
        let hr = create(clsid.as_ptr(), std::ptr::null_mut(), 1, iid.as_ptr(), &mut link);
        if hr != 0 || link.is_null() { return fallback(&to, &exe.to_string_lossy(), &args, exe.parent().map(|d| d.to_string_lossy().into_owned()).as_deref(), icon(data, pkg, file).as_deref(), &format!("ShellLink 0x{:08x}", hr as u32)); }
        let set = |slot: usize, s: &str| {
            let f: unsafe extern "system" fn(Com, *const u16) -> i32 = std::mem::transmute(call(link, slot));
            f(link, wide(s).as_ptr())
        };
        set(20, &exe.to_string_lossy()); // SetPath
        set(11, &args); // SetArguments
        if let Some(dir) = exe.parent() { set(9, &dir.to_string_lossy()); } // SetWorkingDirectory
        set(7, label); // SetDescription
        if let Some(ico) = icon(data, pkg, file) {
            let f: unsafe extern "system" fn(Com, *const u16, i32) -> i32 = std::mem::transmute(call(link, 17)); // SetIconLocation
            f(link, wide(&ico).as_ptr(), 0);
        }
        // IPersistFile {0000010B-0000-0000-C000-000000000046}
        let iid: [u32; 4] = [0x0000010b, 0x0000_0000, 0x0000_00c0, 0x4600_0000];
        let qi: unsafe extern "system" fn(Com, *const u32, *mut Com) -> i32 = std::mem::transmute(call(link, 0));
        let mut file_if: Com = std::ptr::null_mut();
        let hr = qi(link, iid.as_ptr(), &mut file_if);
        let hr = if hr == 0 && !file_if.is_null() {
            let save: unsafe extern "system" fn(Com, *const u16, i32) -> i32 = std::mem::transmute(call(file_if, 6));
            save(file_if, wide(&to).as_ptr(), 1)
        } else { hr };
        release(file_if);
        release(link);
        if hr == 0 { Ok(to) } else { fallback(&to, &exe.to_string_lossy(), &args, exe.parent().map(|d| d.to_string_lossy().into_owned()).as_deref(), icon(data, pkg, file).as_deref(), &format!("writing it 0x{:08x}", hr as u32)) }
    }
}

/// COM would not: WScript.Shell in a hidden PowerShell makes the same
/// shortcut. The error that sent us here rides along if this fails too.
fn fallback(to: &str, exe: &str, args: &str, dir: Option<&str>, ico: Option<&str>, why: &str) -> Result<String, String> {
    let q = |s: &str| s.replace('\'', "''");
    let mut script = format!("$s=(New-Object -ComObject WScript.Shell).CreateShortcut('{}');$s.TargetPath='{}';$s.Arguments='{}';", q(to), q(exe), q(args));
    if let Some(d) = dir { script += &format!("$s.WorkingDirectory='{}';", q(d)); }
    if let Some(i) = ico { script += &format!("$s.IconLocation='{},0';", q(i)); }
    script += "$s.Save()";
    use std::os::windows::process::CommandExt;
    let done = std::process::Command::new("powershell.exe").args(["-NoProfile", "-NonInteractive", "-Command", &script]).creation_flags(0x0800_0000).status();
    match done { Ok(s) if s.success() && std::path::Path::new(to).exists() => Ok(to.to_string()), Ok(s) => Err(format!("{why}, and PowerShell said {}", s.code().map_or("nothing".into(), |c| c.to_string()))), Err(e) => Err(format!("{why}, and no PowerShell: {e}")) }
}
