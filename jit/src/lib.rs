//! Clean-room on-device x86-32 -> ARM64/x86-64 Lazy JIT engine (`libubjit.a`).
//! Compiles PE32 `.text` functions lazily from the user's legally owned `BurnoutParadise.exe`
//! directly in guest memory (persisting relocatable machine code to an ASLR-safe on-device cache),
//! AND dynamically compiles relocated x86 sound-bank code (AEMS banks) in guest heap memory with
//! live byte-fingerprint validation on re-entry. Zero copyrighted game bytes live in this crate.

pub mod arena;
pub mod cache;
pub mod cpu;
pub mod decoder;
pub mod helpers;
pub mod lower;
pub mod lower_fp;
pub mod mmx;
pub mod sha256;
pub mod x87;

use crate::arena::{CodeTable, WxArena};
use crate::cache::{DiskCache, FLAG_EH_BODY};
use crate::cpu::{RecompCpu, TmJitFn};
use crate::decoder::MappedPe32;
use core::ffi::{c_char, CStr};
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock, RwLock};

extern "C" {
    /// Implemented in `runtime/static_jit.c` when built with `-DPORT_LAZY_JIT`.
    /// Returns 1 if `va` was handled by host (Win32 import thunk, D3D9/D3DX/DSound COM trap,
    /// or behavioral port patch), writing the next VA into `*next_va` (or `*abandoned = 1`
    /// if SEH unwound out of the current frame). Returns 0 for normal guest code.
    fn ub_jit_try_host(va: u32, expected_ret: u32, next_va: *mut u32, abandoned: *mut i32) -> i32;
    fn ub_jit_is_override_va(va: u32) -> i32;
    fn ub_jit_is_dyn_va(va: u32) -> i32;
    fn ub_jit_fatal_unresolved(va: u32, from: u32) -> !;
    fn st_machine_release() -> i32;
    fn st_machine_reacquire(held: i32);
}

/// Releases Burnout's cooperative guest machine lock while Cranelift compiles and persists
/// a function so audio/render threads keep running during cold JIT, then re-acquires it
/// BEFORE `WxArena::emit()` (which mprotects the code page RX -> RW -> RX).
struct MachineLockRelease {
    held: i32,
}
impl MachineLockRelease {
    fn acquire() -> Self {
        let held = unsafe { st_machine_release() };
        Self { held }
    }
}
impl Drop for MachineLockRelease {
    fn drop(&mut self) {
        if self.held != 0 {
            unsafe { st_machine_reacquire(self.held) };
        }
    }
}

#[derive(Clone, Copy)]
struct DynEntry {
    lo: u32,
    hi: u32,
    hash: u64,
    func: TmJitFn,
}

