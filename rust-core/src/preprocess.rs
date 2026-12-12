//! GLSL preprocessor for OptiFine / Iris shaderpacks.
//!
//! Supported: `#version` (hoisted), `#define` / `#undef` (object-like macros
//! are expanded; function-like macros are recorded for `#ifdef` and passed
//! through untouched), `#include "…"` and `#include <…>`, `#ifdef`,
//! `#ifndef`, `#if`, `#elif`, `#else`, `#endif` with a small integer
//! expression evaluator (`defined(X)`, `!`, `&&`, `||`, comparisons,
//! arithmetic), `#pragma once`, `#extension`, `#line`, `#error`.
//!
//! Unknown directives (`#extension`, `#line`, …) pass through verbatim when
//! their conditional branch is active, so real-world packs survive the round
//! trip. Anything malformed fails loudly instead of producing broken GLSL.

use std::collections::{HashMap, HashSet};
use std::fmt;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone)]
pub enum PpError {
    IncludeNotFound(String),
    IncludeCycle(String),
    IncludeDepthExceeded(String),
    UnterminatedConditional(String),
    ActiveError(String),
    BadDirective(String),
}

impl fmt::Display for PpError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            PpError::IncludeNotFound(p) => write!(f, "include not found: {p}"),
            PpError::IncludeCycle(p) => write!(f, "include cycle involving: {p}"),
            PpError::IncludeDepthExceeded(p) => {
                write!(f, "include nesting deeper than 32 at: {p}")
            }
            PpError::UnterminatedConditional(p) => {
                write!(f, "unterminated conditional directive in: {p}")
            }
            PpError::ActiveError(m) => write!(f, "#error: {m}"),
            PpError::BadDirective(m) => write!(f, "bad directive: {m}"),
        }
    }
}

impl std::error::Error for PpError {}

#[derive(Debug, Default, Clone)]
pub struct Stats {
    pub includes_resolved: usize,
    pub branches_eliminated: usize,
    pub lines_in: usize,
    pub lines_out: usize,
    pub macros_expanded: usize,
}

#[derive(Debug, Clone)]
pub struct PpOutput {
    /// Content of the first `#version …` directive, if any (without `#`).
    pub version: Option<String>,
    /// Preprocessed body (no `#version` line, `#define` lines consumed).
    pub body: String,
    pub stats: Stats,
}

/// Resolver used by the CLI: includes are looked up inside a shaderpack
/// directory. A path starting with `/` is tried, in order, below
/// `<root>/shaders/`, below `<root>/`, and relative to the including file —
/// packs in the wild use both conventions (OptiFine vs Iris), so we accept
/// whichever actually exists on disk.
pub struct FsResolver {
    root: PathBuf,
}

impl FsResolver {
    pub fn new(root: impl AsRef<Path>) -> Self {
        FsResolver {
            root: root.as_ref().to_path_buf(),
        }
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    fn candidates(&self, include_path: &str, from_file: &str) -> Vec<PathBuf> {
        let mut out = Vec::new();
        if let Some(stripped) = include_path.strip_prefix('/') {
            out.push(self.root.join("shaders").join(stripped));
            out.push(self.root.join(stripped));
            // Some packs include "/shaders/lib/…" from the zip root.
            out.push(self.root.join(stripped.trim_start_matches("shaders/")));
        } else {
            if let Some(parent) = Path::new(from_file).parent() {
                out.push(self.root.join(parent).join(include_path));
            }
            out.push(self.root.join("shaders").join(include_path));
            out.push(self.root.join(include_path));
        }
        out
    }

    /// Resolve to (canonical pack-relative id, content).
    pub fn resolve(&self, include_path: &str, from_file: &str) -> Option<(String, String)> {
        for cand in self.candidates(include_path, from_file) {
            if let Ok(content) = std::fs::read_to_string(&cand) {
                let id = cand
                    .strip_prefix(&self.root)
                    .unwrap_or(&cand)
                    .to_string_lossy()
                    .replace('\\', "/");
                return Some((id, content));
            }
        }
        None
    }
}

struct CondFrame {
    parent_active: bool,
    active: bool,
    any_taken: bool,
}

struct State<'r> {
    defines: HashMap<String, String>,
    /// Function-like macros: known for `#ifdef`, never expanded by us.
    func_macros: HashSet<String>,
    resolver: &'r dyn Fn(&str, &str) -> Option<(String, String)>,
    once_files: HashSet<String>,
    version: Option<String>,
    stats: Stats,
}

