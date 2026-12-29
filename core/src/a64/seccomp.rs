//! seccomp filters: a program may ask the kernel to look at every system call it makes and to
//! refuse some, or to hand them to a SIGSYS handler of its own instead. Android's zygote does
//! the first, and a program that runs another Android inside itself does the second: it traps
//! the calls that must see the inner system's files and redirects them there. Without this the
//! filter was answered with success and never applied, so such a program believed its guest
//! paths were being redirected while they went to this device's own filesystem.
//!
//! What is here is the classic BPF machine that Linux runs for a filter, over the same
//! seccomp_data, and the actions a filter may answer with. SECCOMP_RET_USER_NOTIF and
//! SECCOMP_RET_TRACE need somebody outside the program to answer, which there is not, so they
//! answer ENOSYS. A filter is inherited by the children a program makes here; one that becomes
//! another program through execve starts without it, because that program is a process of its
//! own and nothing carries the filter over yet.
use super::proc::*;
use crate::vm::*;

/// One instruction of a filter: code, the two jump offsets, and a constant.
pub type Insn = (u16, u8, u8, u32);
pub type Filter = Vec<Insn>;

const ALLOW: u32 = 0x7fff_0000;
const LOG: u32 = 0x7ffc_0000;
const TRACE: u32 = 0x7ff0_0000;
const USER_NOTIF: u32 = 0x7fc0_0000;
const ERRNO: u32 = 0x0005_0000;
const TRAP: u32 = 0x0003_0000;
/// AUDIT_ARCH_AARCH64, what a filter expects to find in seccomp_data.
const ARCH: u32 = 0xc000_00b7;
const EINVAL: i64 = -22;
const EACCES: i64 = -13;
const ENOSYS: i64 = -38;
const EOPNOTSUPP: i64 = -95;

/// What the filters of this process say about a system call. None: there are no filters.
pub enum Said { Allow, Errno(u32), Trap(u32), Kill }
pub fn decide(filters: &[Filter], nr: u64, ip: u64, a: &[u64; 6]) -> Option<Said> {
    if filters.is_empty() { return None; }
    // struct seccomp_data { int nr; __u32 arch; __u64 instruction_pointer; __u64 args[6]; }
    let mut data = [0u8; 64];
    data[0..4].copy_from_slice(&(nr as u32).to_le_bytes());
    data[4..8].copy_from_slice(&ARCH.to_le_bytes());
    data[8..16].copy_from_slice(&ip.to_le_bytes());
    for (i, v) in a.iter().enumerate() { data[16 + i * 8..24 + i * 8].copy_from_slice(&v.to_le_bytes()); }
    // With several filters the most severe answer wins, as in Linux.
    let rank = |r: u32| match r & 0xffff_0000 { 0x8000_0000 => 6, 0 => 5, TRAP => 4, ERRNO => 3, USER_NOTIF => 2, TRACE => 1, ALLOW | LOG => 0, _ => 5 };
    let mut best = ALLOW;
    for f in filters { let r = run(f, &data); if rank(r) > rank(best) { best = r; } }
    Some(match best & 0xffff_0000 {
        ALLOW | LOG => Said::Allow,
        ERRNO => Said::Errno((best & 0xffff).min(4095)),
        TRAP => Said::Trap(best & 0xffff),
        TRACE | USER_NOTIF => Said::Errno((-ENOSYS) as u32),
        _ => Said::Kill, // KILL_THREAD and KILL_PROCESS alike: this process ends
    })
}

