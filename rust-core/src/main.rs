//! nova-shaders-cli — standalone front-end for the NovaShaders core.
//!
//!   nova-shaders-cli preprocess <packDir> <outDir> [--tier 0..3] [--minify]
//!   nova-shaders-cli bench      <packDir> [--tier 0..3]
//!   nova-shaders-cli govern     [--fps 60] [--frame-ms 33] [--frames 600]
//!   nova-shaders-cli hash       <file> [--base <packDir>]

use novashaders_core::governor::Governor;
use novashaders_core::pipeline::{process_one, process_parallel, PackFile, ProcessOptions};
use novashaders_core::preprocess::FsResolver;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::sync::Arc;
use std::time::Instant;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.is_empty() {
        usage();
        return ExitCode::from(2);
    }
    match args[0].as_str() {
        "preprocess" => cmd_preprocess(&args[1..]),
        "bench" => cmd_bench(&args[1..]),
        "govern" => cmd_govern(&args[1..]),
        "hash" => cmd_hash(&args[1..]),
        _ => {
            usage();
            ExitCode::from(2)
        }
    }
}

fn usage() {
    eprintln!("nova-shaders-cli — NovaShaders core command line");
    eprintln!("  preprocess <packDir> <outDir> [--tier 0..3] [--minify] [--define K=V]...");
    eprintln!("  bench      <packDir> [--tier 0..3]");
    eprintln!("  govern     [--fps 60] [--frame-ms 33] [--frames 600]");
    eprintln!("  hash       <file> [--base <packDir>]");
}

fn flag_value<'a>(args: &'a [String], name: &str) -> Option<&'a str> {
    args.windows(2)
        .find(|w| w[0] == name)
        .map(|w| w[1].as_str())
}

fn collect_defines(args: &[String]) -> Vec<(String, String)> {
    let mut out = Vec::new();
    let mut i = 0;
    while i + 1 < args.len() {
        if args[i] == "--define" {
            match args[i + 1].split_once('=') {
                Some((k, v)) => out.push((k.to_string(), v.to_string())),
                None => out.push((args[i + 1].clone(), "1".to_string())),
            }
            i += 2;
        } else {
            i += 1;
        }
    }
    out
}

fn tier_arg(args: &[String]) -> u8 {
    flag_value(args, "--tier")
        .and_then(|v| v.parse::<i64>().ok())
        .map(|v| v.clamp(0, 3) as u8)
        .unwrap_or(0)
}

const SHADER_EXTS: [&str; 5] = ["fsh", "vsh", "glsl", "gsh", "program"];

fn collect_pack_files(root: &Path) -> std::io::Result<Vec<PackFile>> {
    let mut files = Vec::new();
    fn walk(dir: &Path, root: &Path, out: &mut Vec<PackFile>) -> std::io::Result<()> {
        for entry in std::fs::read_dir(dir)? {
            let entry = entry?;
            let path = entry.path();
            if path.is_dir() {
                walk(&path, root, out)?;
            } else if path
                .extension()
                .and_then(|e| e.to_str())
                .map(|e| SHADER_EXTS.contains(&e.to_ascii_lowercase().as_str()))
                .unwrap_or(false)
            {
                let rel = path
                    .strip_prefix(root)
                    .unwrap_or(&path)
                    .to_string_lossy()
                    .replace('\\', "/");
                let source = std::fs::read_to_string(&path)?;
                out.push(PackFile { name: rel, source });
            }
        }
        Ok(())
    }
    walk(root, root, &mut files)?;
    files.sort_by(|a, b| a.name.cmp(&b.name));
    Ok(files)
}

fn cmd_preprocess(args: &[String]) -> ExitCode {
    let positional: Vec<&String> = args
        .iter()
        .filter(|a| !a.starts_with("--"))
        .collect();
    if positional.len() < 2 {
        eprintln!("usage: preprocess <packDir> <outDir> [--tier N] [--minify] [--define K=V]...");
        return ExitCode::from(2);
    }
    let (pack_dir, out_dir) = (Path::new(positional[0]), Path::new(positional[1]));
    let files = match collect_pack_files(pack_dir) {
        Ok(f) => f,
        Err(e) => {
            eprintln!("error reading pack: {e}");
            return ExitCode::FAILURE;
        }
    };
    if files.is_empty() {
        eprintln!("no shader files (.fsh/.vsh/.glsl/.gsh) found under {}", pack_dir.display());
        return ExitCode::FAILURE;
    }

    let resolver = Arc::new(FsResolver::new(pack_dir));
    let defines = collect_defines(args);
    let options = ProcessOptions {
        tier: tier_arg(args),
        minify_output: args.iter().any(|a| a == "--minify"),
    };

    let started = Instant::now();
    let results = process_parallel(&files, &|f: &PackFile| {
        process_one(f, &defines, &options, &|inc, from| resolver.resolve(inc, from))
    });
    let elapsed = started.elapsed();

    let mut total_in = 0usize;
    let mut total_out = 0usize;
    let mut failures = 0usize;
    for (file, result) in files.iter().zip(results.iter()) {
        match result {
            Ok(done) => {
                total_in += done.bytes_in;
                total_out += done.bytes_out;
                println!(
                    "{:<55} {}  {:>7} -> {:>7} bytes  ({} includes, {} dead branches)",
                    done.name,
                    &done.hash[..8],
                    done.bytes_in,
                    done.bytes_out,
                    done.includes,
                    done.branches_eliminated
                );
                let target = out_dir.join(&done.name);
                if let Some(parent) = target.parent() {
                    let _ = std::fs::create_dir_all(parent);
                }
                if let Err(e) = std::fs::write(&target, &done.source) {
                    eprintln!("error writing {}: {e}", target.display());
                    failures += 1;
                }
                let _ = file;
            }
            Err(e) => {
                failures += 1;
                println!("{:<55} ERROR: {e}", file.name);
            }
        }
    }

    let saved = total_in.saturating_sub(total_out);
    println!(
        "\n{} files in {:.1} ms (parallel) — {} -> {} bytes ({} saved, {:.1}%)",
        files.len(),
        elapsed.as_secs_f64() * 1000.0,
        total_in,
        total_out,
        saved,
        if total_in > 0 {
            saved as f64 * 100.0 / total_in as f64
        } else {
            0.0
        }
    );
    if failures > 0 {
        eprintln!("{failures} file(s) failed");
        return ExitCode::FAILURE;
    }
    ExitCode::SUCCESS
}

