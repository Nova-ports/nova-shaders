//! C ABI consumed from Java via the Foreign Function & Memory API
//! (`java.lang.foreign`, final since Java 22; Minecraft 26.1.2 runs Java 25).
//!
//! Buffer protocol mirrors `snprintf`: functions that fill a caller buffer
//! return the *required* length; if it does not fit, nothing is written
//! beyond `cap` and the caller retries with a bigger buffer. Errors return
//! -1 and stash a message retrievable with [`rs_last_error`].
//!
//! Symbols:
//! * `rs_version() -> u32` — `(major << 16) | minor`.
//! * `rs_hash(src, out, cap) -> len|-1` — FNV-1a hex of a source string.
//! * `rs_governor_new(target_fps) -> *mut` / `rs_governor_update(gov, ms) ->
//!   scale` / `rs_governor_tier(gov) -> i32` / `rs_governor_ema_ms(gov) ->
//!   f64` / `rs_governor_free(gov)`.
//! * `rs_preprocess_file(entry, base_dir, defines, tier, minify, out, cap) ->
//!   len|-1` — full pipeline for one pack file (entry is pack-relative).
//! * `rs_tier_defines(tier, out, cap) -> len` — `K=V;K2=V2` text form.
//! * `rs_last_error(out, cap) -> len`.

use crate::cache::ProgramCache;
use crate::governor::Governor;
use crate::optimize::{hash_hex, minify, tier_defines};
use crate::pipeline::{process_one, PackFile, ProcessOptions};
use crate::preprocess::FsResolver;
use std::cell::RefCell;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_double, c_int, c_uint, c_void};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Mutex;

thread_local! {
    static LAST_ERROR: RefCell<String> = RefCell::new(String::new());
}

fn set_error(msg: &str) {
    LAST_ERROR.with(|e| *e.borrow_mut() = msg.to_string());
}

/// Write `text` (+NUL) into the caller buffer if it fits; always return the
/// required length excluding NUL, or -1 on a null/too-small buffer.
fn fill(out: *mut c_char, cap: c_uint, text: &str) -> c_int {
    let need = text.len() as c_int;
    if out.is_null() || cap == 0 {
        return need;
    }
    if (cap as usize) <= text.len() {
        return need;
    }
    let bytes = text.as_bytes();
    unsafe {
        std::ptr::copy_nonoverlapping(bytes.as_ptr(), out as *mut u8, bytes.len());
        *out.add(bytes.len()) = 0;
    }
    need
}

fn read_cstr(ptr: *const c_char) -> Option<String> {
    if ptr.is_null() {
        return None;
    }
    Some(unsafe { CStr::from_ptr(ptr) }.to_string_lossy().into_owned())
}

fn parse_defines(text: Option<&str>) -> Vec<(String, String)> {
    let mut out = Vec::new();
    if let Some(text) = text {
        for pair in text.split(';') {
            let pair = pair.trim();
            if pair.is_empty() {
                continue;
            }
            match pair.split_once('=') {
                Some((k, v)) => out.push((k.trim().to_string(), v.trim().to_string())),
                None => out.push((pair.to_string(), "1".to_string())),
            }
        }
    }
    out
}

// Keep one cache alive for the process; the Java side never manages it
// directly, it just benefits from repeat preprocess calls being free.
static CACHE: Mutex<Option<ProgramCache>> = Mutex::new(None);

fn cache_get(hash: &str) -> Option<String> {
    CACHE.lock().ok()?.as_mut()?.get(hash)
}

fn cache_put(hash: &str, source: &str) {
    if let Ok(mut guard) = CACHE.lock() {
        if guard.is_none() {
            *guard = Some(ProgramCache::new(None, 256));
        }
        if let Some(c) = guard.as_mut() {
            c.put(hash, source);
        }
    }
}

#[no_mangle]
pub extern "C" fn rs_version() -> c_uint {
    (1 << 16) | 0
}

#[no_mangle]
pub extern "C" fn rs_last_error(out: *mut c_char, cap: c_uint) -> c_int {
    let msg = LAST_ERROR.with(|e| e.borrow().clone());
    fill(out, cap, &msg)
}