#[inline(always)]
unsafe fn fnv1a_guest(mem_base: usize, lo: u32, hi: u32) -> u64 {
    let len = hi.saturating_sub(lo) as usize;
    let ptr = (mem_base.wrapping_add(lo as usize)) as *const u8;
    // Fast 32-byte sampled fingerprint (head + 2 interior points + tail + len)
    // so hot dynamic AEMS sound-bank calls verify in ~5ns instead of hashing KB per call.
    if len <= 32 {
        let slice = core::slice::from_raw_parts(ptr, len);
        let mut h: u64 = 0xcbf29ce484222325 ^ (len as u64);
        for &b in slice {
            h ^= b as u64;
            h = h.wrapping_mul(0x100000001b3);
        }
        return h;
    }
    let w0 = core::ptr::read_unaligned(ptr as *const u64);
    let w1 = core::ptr::read_unaligned(ptr.add(len / 3) as *const u64);
    let w2 = core::ptr::read_unaligned(ptr.add((len * 2) / 3) as *const u64);
    let w3 = core::ptr::read_unaligned(ptr.add(len - 8) as *const u64);
    let mut h: u64 = 0xcbf29ce484222325 ^ (len as u64);
    for w in [w0, w1, w2, w3] {
        h ^= w;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}

struct JitEngine {
    images: RwLock<Vec<MappedPe32>>,
    override_vas: RwLock<HashSet<u32>>,
    hook_vas: RwLock<HashSet<u32>>,
    main_table: CodeTable,
    unwrapped_table: CodeTable,
    dyn_table: RwLock<HashMap<u32, DynEntry>>,
    arena: WxArena,
    compile_lock: Mutex<()>,
    cache: RwLock<Option<DiskCache>>,
    compiled_count: AtomicU64,
    cached_count: AtomicU64,
    dyn_compiled_count: AtomicU64,
}

impl JitEngine {
    fn new() -> Self {
        Self {
            images: RwLock::new(Vec::new()),
            override_vas: RwLock::new(HashSet::new()),
            hook_vas: RwLock::new(HashSet::new()),
            main_table: CodeTable::new(),
            unwrapped_table: CodeTable::new(),
            dyn_table: RwLock::new(HashMap::new()),
            arena: WxArena::new(),
            compile_lock: Mutex::new(()),
            cache: RwLock::new(None),
            compiled_count: AtomicU64::new(0),
            cached_count: AtomicU64::new(0),
            dyn_compiled_count: AtomicU64::new(0),
        }
    }

    fn is_override(&self, va: u32) -> bool {
        if let Ok(set) = self.override_vas.read() {
            if set.contains(&va) {
                return true;
            }
        }
        unsafe { ub_jit_is_override_va(va) != 0 }
    }

    fn find_or_compile(&self, target: u32, unwrapped: bool) -> Option<TmJitFn> {
        let table = if unwrapped {
            &self.unwrapped_table
        } else {
            &self.main_table
        };
        if let Some(f) = table.get(target) {
            return Some(f);
        }

        // Release the global machine lock BEFORE taking compile_lock so audio/other threads
        // keep running during Cranelift codegen + disk cache write, then re-acquire BEFORE
        // WxArena::emit() so page mprotect (RX -> RW -> RX) is never raced by another thread.
        let (patched, insn_count, reloc_count) = {
            let _ml_release = MachineLockRelease::acquire();
            let _guard = self.compile_lock.lock().unwrap();
            if let Some(f) = table.get(target) {
                return Some(f);
            }

            let imgs = self.images.read().unwrap();
            let pe = imgs.iter().find(|p| p.contains_code(target))?;

            let ov_set = self.override_vas.read().unwrap();
            let decoded = match decoder::decode_function(pe, target, |va| ov_set.contains(&va)) {
                Ok(d) => d,
                Err(e) => {
                    eprintln!("ub_jit decode_err target=0x{target:08x} err={e}");
                    return None;
                }
            };
            drop(ov_set);
            drop(imgs);

            let hook_set = self.hook_vas.read().unwrap();
            let compiled = match lower::compile_function(&decoded, &hook_set) {
                Ok(c) => c,
                Err(e) => {
                    eprintln!("ub_jit compile_err target=0x{target:08x} err={e}");
                    return None;
                }
            };
            drop(hook_set);

            if let Ok(cache_guard) = self.cache.read() {
                if let Some(ref dc) = *cache_guard {
                    let flags = if unwrapped { FLAG_EH_BODY } else { 0 };
                    dc.append(target, flags, &compiled);
                }
            }

            let insn_count = decoded.instructions.len();
            let reloc_count = compiled.relocs.len();
            let mut patched = compiled.bytes;
            if let Err(e) = lower::patch_relocs(&mut patched, &compiled.relocs) {
                eprintln!("ub_jit reloc_err target=0x{target:08x} err={e}");
                return None;
            }
            (patched, insn_count, reloc_count)
        };

        if let Some(f) = table.get(target) {
            return Some(f);
        }

        let ptr = match self.arena.emit(&patched) {
            Ok(p) => p,
            Err(e) => {
                eprintln!("ub_jit arena_err target=0x{target:08x} err={e}");
                return None;
            }
        };

        let func: TmJitFn = unsafe { core::mem::transmute(ptr) };
        table.insert(target, func);
        let n = self.compiled_count.fetch_add(1, Ordering::Relaxed) + 1;
        if n <= 16 || (n & (n - 1)) == 0 {
            eprintln!(
                "ub_jit compiled count={n} target=0x{target:08x} insns={insn_count} bytes={} relocs={reloc_count}",
                patched.len()
            );
        }
        Some(func)
    }

    /// Compile or re-validate dynamically loaded x86 code in guest heap memory (e.g. Burnout AEMS sound banks).
    unsafe fn find_or_compile_dyn(&self, target: u32, mem_base: usize) -> Option<TmJitFn> {
        // Fast path: check existing entry and verify live guest bytes still match.
        if let Ok(map) = self.dyn_table.read() {
            if let Some(entry) = map.get(&target) {
                if fnv1a_guest(mem_base, entry.lo, entry.hi) == entry.hash {
                    return Some(entry.func);
                }
            }
        }

        if ub_jit_is_dyn_va(target) == 0 {
            return None;
        }

        let _guard = self.compile_lock.lock().unwrap();
        if let Ok(map) = self.dyn_table.read() {
            if let Some(entry) = map.get(&target) {
                if fnv1a_guest(mem_base, entry.lo, entry.hi) == entry.hash {
                    return Some(entry.func);
                }
            }
        }

        let win_lo = (target & !0xFFFu32).saturating_sub(0x8000).max(0x10000);
        let win_hi = target.saturating_add(0x20000).min(0x5FFF_0000);
        if win_hi <= target {
            return None;
        }
        let win_ptr = (mem_base.wrapping_add(win_lo as usize)) as *const u8;
        let view = MappedPe32::from_raw_code(win_lo, win_ptr, (win_hi - win_lo) as usize);

        let ov_set = self.override_vas.read().unwrap();
        let decoded = match decoder::decode_function(&view, target, |va| ov_set.contains(&va)) {
            Ok(d) => d,
            Err(e) => {
                eprintln!("ub_jit dyn decode_err target=0x{target:08x} err={e}");
                return None;
            }
        };
        drop(ov_set);

        let mut min_pc = u32::MAX;
        let mut max_end = 0u32;
        for (&pc, ins) in &decoded.instructions {
            min_pc = min_pc.min(pc);
            max_end = max_end.max(ins.next_ip() as u32);
        }
        if min_pc >= max_end {
            return None;
        }
        let hash = fnv1a_guest(mem_base, min_pc, max_end);

        let hook_set = self.hook_vas.read().unwrap();
        let compiled = match lower::compile_function(&decoded, &hook_set) {
            Ok(c) => c,
            Err(e) => {
                eprintln!("ub_jit dyn compile_err target=0x{target:08x} err={e}");
                return None;
            }
        };
        drop(hook_set);

        let mut patched = compiled.bytes;
        if let Err(e) = lower::patch_relocs(&mut patched, &compiled.relocs) {
            eprintln!("ub_jit dyn reloc_err target=0x{target:08x} err={e}");
            return None;
        }

        let ptr = match self.arena.emit(&patched) {
            Ok(p) => p,
            Err(e) => {
                eprintln!("ub_jit dyn arena_err target=0x{target:08x} err={e}");
                return None;
            }
        };

        let func: TmJitFn = core::mem::transmute(ptr);
        self.dyn_table.write().unwrap().insert(
            target,
            DynEntry {
                lo: min_pc,
                hi: max_end,
                hash,
                func,
            },
        );
        let dn = self.dyn_compiled_count.fetch_add(1, Ordering::Relaxed) + 1;
        if dn <= 16 || (dn & (dn - 1)) == 0 {
            eprintln!(
                "ub_jit dyn_compiled count={dn} target=0x{target:08x} span=0x{min_pc:08x}..0x{max_end:08x} insns={} bytes={}",
                decoded.instructions.len(),
                patched.len()
            );
        }
        Some(func)
    }

    #[inline(always)]
    unsafe fn run_loop(
        &self,
        cpu: *mut RecompCpu,
        mem_base: usize,
        target_va: u32,
        expected_ret: u32,
        esp_limit: u32,
        first_unwrapped: bool,
    ) -> i32 {
        let mut va = target_va;
        let mut unwrap_once = first_unwrapped;

        while va != expected_ret {
            if esp_limit != 0 && (*cpu).c_esp > esp_limit {
                return 1;
            }

            if unwrap_once {
                unwrap_once = false;
                if let Some(f) = self.find_or_compile(va, true) {
                    (*cpu).c_cur_func = va;
                    va = f(cpu, mem_base);
                    continue;
                }
                ub_jit_fatal_unresolved(va, (*cpu).c_cur_func);
            }

            // Ultra-fast probe-0 path for normal compiled static PE functions
            // (overrides, imports, COM traps, and dynamic heap code never live in main_table).
            if va < 0x1000_0000 {
                if let Some(f) = self.main_table.get(va) {
                    (*cpu).c_cur_func = va;
                    va = f(cpu, mem_base);
                    continue;
                }
            } else if va < 0x6000_0000 {
                // Fast path for already-compiled dynamic heap code (AEMS sound banks).
                if let Ok(map) = self.dyn_table.read() {
                    if let Some(entry) = map.get(&va) {
                        if fnv1a_guest(mem_base, entry.lo, entry.hi) == entry.hash {
                            let f = entry.func;
                            drop(map);
                            (*cpu).c_cur_func = va;
                            va = f(cpu, mem_base);
                            continue;
                        }
                    }
                }
            }

            // Check Win32 imports, D3D9/D3DX/DSound COM traps, and behavioral port hooks.
            let mut next_va: u32 = 0;
            let mut abandoned: i32 = 0;
            if ub_jit_try_host(va, expected_ret, &mut next_va, &mut abandoned) != 0 {
                va = next_va;
                if abandoned != 0 && esp_limit != 0 {
                    return 1;
                }
                continue;
            }

            // Normal static PE code: compile lazily into `main_table` + disk cache.
            let is_ov = self.is_override(va);
            if let Some(f) = self.find_or_compile(va, is_ov) {
                (*cpu).c_cur_func = va;
                va = f(cpu, mem_base);
                continue;
            }

            // Dynamic heap code (Burnout AEMS sound banks loaded into guest heap at runtime).
            if let Some(f) = self.find_or_compile_dyn(va, mem_base) {
                (*cpu).c_cur_func = va;
                va = f(cpu, mem_base);
                continue;
            }

            ub_jit_fatal_unresolved(va, (*cpu).c_cur_func);
        }
        0
    }
}

static ENGINE: OnceLock<JitEngine> = OnceLock::new();

#[inline(always)]
fn engine() -> &'static JitEngine {
    if let Some(e) = ENGINE.get() {
        return e;
    }
    ENGINE.get_or_init(JitEngine::new)
}

