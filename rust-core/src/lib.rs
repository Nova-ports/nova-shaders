//! NovaShaders core — the native half of the NovaShaders Fabric mod.
//!
//! What lives here (and what does NOT):
//!
//! * [`preprocess`] — a GLSL preprocessor for OptiFine/Iris-style shaderpacks:
//!   `#include`, `#define/#undef`, `#ifdef/#ifndef/#if/#elif/#else/#endif`
//!   with a small `#if` expression evaluator, `#pragma once`, `#version`
//!   hoisting and object-like macro expansion. Dead branches never reach the
//!   GPU compiler — that is the first, cheapest optimization.
//! * [`optimize`] — semantics-preserving source optimizations: comment
//!   stripping / minification, profile-define injection, content hashing.
//! * [`pipeline`] — runs preprocessing for a whole pack on every CPU core at
//!   once (scoped threads), instead of freezing the game while Java does it
//!   line-by-line on the render thread.
//! * [`cache`] — content-addressed cache of preprocessed programs, so a pack
//!   is only re-preprocessed when its sources actually changed.
//! * [`governor`] — adaptive quality governor (dynamic resolution scaling):
//!   watches frame times and steps the internal render scale up/down between
//!   1.00 and 0.50. This is what makes a heavy pack playable on a weak GPU:
//!   0.70 scale = 49% of the pixels, tile-based post effects included.
//! * [`ffi`] — C ABI consumed from Java through the Foreign Function &
//!   Memory API (Java 25, which Minecraft 26.1.2 ships with).
//!
//! Honest limitation: Rust cannot make a fragment shader that asks the GPU
//! for 40 texture fetches per pixel suddenly cheap *at the same resolution*.
//! The wins here are (a) no wasted CPU time in preprocessing/compilation,
//! (b) dead code removed before the driver ever sees it, (c) adaptive
//! resolution + quality tiers when the GPU simply cannot keep up.

pub mod cache;
pub mod ffi;
pub mod governor;
pub mod optimize;
pub mod pipeline;
pub mod preprocess;

pub use governor::{Governor, Tier};
pub use optimize::{assemble, hash_hex, minify, strip_comments, tier_defines};
pub use pipeline::{process_parallel, PackFile, ProcessedFile};
pub use preprocess::{preprocess, FsResolver, PpError, PpOutput, Stats as PpStats};