/// The BPF machine. A program that was checked when it was installed cannot jump out of
/// itself; one that divides by nothing answers 0, which for seccomp is KILL_THREAD.
fn run(prog: &[Insn], data: &[u8; 64]) -> u32 {
    let (mut a, mut x, mut mem) = (0u32, 0u32, [0u32; 16]);
    // seccomp_data is a struct in the processor's own byte order, not a packet: a word load
    // at the offset of nr gives the number itself, as every filter that exists expects
    let load = |at: u32, n: u32| -> u32 { let mut v = 0u32; for i in 0..n { if let Some(b) = data.get((at + i) as usize) { v |= (*b as u32) << (8 * i); } } v };
    let mut pc = 0usize;
    loop {
        let Some(&(code, jt, jf, k)) = prog.get(pc) else { return 0 };
        pc += 1;
        let (class, op, src_x) = (code & 7, code & 0xf0, code & 8 != 0);
        let v = if src_x { x } else { k };
        match class {
            0 | 1 => { // LD, LDX
                let n = match code & 0x18 { 0x08 => 2, 0x10 => 1, _ => 4 };
                let got = match code & 0xe0 {
                    0x00 => k,                                        // IMM
                    0x20 => load(k, n),                               // ABS
                    0x40 => load(x.wrapping_add(k), n),               // IND
                    0x60 => mem.get(k as usize).copied().unwrap_or(0), // MEM
                    0x80 => 64,                                       // LEN
                    0xa0 => (load(k, 1) & 0x0f) * 4,                  // MSH
                    _ => return 0,
                };
                if class == 0 { a = got; } else { x = got; }
            }
            2 => if let Some(m) = mem.get_mut(k as usize) { *m = a; },  // ST
            3 => if let Some(m) = mem.get_mut(k as usize) { *m = x; },  // STX
            4 => { // ALU
                a = match op {
                    0x00 => a.wrapping_add(v), 0x10 => a.wrapping_sub(v), 0x20 => a.wrapping_mul(v),
                    0x30 => if v == 0 { return 0; } else { a / v },
                    0x40 => a | v, 0x50 => a & v,
                    0x60 => a.wrapping_shl(v & 31), 0x70 => a.wrapping_shr(v & 31),
                    0x80 => (!a).wrapping_add(1),
                    0x90 => if v == 0 { return 0; } else { a % v },
                    0xa0 => a ^ v,
                    _ => return 0,
                };
            }
            5 => { // JMP
                let yes = match op {
                    0x00 => { pc = pc.wrapping_add(k as usize); continue; } // JA
                    0x10 => a == v, 0x20 => a > v, 0x30 => a >= v, 0x40 => a & v != 0,
                    _ => return 0,
                };
                pc += if yes { jt } else { jf } as usize;
            }
            6 => return if code & 0x10 != 0 { a } else { k }, // RET A, RET K
            7 => match code { 0x07 => x = a, 0x87 => a = x, _ => return 0 }, // TAX, TXA
            _ => return 0,
        }
    }
}

/// Is this a program the machine can run, that stays inside itself and ends in a RET?
fn sound(prog: &[Insn]) -> bool {
    if prog.is_empty() || prog.len() > 4096 || prog.last().is_none_or(|i| i.0 & 7 != 6) { return false; }
    prog.iter().enumerate().all(|(pc, &(code, jt, jf, k))| {
        let inside = |to: usize| to < prog.len();
        match code & 7 {
            0 | 1 => matches!(code & 0xe0, 0x00 | 0x20 | 0x40 | 0x60 | 0x80 | 0xa0) && (code & 0xe0 != 0x60 || k < 16),
            2 | 3 => k < 16,
            4 => matches!(code & 0xf0, 0x00 | 0x10 | 0x20 | 0x30 | 0x40 | 0x50 | 0x60 | 0x70 | 0x80 | 0x90 | 0xa0),
            5 => match code & 0xf0 {
                0x00 => inside(pc + 1 + k as usize),
                0x10 | 0x20 | 0x30 | 0x40 => inside(pc + 1 + jt as usize) && inside(pc + 1 + jf as usize),
                _ => false,
            },
            6 => true,
            7 => matches!(code, 0x07 | 0x87),
            _ => false,
        }
    })
}