pub(crate) fn main_table_slots_addr() -> u64 {
    engine().main_table.slots_ptr() as u64
}

#[no_mangle]
pub unsafe extern "C" fn ub_jit_init(
    cache_dir: *const c_char,
    exe_base: u32,
    exe_ptr: *const u8,
    exe_size: u32,
    override_vas: *const u32,
    override_count: u32,
    hook_vas: *const u32,
    hook_count: u32,
) -> i32 {
    let eng = engine();
    if !override_vas.is_null() && override_count > 0 {
        let mut set = eng.override_vas.write().unwrap();
        let slice = core::slice::from_raw_parts(override_vas, override_count as usize);
        for &va in slice {
            set.insert(va);
        }
    }
    let mut sorted_hooks: Vec<u32> = Vec::new();
    if !hook_vas.is_null() && hook_count > 0 {
        let mut set = eng.hook_vas.write().unwrap();
        let slice = core::slice::from_raw_parts(hook_vas, hook_count as usize);
        for &va in slice {
            if set.insert(va) {
                sorted_hooks.push(va);
            }
        }
        sorted_hooks.sort_unstable();
    }

    if exe_ptr.is_null() || exe_size < 0x1000 {
        return -1;
    }

    let pe = MappedPe32::from_memory(exe_base, exe_ptr, exe_size as usize);
    let code_lo = pe.code_lo;
    let code_hi = pe.code_hi;
    {
        let mut imgs = eng.images.write().unwrap();
        imgs.retain(|m| m.base != exe_base);
        imgs.insert(0, pe);
    }

    let fp_len = (exe_size as usize).min(4 * 1024 * 1024);
    let fp_slice = core::slice::from_raw_parts(exe_ptr, fp_len);
    let base_digest = sha256::sha256(fp_slice);
    let sha16 = if sorted_hooks.is_empty() {
        sha256::hex16(&base_digest)
    } else {
        let mut combined = Vec::with_capacity(32 + 2 + sorted_hooks.len() * 4);
        combined.extend_from_slice(&base_digest);
        combined.extend_from_slice(b"|H");
        for va in &sorted_hooks {
            combined.extend_from_slice(&va.to_le_bytes());
        }
        sha256::hex16(&sha256::sha256(&combined))
    };

    if !cache_dir.is_null() {
        if let Ok(dir) = CStr::from_ptr(cache_dir).to_str() {
            let (dc, loaded) = DiskCache::open_and_load(
                dir,
                &sha16,
                exe_size as u64,
                &eng.arena,
                &eng.main_table,
                &eng.unwrapped_table,
            );
            eng.cached_count.store(loaded, Ordering::Relaxed);
            *eng.cache.write().unwrap() = dc;
        }
    }

    eprintln!(
        "ub_jit_init base=0x{exe_base:08x} size=0x{exe_size:x} code=0x{code_lo:08x}..0x{code_hi:08x} ov={override_count} hooks={} sha16={sha16} cached={}",
        sorted_hooks.len(),
        eng.cached_count.load(Ordering::Relaxed)
    );
    0
}