#[no_mangle]
pub extern "C" fn rs_hash(src: *const c_char, out: *mut c_char, cap: c_uint) -> c_int {
    let result = catch_unwind(AssertUnwindSafe(|| match read_cstr(src) {
        Some(text) => Ok(hash_hex(&text)),
        None => Err("null source".to_string()),
    }));
    match result {
        Ok(Ok(hex)) => fill(out, cap, &hex),
        Ok(Err(e)) => {
            set_error(&e);
            -1
        }
        Err(_) => {
            set_error("panic in rs_hash");
            -1
        }
    }
}

#[no_mangle]
pub extern "C" fn rs_governor_new(target_fps: c_double) -> *mut c_void {
    Box::into_raw(Box::new(Governor::new(target_fps))) as *mut c_void
}

/// Governor with explicit scale range (used by the GUI min-scale setting).
#[no_mangle]
pub extern "C" fn rs_governor_new_ex(
    target_fps: c_double,
    min_scale: c_double,
    max_scale: c_double,
) -> *mut c_void {
    Box::into_raw(Box::new(Governor::with_range(
        target_fps, min_scale, max_scale,
    ))) as *mut c_void
}

#[no_mangle]
pub extern "C" fn rs_governor_update(gov: *mut c_void, frame_ms: c_double) -> c_double {
    if gov.is_null() {
        return 1.0;
    }
    let g = unsafe { &mut *(gov as *mut Governor) };
    g.update(frame_ms)
}

#[no_mangle]
pub extern "C" fn rs_governor_tier(gov: *mut c_void) -> c_int {
    if gov.is_null() {
        return 0;
    }
    let g = unsafe { &*(gov as *const Governor) };
    g.tier().as_u8() as c_int
}

#[no_mangle]
pub extern "C" fn rs_governor_ema_ms(gov: *mut c_void) -> c_double {
    if gov.is_null() {
        return 0.0;
    }
    let g = unsafe { &*(gov as *const Governor) };
    g.ema_ms()
}

#[no_mangle]
pub extern "C" fn rs_governor_free(gov: *mut c_void) {
    if !gov.is_null() {
        unsafe {
            drop(Box::from_raw(gov as *mut Governor));
        }
    }
}

#[no_mangle]
pub extern "C" fn rs_tier_defines(tier: c_int, out: *mut c_char, cap: c_uint) -> c_int {
    let tier = tier.clamp(0, 3) as u8;
    let text = tier_defines(tier)
        .iter()
        .map(|(k, v)| format!("{k}={v}"))
        .collect::<Vec<_>>()
        .join(";");
    fill(out, cap, &text)
}

#[no_mangle]
pub extern "C" fn rs_preprocess_file(
    entry: *const c_char,
    base_dir: *const c_char,
    defines: *const c_char,
    tier: c_int,
    minify_flag: c_int,
    out: *mut c_char,
    cap: c_uint,
) -> c_int {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<String, String> {
        let entry = read_cstr(entry).ok_or("null entry path")?;
        let base = read_cstr(base_dir).ok_or("null base dir")?;
        let defines_text = read_cstr(defines);
        let user_defines = parse_defines(defines_text.as_deref());

        let resolver = FsResolver::new(&base);
        let entry_path = std::path::Path::new(&base).join(&entry);
        let source = std::fs::read_to_string(&entry_path)
            .map_err(|e| format!("cannot read {entry}: {e}"))?;
        let pack_file = PackFile {
            name: entry.replace('\\', "/"),
            source,
        };
        let options = ProcessOptions {
            tier: tier.clamp(0, 3) as u8,
            minify_output: minify_flag != 0,
        };
        let processed = process_one(&pack_file, &user_defines, &options, &|inc, from| {
            resolver.resolve(inc, from)
        })
        .map_err(|e| e.to_string())?;

        if let Some(cached) = cache_get(&processed.hash) {
            return Ok(cached);
        }
        let final_text = if minify_flag != 0 {
            minify(&processed.source)
        } else {
            processed.source.clone()
        };
        cache_put(&processed.hash, &final_text);
        Ok(final_text)
    }));
    match result {
        Ok(Ok(text)) => fill(out, cap, &text),
        Ok(Err(e)) => {
            set_error(&e);
            -1
        }
        Err(_) => {
            set_error("panic in rs_preprocess_file");
            -1
        }
    }
}

// CString import used by nobody yet — keep the symbol surface obvious for
// future buffer-owning APIs without dead-code warnings in release builds.
#[allow(dead_code)]
fn _unused(_: CString) {}