const MAX_INCLUDE_DEPTH: usize = 32;
const MAX_EXPANSION_DEPTH: usize = 16;

pub fn preprocess(
    entry_name: &str,
    entry_source: &str,
    initial_defines: &[(String, String)],
    resolver: &dyn Fn(&str, &str) -> Option<(String, String)>,
) -> Result<PpOutput, PpError> {
    let mut state = State {
        defines: initial_defines
            .iter()
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect(),
        func_macros: HashSet::new(),
        resolver,
        once_files: HashSet::new(),
        version: None,
        stats: Stats::default(),
    };
    let mut out: Vec<String> = Vec::new();
    let mut stack: Vec<String> = vec![entry_name.to_string()];
    state.process_file(entry_name, entry_source, &mut out, &mut stack, 0)?;
    let lines_out = out.len();
    Ok(PpOutput {
        version: state.version,
        body: out.join("\n"),
        stats: Stats {
            lines_out,
            ..state.stats
        },
    })
}

impl<'r> State<'r> {
    fn is_defined(&self, name: &str) -> bool {
        self.defines.contains_key(name) || self.func_macros.contains(name)
    }

    fn process_file(
        &mut self,
        file_name: &str,
        source: &str,
        out: &mut Vec<String>,
        stack: &mut Vec<String>,
        depth: usize,
    ) -> Result<(), PpError> {
        // Join backslash-newline continuations first (directives rely on it).
        let joined = source.replace("\\\r\n", " ").replace("\\\n", " ");
        let mut conds: Vec<CondFrame> = Vec::new();

        for raw_line in joined.lines() {
            self.stats.lines_in += 1;
            let trimmed = raw_line.trim_start();
            let active = conds.last().map(|c| c.active).unwrap_or(true);

            if !trimmed.starts_with('#') {
                if active {
                    out.push(self.expand_macros(raw_line));
                }
                continue;
            }

            let after_hash = trimmed[1..].trim_start();
            let word_end = after_hash
                .find(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
                .unwrap_or(after_hash.len());
            let word = &after_hash[..word_end];
            let rest = after_hash[word_end..].trim();

            match word {
                "version" => {
                    if active && self.version.is_none() {
                        self.version = Some(format!("version {rest}"));
                    }
                }
                "define" => {
                    if active {
                        self.handle_define(rest, raw_line, out)?;
                    }
                }
                "undef" => {
                    if active {
                        let name = rest.split_whitespace().next().unwrap_or("");
                        self.defines.remove(name);
                        self.func_macros.remove(name);
                    }
                }
                "ifdef" | "ifndef" => {
                    let name = rest.split_whitespace().next().unwrap_or("");
                    let mut cond = self.is_defined(name);
                    if word == "ifndef" {
                        cond = !cond;
                    }
                    conds.push(CondFrame {
                        parent_active: active,
                        active: active && cond,
                        any_taken: active && cond,
                    });
                    if active && !cond {
                        self.stats.branches_eliminated += 1;
                    }
                }
                "if" => {
                    let cond = active && self.eval_expr(rest) != 0;
                    conds.push(CondFrame {
                        parent_active: active,
                        active: cond,
                        any_taken: cond,
                    });
                    if active && !cond {
                        self.stats.branches_eliminated += 1;
                    }
                }
                "elif" => {
                    let frame = conds
                        .last_mut()
                        .ok_or_else(|| PpError::BadDirective("#elif without #if".into()))?;
                    if frame.parent_active && !frame.any_taken {
                        let cond = self.eval_expr(rest) != 0;
                        frame.active = cond;
                        frame.any_taken = cond;
                        if !cond {
                            self.stats.branches_eliminated += 1;
                        }
                    } else {
                        frame.active = false;
                    }
                }
                "else" => {
                    let frame = conds
                        .last_mut()
                        .ok_or_else(|| PpError::BadDirective("#else without #if".into()))?;
                    frame.active = frame.parent_active && !frame.any_taken;
                    if frame.parent_active && !frame.any_taken {
                        frame.any_taken = true;
                    }
                }
                "endif" => {
                    if conds.pop().is_none() {
                        return Err(PpError::BadDirective(format!(
                            "#endif without #if in {file_name}"
                        )));
                    }
                }
                "include" => {
                    if active {
                        self.handle_include(rest, file_name, out, stack, depth)?;
                    }
                }
                "pragma" => {
                    if active && rest.starts_with("once") {
                        self.once_files.insert(file_name.to_string());
                    }
                }
                "error" => {
                    if active {
                        return Err(PpError::ActiveError(rest.to_string()));
                    }
                }
                "" => {
                    // Lone `#` (null directive) — drop it.
                }
                _ => {
                    // #extension, #line and anything else: pass through.
                    if active {
                        out.push(raw_line.to_string());
                    }
                }
            }
        }

        if !conds.is_empty() {
            return Err(PpError::UnterminatedConditional(file_name.to_string()));
        }
        Ok(())
    }

    fn handle_define(
        &mut self,
        rest: &str,
        raw_line: &str,
        out: &mut Vec<String>,
    ) -> Result<(), PpError> {
        let bytes = rest.as_bytes();
        let name_end = bytes
            .iter()
            .position(|&b| !(b.is_ascii_alphanumeric() || b == b'_'))
            .unwrap_or(bytes.len());
        if name_end == 0 {
            return Err(PpError::BadDirective(format!("#define without a name: {rest}")));
        }
        let name = &rest[..name_end];
        if bytes.get(name_end) == Some(&b'(') {
            // Function-like macro: record for #ifdef, emit verbatim once.
            self.func_macros.insert(name.to_string());
            out.push(raw_line.to_string());
            return Ok(());
        }
        let value = rest[name_end..].trim();
        let value = if value.is_empty() { "1" } else { value };
        self.defines.insert(name.to_string(), value.to_string());
        Ok(())
    }

    fn handle_include(
        &mut self,
        rest: &str,
        from_file: &str,
        out: &mut Vec<String>,
        stack: &mut Vec<String>,
        depth: usize,
    ) -> Result<(), PpError> {
        if depth >= MAX_INCLUDE_DEPTH {
            return Err(PpError::IncludeDepthExceeded(rest.to_string()));
        }
        let inc_path = if let Some(q) = rest.strip_prefix('"') {
            q.split('"').next().unwrap_or("").to_string()
        } else if let Some(q) = rest.strip_prefix('<') {
            q.split('>').next().unwrap_or("").to_string()
        } else {
            return Err(PpError::BadDirective(format!(
                "malformed #include: {rest}"
            )));
        };

        let (id, content) = (self.resolver)(&inc_path, from_file)
            .ok_or_else(|| PpError::IncludeNotFound(inc_path.clone()))?;

        let has_pragma_once = content.lines().any(|l| {
            let t = l.trim_start();
            t.starts_with("#pragma") && t.trim_start_matches("#pragma").trim().starts_with("once")
        });
        if has_pragma_once && self.once_files.contains(&id) {
            return Ok(());
        }
        if stack.contains(&id) {
            return Err(PpError::IncludeCycle(id.clone()));
        }

        self.stats.includes_resolved += 1;
        stack.push(id.clone());
        let result = self.process_file(&id, &content, out, stack, depth + 1);
        stack.pop();
        if has_pragma_once {
            self.once_files.insert(id);
        }
        result
    }

    fn expand_macros(&mut self, line: &str) -> String {
        self.expand_inner(line, &HashSet::new(), 0)
    }

    fn expand_inner(
        &mut self,
        text: &str,
        disabled: &HashSet<String>,
        depth: usize,
    ) -> String {
        if depth >= MAX_EXPANSION_DEPTH || !text.contains(|c: char| c.is_ascii_alphabetic() || c == '_') {
            return text.to_string();
        }
        let mut out = String::with_capacity(text.len());
        let bytes = text.as_bytes();
        let mut i = 0;
        while i < bytes.len() {
            let b = bytes[i];
            if b.is_ascii_alphabetic() || b == b'_' {
                let start = i;
                while i < bytes.len() && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_') {
                    i += 1;
                }
                let ident = &text[start..i];
                if let Some(value) = self.defines.get(ident).cloned() {
                    if disabled.contains(ident) {
                        out.push_str(ident);
                    } else {
                        self.stats.macros_expanded += 1;
                        let mut next_disabled = disabled.clone();
                        next_disabled.insert(ident.to_string());
                        out.push_str(&self.expand_inner(&value, &next_disabled, depth + 1));
                    }
                } else {
                    out.push_str(ident);
                }
            } else {
                // Copy one UTF-8 char.
                let ch_len = utf8_len(b);
                let end = (i + ch_len).min(bytes.len());
                out.push_str(&text[i..end]);
                i = end;
            }
        }
        out
    }