#[no_mangle]
pub unsafe extern "C" fn ub_jit_add_image(base: u32, ptr: *const u8, size: u32) -> i32 {
    if ptr.is_null() || size < 0x1000 {
        return -1;
    }
    let pe = MappedPe32::from_memory(base, ptr, size as usize);
    eprintln!(
        "ub_jit_add_image base=0x{base:08x} size=0x{size:x} code=0x{:08x}..0x{:08x}",
        pe.code_lo, pe.code_hi
    );
    engine().images.write().unwrap().push(pe);
    0
}

#[no_mangle]
pub unsafe extern "C" fn ub_jit_call(
    cpu: *mut RecompCpu,
    mem_base: usize,
    target_va: u32,
    expected_ret: u32,
) {
    engine().run_loop(cpu, mem_base, target_va, expected_ret, 0, false);
}

#[no_mangle]
pub unsafe extern "C" fn ub_jit_call_until(
    cpu: *mut RecompCpu,
    mem_base: usize,
    target_va: u32,
    expected_ret: u32,
    esp_limit: u32,
) -> i32 {
    engine().run_loop(cpu, mem_base, target_va, expected_ret, esp_limit, false)
}

#[no_mangle]
pub unsafe extern "C" fn ub_jit_run_unwrapped(
    cpu: *mut RecompCpu,
    mem_base: usize,
    target_va: u32,
    expected_ret: u32,
) {
    engine().run_loop(cpu, mem_base, target_va, expected_ret, 0, true);
}

#[no_mangle]
pub unsafe extern "C" fn ub_jit_fp_push(cpu: *mut RecompCpu, val: f64) {
    (*cpu).fp_push(val);
}

#[no_mangle]
pub unsafe extern "C" fn ub_jit_stats(compiled_out: *mut u64, cached_out: *mut u64, dyn_out: *mut u64) {
    let eng = engine();
    if !compiled_out.is_null() {
        *compiled_out = eng.compiled_count.load(Ordering::Relaxed);
    }
    if !cached_out.is_null() {
        *cached_out = eng.cached_count.load(Ordering::Relaxed);
    }
    if !dyn_out.is_null() {
        *dyn_out = eng.dyn_compiled_count.load(Ordering::Relaxed);
    }
}

#[no_mangle]
pub unsafe extern "C" fn ub_jit_clear_cache(cache_dir: *const c_char) -> i32 {
    if cache_dir.is_null() {
        return 0;
    }
    let Ok(dir) = CStr::from_ptr(cache_dir).to_str() else {
        return 0;
    };
    DiskCache::clear_dir(dir) as i32
}