fn cmd_bench(args: &[String]) -> ExitCode {
    let positional: Vec<&String> = args
        .iter()
        .filter(|a| !a.starts_with("--"))
        .collect();
    if positional.is_empty() {
        eprintln!("usage: bench <packDir> [--tier N]");
        return ExitCode::from(2);
    }
    let pack_dir = Path::new(positional[0]);
    let files = match collect_pack_files(pack_dir) {
        Ok(f) => f,
        Err(e) => {
            eprintln!("error reading pack: {e}");
            return ExitCode::FAILURE;
        }
    };
    let resolver = Arc::new(FsResolver::new(pack_dir));
    let options = ProcessOptions {
        tier: tier_arg(args),
        minify_output: false,
    };

    let t0 = Instant::now();
    let mut failures = 0;
    for f in &files {
        if process_one(f, &[], &options, &|inc, from| resolver.resolve(inc, from)).is_err() {
            failures += 1;
        }
    }
    let seq = t0.elapsed();

    let t1 = Instant::now();
    let results = process_parallel(&files, &|f: &PackFile| {
        process_one(f, &[], &options, &|inc, from| resolver.resolve(inc, from))
    });
    let par = t1.elapsed();
    let par_failures = results.iter().filter(|r| r.is_err()).count();

    println!("{} files", files.len());
    println!("sequential: {:>8.1} ms ({} failures)", seq.as_secs_f64() * 1000.0, failures);
    println!(
        "parallel  : {:>8.1} ms ({} failures)  [{:.2}x on {} cores]",
        par.as_secs_f64() * 1000.0,
        par_failures,
        if par.as_secs_f64() > 0.0 {
            seq.as_secs_f64() / par.as_secs_f64()
        } else {
            0.0
        },
        std::thread::available_parallelism().map(|v| v.get()).unwrap_or(1)
    );
    if failures + par_failures > 0 {
        return ExitCode::FAILURE;
    }
    ExitCode::SUCCESS
}

fn cmd_govern(args: &[String]) -> ExitCode {
    let fps: f64 = flag_value(args, "--fps").and_then(|v| v.parse().ok()).unwrap_or(60.0);
    let frame_ms: f64 = flag_value(args, "--frame-ms")
        .and_then(|v| v.parse().ok())
        .unwrap_or(33.0);
    let frames: u64 = flag_value(args, "--frames")
        .and_then(|v| v.parse().ok())
        .unwrap_or(600);
    let mut g = Governor::new(fps);
    let mut last_printed = 1.0f64;
    for i in 1..=frames {
        let scale = g.update(frame_ms);
        if (scale - last_printed).abs() >= 0.005 || i == frames {
            println!(
                "frame {:>5}  ema {:>5.1} ms  scale {:.2}  tier {}",
                i,
                g.ema_ms(),
                scale,
                g.tier().name()
            );
            last_printed = scale;
        }
    }
    println!(
        "final: scale {:.2} ({}% pixels), tier {}, ema {:.1} ms, target {:.1} ms",
        g.scale(),
        (g.scale() * g.scale() * 100.0).round(),
        g.tier().name(),
        g.ema_ms(),
        g.target_ms()
    );
    ExitCode::SUCCESS
}

fn cmd_hash(args: &[String]) -> ExitCode {
    let positional: Vec<&String> = args
        .iter()
        .filter(|a| !a.starts_with("--"))
        .collect();
    if positional.is_empty() {
        eprintln!("usage: hash <file> [--base <packDir>]");
        return ExitCode::from(2);
    }
    let file_path = PathBuf::from(positional[0]);
    let base: PathBuf = flag_value(args, "--base")
        .map(PathBuf::from)
        .unwrap_or_else(|| {
            file_path
                .parent()
                .map(|p| p.to_path_buf())
                .unwrap_or_else(|| PathBuf::from("."))
        });
    let source = match std::fs::read_to_string(&file_path) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("error reading {}: {e}", file_path.display());
            return ExitCode::FAILURE;
        }
    };
    let resolver = FsResolver::new(&base);
    let rel_name = file_path
        .strip_prefix(&base)
        .unwrap_or(&file_path)
        .to_string_lossy()
        .replace('\\', "/");
    let pack_file = PackFile {
        name: rel_name,
        source,
    };
    let options = ProcessOptions {
        tier: tier_arg(args),
        minify_output: args.iter().any(|a| a == "--minify"),
    };
    match process_one(&pack_file, &collect_defines(args), &options, &|inc, from| {
        resolver.resolve(inc, from)
    }) {
        Ok(done) => {
            println!("{}", done.hash);
            ExitCode::SUCCESS
        }
        Err(e) => {
            eprintln!("error: {e}");
            ExitCode::FAILURE
        }
    }
}