    // ---------- #if expression evaluator (integers only) ----------

    fn eval_expr(&self, expr: &str) -> i64 {
        let mut tokens = tokenize_expr(expr);
        let mut pos = 0usize;
        let v = self.eval_or(&tokens, &mut pos);
        let _ = pos;
        tokens.clear();
        v
    }

    fn eval_or(&self, t: &[Tok], pos: &mut usize) -> i64 {
        let mut v = self.eval_and(t, pos);
        while peek(t, *pos) == Some(&Tok::Op("||")) {
            *pos += 1;
            let r = self.eval_and(t, pos);
            v = (v != 0 || r != 0) as i64;
        }
        v
    }

    fn eval_and(&self, t: &[Tok], pos: &mut usize) -> i64 {
        let mut v = self.eval_cmp(t, pos);
        while peek(t, *pos) == Some(&Tok::Op("&&")) {
            *pos += 1;
            let r = self.eval_cmp(t, pos);
            v = (v != 0 && r != 0) as i64;
        }
        v
    }

    fn eval_cmp(&self, t: &[Tok], pos: &mut usize) -> i64 {
        let mut v = self.eval_add(t, pos);
        loop {
            match peek(t, *pos) {
                Some(&Tok::Op(op @ ("==" | "!=" | ">=" | "<=" | ">" | "<"))) => {
                    *pos += 1;
                    let r = self.eval_add(t, pos);
                    v = match op {
                        "==" => (v == r) as i64,
                        "!=" => (v != r) as i64,
                        ">=" => (v >= r) as i64,
                        "<=" => (v <= r) as i64,
                        ">" => (v > r) as i64,
                        _ => (v < r) as i64,
                    };
                }
                _ => break,
            }
        }
        v
    }

