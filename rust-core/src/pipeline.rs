//! Parallel pack processing.
//!
//! A shaderpack is dozens of programs sharing headers. Preprocessing them
//! sequentially on the render thread is exactly what makes pack-switching
//! freeze Minecraft for seconds. This module fans the work out over all
//! CPU cores with scoped threads (std-only, no thread-pool dependency):
//! every file is preprocessed+optimized independently, results come back in
//! input order, and one broken file fails only itself.

use crate::optimize::{assemble, hash_hex, minify, tier_defines};
use crate::preprocess::{preprocess, PpError};
use std::sync::atomic::{AtomicUsize, Ordering};

pub struct PackFile {
    /// Pack-relative path, forward slashes (also the `#include` identity).
    pub name: String,
    pub source: String,
}

pub struct ProcessedFile {
    pub name: String,
    pub source: String,
    pub hash: String,
    pub bytes_in: usize,
    pub bytes_out: usize,
    pub includes: usize,
    pub branches_eliminated: usize,
}

pub struct ProcessOptions {
    pub tier: u8,
    pub minify_output: bool,
}

/// Process every file with `job` across all cores. `job` must be `Sync` —
/// in practice it captures an `Arc<crate::preprocess::FsResolver>`.
pub fn process_parallel<F>(
    files: &[PackFile],
    job: &F,
) -> Vec<Result<ProcessedFile, PpError>>
where
    F: Fn(&PackFile) -> Result<ProcessedFile, PpError> + Sync,
{
    let n = files.len();
    let results: Vec<std::sync::Mutex<Option<Result<ProcessedFile, PpError>>>> =
        (0..n).map(|_| std::sync::Mutex::new(None)).collect();
    let next = AtomicUsize::new(0);
    let workers = std::thread::available_parallelism()
        .map(|v| v.get())
        .unwrap_or(4)
        .min(n.max(1));

    std::thread::scope(|scope| {
        for _ in 0..workers {
            let next = &next;
            let results = &results;
            scope.spawn(move || loop {
                let i = next.fetch_add(1, Ordering::Relaxed);
                if i >= n {
                    break;
                }
                let r = job(&files[i]);
                *results[i].lock().unwrap() = Some(r);
            });
        }
    });

    results
        .into_iter()
        .map(|m| m.into_inner().unwrap().expect("every job fills its slot"))
        .collect()
}

/// Standard single-file job: preprocess → assemble with tier defines →
/// optional minify → hash. `resolver` maps (include path, from-file) to
/// (canonical id, content), see `FsResolver::resolve`.
pub fn process_one(
    file: &PackFile,
    initial_defines: &[(String, String)],
    options: &ProcessOptions,
    resolver: &dyn Fn(&str, &str) -> Option<(String, String)>,
) -> Result<ProcessedFile, PpError> {
    // Tier defines are seeded into the preprocessor (so `#ifdef RS_LOW`
    // style branches in the pack resolve to the cheap variant right here)
    // and also emitted after `#version`. Explicit caller defines win on
    // name collisions.
    let mut injected: Vec<(String, String)> = Vec::new();
    for d in tier_defines(options.tier) {
        if !initial_defines.iter().any(|(k, _)| *k == d.0) {
            injected.push(d);
        }
    }
    let mut effective = injected.clone();
    effective.extend(initial_defines.iter().cloned());
    let out = preprocess(&file.name, &file.source, &effective, resolver)?;
    let mut assembled = assemble(&out, &injected);
    if options.minify_output {
        assembled = minify(&assembled);
    }
    let hash = hash_hex(&assembled);
    Ok(ProcessedFile {
        name: file.name.clone(),
        bytes_in: file.source.len(),
        bytes_out: assembled.len(),
        includes: out.stats.includes_resolved,
        branches_eliminated: out.stats.branches_eliminated,
        source: assembled,
        hash,
    })
}
