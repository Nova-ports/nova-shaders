# Changelog — Nova Shaders version history

This file is the human-readable history of notable changes to the Nova
Shaders mod: new features, fixes and behaviour changes per version. The
format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and versions follow [Semantic Versioning](https://semver.org/). The full
text of each release lives in [`docs/releases/`](docs/releases/) and is
mirrored in the matching GitHub Release.

## [Unreleased]

Nothing yet.

## [1.0.4] — 2026-12-12

### Fixed

- **"pack has no composite/final" false refusals**: pack discovery now
  unwraps zips that wrap everything in a nested folder (several levels
  deep) and falls back to a `program/` subfolder, so packs whose
  `composite`/`final` programs live in non-standard layouts are found
  and applied without Iris. Include resolution is based on the real
  pack root in those layouts too.

## [1.0.3] — 2026-12-12

### Fixed

- **GUI toggles did nothing**: button handlers called
  `rebuildWidgets()` while the click event loop was iterating the
  widget list, breaking further input on the screen. Toggle buttons now
  update their labels in place; Refresh re-reads the pack list directly.
- **Shaderpacks not applying**: the generated resource pack is now
  written into the directory the pack repository actually scans, and
  its real repository id is resolved (folder-pack ids can carry prefixes
  like `file/`) instead of guessing the plain folder name — a wrong id
  silently prevented the pack (and its shaders) from ever loading.
  Validation now distinguishes "shader source not loaded (pack not
  selected)" from "GLSL failed to compile" in the log.
- **Pack converter**: all `varying vec2` declarations (not just
  `texCoord`) are unified onto `texCoord` so packs that name their
  screen varying `uv`/`vUv`/… link against the screen-quad vertex
  shader; remaining `varying` declarations become `in` for GLSL 330.

## [1.0.2] — 2026-12-12

### Fixed

- **Letterboxed title screen / unclickable buttons**: the governor also
  ran on the main menu (panorama frames), shrinking the main render
  target before entering a world — the picture got black bars and every
  mouse click landed offset from the visible buttons. Dynamic scaling
  now applies in-world only (menus always render at native resolution),
  resize handling uses the framebuffer size from the resize event
  instead of querying the window mid-resize, and governor input is
  ignored for the first 2 s after joining a world (load hitches no
  longer slam the scale down). The Video Settings button injection is
  also wrapped so it can never break the screen it decorates.

## [1.0.1] — 2026-12-12

### Fixed

- Startup crash (`IllegalClassLoadError`): the `GameRendererInvoker`
  interface lived inside the mixin package, which Mixin forbids
  referencing from regular code. It now lives in
  `com.novashaders.api`, outside the mixin package.

## [1.0.0] — 2026-12-12

First public release. Full release text:
[`docs/releases/v1.0.0.md`](docs/releases/v1.0.0.md).

### Added

- **Rust core (cdylib + CLI)** — GLSL preprocessor for OptiFine/Iris
  syntax (`#include`, `#define`, `#ifdef/#if/#elif/#else/#endif` with
  expression evaluation, `#pragma once`, `#version` hoisting), parallel
  pack processing across CPU cores, and a content-hash program cache.
  CLI subcommands: `preprocess`, `bench`, `govern`, `hash`.
- **Standalone mode without Iris** — the mod runs Iris shaderpacks by
  itself: pack extraction, Rust preprocessing of `composite*`/`final`
  programs, conversion to vanilla PostChain conventions, generated
  resource pack `NovaShadersStandalone` (format 84.0 for 26.1.2),
  resource reload, and compile-validation of every pass before enabling.
- **Governor v2 (dynamic resolution scaling)** — slow + fast EMA of frame
  times, severity-scaled down-steps (×0.93 / ×0.88 / ×0.82, 10-frame
  cooldown), gentle up-steps (×1.03, 24-frame cooldown), dead-band around
  the target, and snap-to-1.0 above 0.97 scale.
- **Upscale + sharpening** — EASU-lite edge-directed upscale and
  RCAS-lite contrast-adaptive sharpening; a light single-pass variant
  (no sharpening taps) engages from 0.88 scale up.
- **Pack auto-tiers** (`autoRetier`) — when the governor stays at a worse
  tier than the pack was built with, the pack is rebuilt with cheaper
  defines (`RS_LOW` / `RS_ULTRA_LOW`), at most once per 20 s, downwards only.
- **Iris-style GUI** — Nova Shaders screen (scrollable pack list, live
  status, mode/min-scale/quality/auto-tier/HUD controls, FPS and
  fixed-scale sliders, “open shaderpacks folder”), reachable via the
  “Nova Shaders…” button in Video Settings or the **F8** key.
- **Keys F6/F7/F8** — resolution mode cycle, standalone pack cycle, and
  the settings screen; HUD overlay with scale, tier, frame time and the
  active pack name.
- **Pure-Java governor mirror** with the identical algorithm — dynamic
  resolution and upscaling keep working even if the native library
  cannot load (Rust preprocessing is then unavailable).

### Limitations of the first version

- Standalone mode executes only `composite*` and `final`; `gbuffers_*`,
  `deferred*` and `shadow` passes are not run (they need Iris itself),
  and pack uniforms other than samplers stay zero.
- If Iris is installed, running two loaders for the same pack at once is
  not supported — leave `"shaderpack": ""` and let Iris load its pack.

[Unreleased]: https://github.com/Nova-ports/nova-shaders/compare/v1.0.4...HEAD
[1.0.4]: https://github.com/Nova-ports/nova-shaders/releases/tag/v1.0.4
[1.0.3]: https://github.com/Nova-ports/nova-shaders/releases/tag/v1.0.3
[1.0.2]: https://github.com/Nova-ports/nova-shaders/releases/tag/v1.0.2
[1.0.1]: https://github.com/Nova-ports/nova-shaders/releases/tag/v1.0.1
[1.0.0]: https://github.com/Nova-ports/nova-shaders/releases/tag/v1.0.0