/// Install the filter that a struct sock_fprog at `at` points to. An errno, or 0.
/// Linux wants no_new_privs (or a capability nobody here has) before it takes a filter.
pub fn install(vm: &mut Vm, at: u64) -> i64 {
    if !vm.proc().no_new_privs { return EACCES; }
    let read = super::trap::catch(|| {
        let (len, ptr) = (r32(at) & 0xffff, r64(at + 8));
        if len == 0 || len > 4096 || ptr == 0 { return None; }
        let mut prog = Vec::with_capacity(len as usize);
        for i in 0..len as u64 {
            let p = ptr + i * 8;
            prog.push(((r32(p) & 0xffff) as u16, (r32(p) >> 16) as u8, (r32(p) >> 24) as u8, r32(p + 4)));
        }
        Some(prog)
    }).flatten();
    let Some(prog) = read else { return EINVAL };
    if !sound(&prog) { return EINVAL; }
    let p = vm.proc();
    if p.seccomp.iter().map(|f| f.len()).sum::<usize>() + prog.len() > 32768 { return EINVAL; }
    p.seccomp.push(prog);
    0
}

/// The seccomp system call itself (277).
pub fn syscall(vm: &mut Vm, a: &[u64; 6]) -> i64 {
    match a[0] {
        // SECCOMP_SET_MODE_FILTER; TSYNC and LOG change nothing here, because every thread
        // of the process already shares the one list of filters. A listener is not there.
        1 if a[1] & !0x07 == 0 => install(vm, a[2]),
        // SECCOMP_GET_ACTION_AVAIL: is this action one that works here?
        2 => match super::trap::catch(|| r32(a[2])) {
            Some(act) if matches!(act & 0xffff_0000, ALLOW | LOG | ERRNO | TRAP | 0x8000_0000 | 0) => 0,
            Some(_) => EOPNOTSUPP,
            None => -14, // EFAULT
        },
        _ => EINVAL, // strict mode and the rest are not there
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn data(nr: u32, ip: u64) -> [u8; 64] {
        let mut d = [0u8; 64];
        d[0..4].copy_from_slice(&nr.to_le_bytes());
        d[4..8].copy_from_slice(&ARCH.to_le_bytes());
        d[8..16].copy_from_slice(&ip.to_le_bytes());
        d
    }
    #[test]
    fn a_filter_like_the_one_that_redirects_paths() {
        // arch must be aarch64, calls from the runner's own image (0x20_00000000..) pass,
        // openat (56) from anywhere else is trapped, everything else passes
        let prog = vec![
            (0x20, 0, 0, 4),              // LD arch
            (0x15, 0, 6, ARCH),           // JEQ aarch64, else kill
            (0x20, 0, 0, 12),             // LD instruction_pointer, high half
            (0x15, 3, 0, 0x20),           // JEQ runner image, then allow
            (0x20, 0, 0, 0),              // LD nr
            (0x15, 0, 1, 56),             // JEQ openat, then trap
            (0x06, 0, 0, TRAP),
            (0x06, 0, 0, ALLOW),
            (0x06, 0, 0, 0),              // KILL_THREAD
        ];
        assert!(sound(&prog));
        assert_eq!(run(&prog, &data(56, 0x7f00_1000)), TRAP);
        assert_eq!(run(&prog, &data(56, 0x20_0000_1000)), ALLOW);
        assert_eq!(run(&prog, &data(63, 0x7f00_1000)), ALLOW);
        let mut wrong = data(56, 0x7f00_1000);
        wrong[4..8].copy_from_slice(&0xc000_003eu32.to_le_bytes());
        assert_eq!(run(&prog, &wrong), 0);
    }
    #[test]
    fn the_most_severe_answer_wins() {
        let allow = vec![(0x06, 0, 0, ALLOW)];
        let errno = vec![(0x06, 0, 0, ERRNO | 13)];
        let trap = vec![(0x06, 0, 0, TRAP | 7)];
        assert!(matches!(decide(&[allow.clone(), errno], 56, 0, &[0; 6]), Some(Said::Errno(13))));
        assert!(matches!(decide(&[allow, trap], 56, 0, &[0; 6]), Some(Said::Trap(7))));
        assert!(decide(&[], 56, 0, &[0; 6]).is_none());
    }
    #[test]
    fn a_program_that_jumps_out_of_itself_is_refused() {
        assert!(!sound(&[(0x05, 0, 0, 9), (0x06, 0, 0, ALLOW)]));
        assert!(!sound(&[(0x20, 0, 0, 0)])); // no RET at the end
        assert!(!sound(&[]));
    }
}
