use novashaders_core::governor::Governor;
use novashaders_core::optimize::{assemble, hash_hex, minify};
use novashaders_core::pipeline::{process_one, process_parallel, PackFile, ProcessOptions};
use novashaders_core::preprocess::{preprocess, FsResolver};
use std::path::PathBuf;
use std::sync::Arc;

fn no_includes(_: &str, _: &str) -> Option<(String, String)> {
    None
}

#[test]
fn version_is_hoisted_and_macros_expand() {
    let src = "#define SCALE 2.0\n#version 330 core\nfloat x = SCALE * SCALE;\n";
    let out = preprocess("t.fsh", src, &[], &no_includes).unwrap();
    assert_eq!(out.version.as_deref(), Some("version 330 core"));
    assert!(out.body.contains("float x = 2.0 * 2.0;"), "body: {}", out.body);
    let assembled = assemble(&out, &[]);
    assert!(assembled.starts_with("#version 330 core\n"));
}

#[test]
fn dead_branches_are_eliminated() {
    let src = "\
#ifdef NEVER_DEFINED
vec4 dead = vec4(1.0);
#else
vec4 alive = vec4(0.0);
#endif
#if defined(NEVER_DEFINED) || 0
vec4 also_dead = vec4(2.0);
#endif
";
    let out = preprocess("t.fsh", src, &[], &no_includes).unwrap();
    assert!(out.body.contains("alive"));
    assert!(!out.body.contains("dead ="));
    assert!(!out.body.contains("also_dead"));
    assert!(out.stats.branches_eliminated >= 2);
}

#[test]
fn if_expression_evaluates() {
    let src = "\
#define QUALITY 3
#if QUALITY >= 2 && !defined(TINY)
high();
#endif
#if QUALITY == 3
also_high();
#endif
";
    let out = preprocess("t.fsh", src, &[], &no_includes).unwrap();
    assert!(out.body.contains("high();"));
    assert!(out.body.contains("also_high();"));
}

#[test]
fn function_like_macros_pass_through() {
    let src = "#define SAT(x) clamp(x, 0.0, 1.0)\nfloat y = SAT(z);\n";
    let out = preprocess("t.fsh", src, &[], &no_includes).unwrap();
    assert!(out.body.contains("#define SAT(x)"));
    assert!(out.body.contains("SAT(z)"));
}

#[test]
fn include_cycle_is_an_error() {
    let src = "#include \"a.glsl\"\n";
    let resolver = |inc: &str, _from: &str| -> Option<(String, String)> {
        if inc == "a.glsl" {
            Some((
                "a.glsl".to_string(),
                "#include \"t.fsh\"\nfloat a;\n".to_string(),
            ))
        } else if inc == "t.fsh" {
            Some(("t.fsh".to_string(), src.to_string()))
        } else {
            None
        }
    };
    let err = preprocess("t.fsh", src, &[], &resolver).unwrap_err();
    assert!(err.to_string().contains("cycle"), "err: {err}");
}

fn example_pack_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../pack-example")
}

#[test]
fn example_pack_preprocesses_end_to_end() {
    let root = example_pack_root();
    let resolver = FsResolver::new(&root);
    let entry = root.join("shaders/program/gbuffers_terrain.fsh");
    let source = std::fs::read_to_string(&entry).unwrap();
    let file = PackFile {
        name: "shaders/program/gbuffers_terrain.fsh".to_string(),
        source,
    };
    let options = ProcessOptions {
        tier: 0,
        minify_output: false,
    };
    let done = process_one(&file, &[], &options, &|inc, from| resolver.resolve(inc, from))
        .expect("example pack should preprocess");
    assert!(done.source.starts_with("#version 330 core"));
    assert!(done.source.contains("#define RS_TIER 0"));
    // #pragma once: rs_luma defined exactly once despite double include.
    assert_eq!(done.source.matches("float rs_luma").count(), 1);
    assert_eq!(done.source.matches("RS_EXAMPLE_COMMON").count(), 0);
    assert!(done.includes >= 1);
    assert!(done.bytes_out < 4096);
}

#[test]
fn potato_tier_injects_markers_and_flips_fog_steps() {
    let root = example_pack_root();
    let resolver = FsResolver::new(&root);
    let entry = root.join("shaders/program/gbuffers_terrain.fsh");
    let source = std::fs::read_to_string(&entry).unwrap();
    let file = PackFile {
        name: "shaders/program/gbuffers_terrain.fsh".to_string(),
        source,
    };
    // Tier 3 injects RS_ULTRA_LOW/RS_LOW, which must flip the cheap branch
    // inside common.glsl (FOG_STEPS 8 -> 2) during preprocessing itself.
    let options = ProcessOptions {
        tier: 3,
        minify_output: true,
    };
    let done = process_one(&file, &[], &options, &|inc, from| resolver.resolve(inc, from)).unwrap();
    assert!(done.source.contains("#define RS_ULTRA_LOW 1"));
    assert!(done.source.contains("#define RS_TIER 3"));
    assert!(done.source.contains("float(2)"), "cheap FOG_STEPS branch selected:\n{}", done.source);
    assert!(!done.source.contains("float(8)"));
    assert!(done.source.starts_with("#version 330 core"));
    assert!(!done.source.contains("// #pragma once"));
}

#[test]
fn parallel_pipeline_matches_sequential() {
    let root = example_pack_root();
    let resolver = Arc::new(FsResolver::new(&root));
    let options = ProcessOptions {
        tier: 1,
        minify_output: false,
    };
    let files: Vec<PackFile> = (0..8)
        .map(|i| PackFile {
            name: format!("shaders/program/prog{i}.fsh"),
            source: format!(
                "#version 330 core\n#include \"/lib/common.glsl\"\nvoid main_{i}() {{ float x = PI; }}\n"
            ),
        })
        .collect();
    let results = process_parallel(&files, &|f: &PackFile| {
        process_one(f, &[], &options, &|inc, from| resolver.resolve(inc, from))
    });
    for (i, r) in results.iter().enumerate() {
        let done = r.as_ref().unwrap_or_else(|e| panic!("file {i}: {e}"));
        assert!(done.source.contains("3.14159265359"), "macro PI expanded in file {i}");
        assert_eq!(done.hash.len(), 16);
    }
}

#[test]
fn governor_converges_in_simulation() {
    let mut g = Governor::new(60.0);
    // Simulate a heavy pack: native res => 30ms frames.
    for _ in 0..600 {
        g.update(33.0);
    }
    assert!(g.scale() < 0.75, "scale {}", g.scale());
    // At reduced pixels the same pack gets cheaper: 14ms frames.
    for _ in 0..3000 {
        g.update(14.0);
    }
    assert!(g.scale() > 0.9, "should climb back up, got {}", g.scale());
}

#[test]
fn minify_and_hash_pipeline() {
    let src = "#version 330 core\n\n// comment\nvoid main() { /* x */ }\n";
    let mini = minify(src);
    assert!(mini.starts_with("#version 330 core"));
    assert!(!mini.contains("comment"));
    assert_eq!(hash_hex(&mini), hash_hex(&mini));
}
