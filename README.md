# Nova Shaders — a Rust shader core for Minecraft 26.1.2 (Fabric)

A mod that makes heavy shaderpacks playable — not by magic, but by asking
the GPU for fewer pixels, upscaling smartly, and doing all shader
preparation work off the render thread in native Rust. It even runs
Iris-style shaderpacks **without Iris installed**.

![Minecraft](https://img.shields.io/badge/Minecraft-26.1.2-44BD32)
![Java](https://img.shields.io/badge/Java-25-ED8B00)
![Fabric Loader](https://img.shields.io/badge/Fabric_Loader-%3E%3D0.19.2-blue)
![Rust](https://img.shields.io/badge/Rust-core-DEA584)
![License](https://img.shields.io/badge/License-MIT-yellow)

> 📚 **Repository docs:** this README — overview, benefits, controls and
> installation; [CHANGELOG.md](CHANGELOG.md) — version history;
> [docs/releases/v1.0.0.md](docs/releases/v1.0.0.md) — the v1.0.0 release
> text. Ready-to-play jar: [novashaders-1.0.0.jar on the v1.0.0 release](https://github.com/Nova-ports/nova-shaders/releases/tag/v1.0.0).

## 🌟 Why even the heaviest shaders fly

Rust cannot make the GPU faster: if a fragment shader asks for 40 texture
fetches per pixel at 4K, no language change makes that free at the same
resolution. Nova Shaders wins where speed is actually available:

### 1. Dynamic resolution — the big win

An adaptive governor (running in Rust) watches your frame times with a
fast + slow EMA pair and steps the internal render scale between 100% and
your configured minimum. The math is quadratic in your favour:

| Scale | Pixels | Typical effect |
|---|---|---|
| 1.00 | 100% | native |
| 0.85 | 72% | −28% GPU load |
| 0.70 | 49% | about 2× fps on pixel-bound packs |
| 0.50 | 25% | survival mode, still full effects |

Steps down are severity-scaled (×0.93 for mild overload, ×0.82 when frames
take twice the budget) and quick (10-frame cooldown), so a sudden heavy
scene reaches a playable scale in a fraction of a second. Steps up are
gentle (×1.03 every 24 frames), with a dead-band around the target, so the
picture never "yo-yos". Near native resolution the scale snaps to exactly
1.0 — no pointless target resizes, no post pass.

### 2. Edge-directed upscale + sharpening

Dropping resolution only helps if the stretched picture still looks good.
The built-in post pass stretches samples **along** edges longer than
**across** them (EASU-lite), then adds contrast-adaptive sharpening
(RCAS-lite) with overshoot protection. Near native scale a light variant
skips the sharpening taps entirely.

### 3. Zero render-thread work when preparing shaders

Switching shaderpacks normally freezes the game while hundreds of GLSL
files are preprocessed line-by-line on the render thread. Here a native
Rust preprocessor (OptiFine/Iris syntax: `#include`, `#define`,
`#ifdef/#if/#elif` with expression evaluation, `#pragma once`, `#version`
handling) runs across **all CPU cores**, expands macros, deletes dead
`#ifdef` branches before the driver ever sees them, and caches results by
content hash. Result: pack switches are fast, and your GPU driver compiles
less code.

### 4. Automatic quality tiers for packs

The governor continuously knows its quality tier (Ultra → Balanced → Lite
→ Potato). Packs can react to injected macros (`RS_TIER`, `RS_LOW`,
`RS_ULTRA_LOW`), and with **auto-tiers** enabled Nova Shaders rebuilds the
active pack with cheaper defines automatically when the governor stays at
a low tier (at most once every 20 s, only downwards). The pack itself
becomes lighter — not just smaller.

### 5. Works even if the native library fails to load

The same governor algorithm is mirrored in pure Java. If the Rust library
cannot load on your system, dynamic resolution and upscaling still work;
only Rust shader preprocessing is unavailable.

## 🎨 Iris shaderpacks — without Iris

Nova Shaders runs Iris-format packs **on its own**, no Iris mod needed:

1. Drop a pack `.zip`/`.jar` (or an extracted folder) into the
   `shaderpacks/` folder in your game directory — the same folder Iris uses.
2. Press **F7** (cycles packs: first → second → … → off), pick the pack in
   the GUI (**F8**), or set `"shaderpack"` in the config.

Under the hood the pack is extracted to a cache, its `composite*` and
`final` programs are preprocessed in Rust, converted to the vanilla
post-chain conventions, assembled into a generated resource pack, and
compile-validated *before* anything is enabled — a broken pack disables
itself cleanly with a log/chat message instead of crashing the game.

> ⚠️ **Honest limits of standalone mode:** only `composite`,
> `composite1..15` and `final` passes run (bloom, tonemapping, vignette,
> colour grading…) on top of the vanilla-lit frame. `gbuffers_*`,
> `deferred*` and `shadow` passes are **not** executed — they need Iris's
> render interception. Non-sampler pack uniforms (time, sun matrices…)
> stay zero. A pack without `composite`/`final` is politely refused.
>
> If you **do** have Iris installed, leave `"shaderpack": ""` in the
> config: Iris loads its own pack (we don't touch it) and Nova Shaders
> keeps doing dynamic resolution on top. Running two loaders for the
> same pack at once is not supported.

## 🖥️ GUI — Iris-style, at F8

Press **F8** in game, or use the **“Nova Shaders…”** button at the bottom
left of Video Settings:

- **Left:** scrollable shaderpack list (`(no pack)` + everything in
  `shaderpacks/`). Click to apply instantly in standalone mode.
- **Right:** live status — active pack, current scale and pixel saving,
  governor tier, frame time vs target, Rust/Java core.
- **Buttons:** resolution mode, minimum scale, pack quality tier
  (rebuilds the pack), pack auto-tiers, HUD on/off.
- **Iris-style sliders:** target FPS (30–240) and fixed scale.
- **Bottom:** “shaderpacks folder” (opens your file explorer), Refresh, Done.

### Controls

| Key | Action |
|---|---|
| **F6** | Resolution mode: auto → fixed → off |
| **F7** | Next shaderpack (standalone cycle) |
| **F8** | Open the Nova Shaders screen |

| Mode | What it does |
|---|---|
| `auto` (default) | Governor moves the scale automatically (1.00 down to your minimum) |
| `fixed` | Fixed scale from config (`fixedScale`, default 0.85) |
| `off` | Native resolution, post effect disabled |

The HUD (top-left) shows mode, scale, pixel percentage, tier, average
frame time and the active pack.

## 📥 Installation

You need: **Minecraft 26.1.2**, **Fabric Loader ≥ 0.19.2**, **Fabric API**
for 26.1.2, and **Java 25** (the launcher provides it for 26.1.2).

1. Download `novashaders-1.0.0.jar` from the
   [v1.0.0 release](https://github.com/Nova-ports/nova-shaders/releases/tag/v1.0.0).
2. Put it into your `mods/` folder.
3. (Optional) Drop a shaderpack `.zip` into `shaderpacks/`, launch the
   game and press **F7** — or open **F8** and click your pack.
4. That's it — Iris is not required. 🎮

## ⚙️ Configuration

Created automatically at `config/novashaders.json` on first launch; the
GUI edits most of these for you:

```json
{
  "mode": "auto",
  "targetFps": 60,
  "minScale": 0.5,
  "fixedScale": 0.85,
  "showHud": true,
  "shaderpack": "",
  "shaderpackTier": -1,
  "autoRetier": true
}
```

| Field | Meaning |
|---|---|
| `mode` | `auto` (governor) · `fixed` · `off` |
| `targetFps` | Frame-rate budget the governor steers to |
| `minScale` | Lowest render scale the governor may reach |
| `fixedScale` | Scale used in `fixed` mode |
| `showHud` | Show the overlay |
| `shaderpack` | Standalone pack file/folder name from `shaderpacks/` (empty = none) |
| `shaderpackTier` | `-1` = auto (governor tier), else forced 0=Ultra … 3=Potato |
| `autoRetier` | Auto-rebuild pack at a cheaper tier when fps stays low |

## ⚠️ Known limitations

- Upscaling happens at main-target resolution (like vanilla post chains):
  below 100% scale the HUD/GUI is slightly softer — the price of speed,
  bounded by your minimum scale.
- Standalone packs: only `composite*`/`final` run; gbuffers/deferred/
  shadow passes and dynamic pack uniforms are not there (see above).
  It is a capable subset, not a full Iris replacement.
- Tier macros (`RS_LOW`…) only affect packs that check them — which is
  exactly what auto-tiers and the pack-quality setting rebuild for.
