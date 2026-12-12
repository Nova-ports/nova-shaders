//! Semantics-preserving source optimizations applied after preprocessing.
//!
//! These are deliberately conservative: no AST rewriting (that is the GPU
//! driver's job, done far better with the actual hardware in hand). What we
//! do shrink is everything *around* the shader — dead `#ifdef` branches are
//! already gone (see [`crate::preprocess`]), comments and blank lines are
//! stripped, and quality-tier defines are injected so packs that branch on
//! `#ifdef RS_LOW`-style switches compile the cheap variant. Smaller inputs
//! also mean faster driver compiles and a stable content hash for caching.

use crate::preprocess::PpOutput;

/// Assemble the final GLSL text: `#version` first (GLSL requires it to be
/// the very first line), then injected profile defines, then the body.
pub fn assemble(output: &PpOutput, injected_defines: &[(String, String)]) -> String {
    let mut out = String::new();
    if let Some(version) = &output.version {
        out.push('#');
        out.push_str(version);
        out.push('\n');
    }
    for (name, value) in injected_defines {
        out.push_str(&format!("#define {name} {value}\n"));
    }
    out.push_str(&output.body);
    if !out.ends_with('\n') {
        out.push('\n');
    }
    out
}

/// Quality-tier defines understood by packs that opt in. `RS_TIER` is always
/// emitted; `RS_LOW` / `RS_ULTRA_LOW` are marker macros so a pack can write
/// `#ifdef RS_LOW … #endif` around its expensive effects.
pub fn tier_defines(tier: u8) -> Vec<(String, String)> {
    let mut defs = vec![("RS_TIER".to_string(), tier.to_string())];
    if tier >= 2 {
        defs.push(("RS_LOW".to_string(), "1".to_string()));
    }
    if tier >= 3 {
        defs.push(("RS_ULTRA_LOW".to_string(), "1".to_string()));
    }
    defs
}

/// Strip `//` and `/* … */` comments, respecting double-quoted strings
/// (GLSL itself has none, but `#include`-adjacent text and debug defines do).
pub fn strip_comments(src: &str) -> String {
    let bytes = src.as_bytes();
    let mut out = String::with_capacity(src.len());
    let mut i = 0;
    #[derive(PartialEq)]
    enum Mode {
        Normal,
        Line,
        Block,
        Str,
    }
    let mut mode = Mode::Normal;
    while i < bytes.len() {
        let b = bytes[i];
        let next = bytes.get(i + 1).copied();
        match mode {
            Mode::Normal => {
                if b == b'/' && next == Some(b'/') {
                    mode = Mode::Line;
                    i += 2;
                } else if b == b'/' && next == Some(b'*') {
                    mode = Mode::Block;
                    i += 2;
                } else if b == b'"' {
                    mode = Mode::Str;
                    out.push('"');
                    i += 1;
                } else {
                    let len = utf8_len(b);
                    let end = (i + len).min(bytes.len());
                    out.push_str(&src[i..end]);
                    i = end;
                }
            }
            Mode::Line => {
                if b == b'\n' {
                    mode = Mode::Normal;
                    out.push('\n');
                }
                i += 1;
            }
            Mode::Block => {
                if b == b'*' && next == Some(b'/') {
                    mode = Mode::Normal;
                    i += 2;
                } else {
                    if b == b'\n' {
                        out.push('\n');
                    }
                    i += 1;
                }
            }
            Mode::Str => {
                out.push(b as char);
                if b == b'\\' {
                    if let Some(n) = next {
                        out.push(n as char);
                        i += 2;
                        continue;
                    }
                } else if b == b'"' {
                    mode = Mode::Normal;
                }
                i += 1;
            }
        }
    }
    out
}

/// Minify: strip comments, trim trailing whitespace, drop empty lines.
/// Directive lines are kept verbatim (minus comments) — GLSL needs them.
pub fn minify(src: &str) -> String {
    let stripped = strip_comments(src);
    let mut out = String::with_capacity(stripped.len());
    for line in stripped.lines() {
        let t = line.trim_end();
        if t.trim().is_empty() {
            continue;
        }
        out.push_str(t);
        out.push('\n');
    }
    out
}

/// FNV-1a 64-bit — small, deterministic across runs/platforms, plenty for a
/// content-addressed cache key (collisions are detected by storing the
/// source next to the hash and comparing on read when it matters).
pub fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

pub fn hash_hex(src: &str) -> String {
    format!("{:016x}", fnv1a64(src.as_bytes()))
}

fn utf8_len(b: u8) -> usize {
    if b < 0x80 {
        1
    } else if b >= 0xF0 {
        4
    } else if b >= 0xE0 {
        3
    } else {
        2
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strip_comments_keeps_strings_and_code() {
        let src = "float x = 1.0; // bump\n/* multi\nline */ float y = 2.0;\n";
        let out = strip_comments(src);
        assert!(out.contains("float x = 1.0;"));
        assert!(out.contains("float y = 2.0;"));
        assert!(!out.contains("bump"));
        assert!(!out.contains("multi"));
    }

    #[test]
    fn minify_keeps_version_first_line() {
        let src = "#version 330 core\n\n// hi\nvoid main() {}\n\n";
        let out = minify(src);
        assert!(out.starts_with("#version 330 core\n"));
        assert_eq!(out.lines().count(), 2);
    }

    #[test]
    fn hash_is_stable_and_sensitive() {
        assert_eq!(hash_hex("abc"), hash_hex("abc"));
        assert_ne!(hash_hex("abc"), hash_hex("abd"));
        assert_eq!(hash_hex("abc").len(), 16);
    }
}