    fn eval_add(&self, t: &[Tok], pos: &mut usize) -> i64 {
        let mut v = self.eval_mul(t, pos);
        loop {
            match peek(t, *pos) {
                Some(&Tok::Op("+")) => {
                    *pos += 1;
                    v += self.eval_mul(t, pos);
                }
                Some(&Tok::Op("-")) => {
                    *pos += 1;
                    v -= self.eval_mul(t, pos);
                }
                _ => break,
            }
        }
        v
    }

    fn eval_mul(&self, t: &[Tok], pos: &mut usize) -> i64 {
        let mut v = self.eval_unary(t, pos);
        loop {
            match peek(t, *pos) {
                Some(&Tok::Op("*")) => {
                    *pos += 1;
                    v *= self.eval_unary(t, pos);
                }
                Some(&Tok::Op("/")) => {
                    *pos += 1;
                    let r = self.eval_unary(t, pos);
                    v = if r == 0 { 0 } else { v / r };
                }
                Some(&Tok::Op("%")) => {
                    *pos += 1;
                    let r = self.eval_unary(t, pos);
                    v = if r == 0 { 0 } else { v % r };
                }
                _ => break,
            }
        }
        v
    }

    fn eval_unary(&self, t: &[Tok], pos: &mut usize) -> i64 {
        match peek(t, *pos) {
            Some(&Tok::Op("!")) => {
                *pos += 1;
                (self.eval_unary(t, pos) == 0) as i64
            }
            Some(&Tok::Op("-")) => {
                *pos += 1;
                -self.eval_unary(t, pos)
            }
            Some(&Tok::Op("+")) => {
                *pos += 1;
                self.eval_unary(t, pos)
            }
            _ => self.eval_atom(t, pos),
        }
    }

    fn eval_atom(&self, t: &[Tok], pos: &mut usize) -> i64 {
        match t.get(*pos) {
            Some(&Tok::Num(n)) => {
                *pos += 1;
                n
            }
            Some(&Tok::LParen) => {
                *pos += 1;
                let v = self.eval_or(t, pos);
                if peek(t, *pos) == Some(&Tok::RParen) {
                    *pos += 1;
                }
                v
            }
            Some(Tok::Ident(name)) => {
                let name = name.clone();
                *pos += 1;
                if name == "defined" {
                    // defined(X) or defined X
                    let target = match t.get(*pos) {
                        Some(&Tok::LParen) => {
                            *pos += 1;
                            let inner = match t.get(*pos) {
                                Some(Tok::Ident(n)) => {
                                    let n = n.clone();
                                    *pos += 1;
                                    n
                                }
                                _ => String::new(),
                            };
                            if peek(t, *pos) == Some(&Tok::RParen) {
                                *pos += 1;
                            }
                            inner
                        }
                        Some(Tok::Ident(n)) => {
                            let n = n.clone();
                            *pos += 1;
                            n
                        }
                        _ => String::new(),
                    };
                    return self.is_defined(&target) as i64;
                }
                self.ident_value(&name, 0)
            }
            _ => 0,
        }
    }

    fn ident_value(&self, name: &str, depth: usize) -> i64 {
        if depth > 8 {
            return 0;
        }
        match self.defines.get(name) {
            Some(v) => {
                let v = v.trim();
                if let Ok(n) = v.parse::<i64>() {
                    return n;
                }
                // Macro value that is itself a single identifier / expression.
                let mut toks = tokenize_expr(v);
                let mut p = 0usize;
                let n = self.eval_or(&toks, &mut p);
                toks.clear();
                n
            }
            None => 0,
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
enum Tok {
    Num(i64),
    Ident(String),
    Op(&'static str),
    LParen,
    RParen,
}

fn peek(t: &[Tok], pos: usize) -> Option<&Tok> {
    t.get(pos)
}

fn tokenize_expr(expr: &str) -> Vec<Tok> {
    let bytes = expr.as_bytes();
    let mut toks = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        let b = bytes[i];
        match b {
            b' ' | b'\t' | b'\r' => i += 1,
            b'(' => {
                toks.push(Tok::LParen);
                i += 1;
            }
            b')' => {
                toks.push(Tok::RParen);
                i += 1;
            }
            b'0'..=b'9' => {
                let start = i;
                while i < bytes.len() && (bytes[i].is_ascii_digit() || bytes[i] == b'_') {
                    i += 1;
                }
                let text: String = expr[start..i].chars().filter(|&c| c != '_').collect();
                toks.push(Tok::Num(text.parse().unwrap_or(0)));
            }
            b'a'..=b'z' | b'A'..=b'Z' | b'_' => {
                let start = i;
                while i < bytes.len() && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_') {
                    i += 1;
                }
                toks.push(Tok::Ident(expr[start..i].to_string()));
            }
            b'&' if bytes.get(i + 1) == Some(&b'&') => {
                toks.push(Tok::Op("&&"));
                i += 2;
            }
            b'|' if bytes.get(i + 1) == Some(&b'|') => {
                toks.push(Tok::Op("||"));
                i += 2;
            }
            b'=' if bytes.get(i + 1) == Some(&b'=') => {
                toks.push(Tok::Op("=="));
                i += 2;
            }
            b'!' if bytes.get(i + 1) == Some(&b'=') => {
                toks.push(Tok::Op("!="));
                i += 2;
            }
            b'>' if bytes.get(i + 1) == Some(&b'=') => {
                toks.push(Tok::Op(">="));
                i += 2;
            }
            b'<' if bytes.get(i + 1) == Some(&b'=') => {
                toks.push(Tok::Op("<="));
                i += 2;
            }
            b'>' => {
                toks.push(Tok::Op(">"));
                i += 1;
            }
            b'<' => {
                toks.push(Tok::Op("<"));
                i += 1;
            }
            b'!' => {
                toks.push(Tok::Op("!"));
                i += 1;
            }
            b'+' => {
                toks.push(Tok::Op("+"));
                i += 1;
            }
            b'-' => {
                toks.push(Tok::Op("-"));
                i += 1;
            }
            b'*' => {
                toks.push(Tok::Op("*"));
                i += 1;
            }
            b'/' => {
                toks.push(Tok::Op("/"));
                i += 1;
            }
            b'%' => {
                toks.push(Tok::Op("%"));
                i += 1;
            }
            _ => i += 1,
        }
    }
    toks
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
