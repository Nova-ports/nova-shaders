//! Adaptive quality governor — dynamic resolution scaling (DRS).
//!
//! The single most effective "make heavy shaders fly" technique is not a
//! faster preprocessor, it is asking the GPU to draw fewer pixels. This
//! controller watches an exponential moving average of frame times and
//! steps the internal render scale between 1.00 and 0.50:
//!
//! * Effective frame time = blend of a slow EMA (α=0.05) and a fast EMA
//!   (α=0.20), so a suddenly heavy scene (forest, village, pack enable) is
//!   reacted to within a few frames instead of half a second.
//! * Overload steps are severity-scaled (×0.93 mild, ×0.88 at 1.5× over,
//!   ×0.82 at 2× over) with a short 10-frame cooldown — reach a playable
//!   scale fast. Recovery steps are ×1.03 with a long 24-frame cooldown.
//!   (The asymmetry matters: a pack that got cheaper at low scale must be
//!   able to probe its way back up instead of getting stuck at the floor,
//!   but climbing must never yo-yo.)
//! * A dead-band around the target keeps the picture perfectly still when
//!   the frame budget is met — most of the time nothing changes at all.
//!
//! The Java side applies `scale` to the main render target size and enables
//! the upscale+sharpen post pass while scale < 1.0. Quality *tier* derived
//! from the scale additionally feeds `RS_TIER` defines to shaderpacks.

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum Tier {
    /// scale == 1.00, native resolution.
    Ultra = 0,
    /// 0.85 <= scale < 1.00.
    Balanced = 1,
    /// 0.70 <= scale < 0.85.
    Lite = 2,
    /// scale < 0.70 — survival mode, still full effects pipeline.
    Potato = 3,
}

impl Tier {
    pub fn from_scale(scale: f64) -> Tier {
        if scale >= 0.995 {
            Tier::Ultra
        } else if scale >= 0.85 {
            Tier::Balanced
        } else if scale >= 0.70 {
            Tier::Lite
        } else {
            Tier::Potato
        }
    }

    pub fn as_u8(self) -> u8 {
        self as u8
    }

    pub fn name(self) -> &'static str {
        match self {
            Tier::Ultra => "Ultra",
            Tier::Balanced => "Balanced",
            Tier::Lite => "Lite",
            Tier::Potato => "Potato",
        }
    }
}

pub struct Governor {
    target_ms: f64,
    ema_ms: f64,
    ema_fast_ms: f64,
    scale: f64,
    min_scale: f64,
    max_scale: f64,
    cooldown: u32,
    frames_seen: u64,
}

const COOLDOWN_DOWN_FRAMES: u32 = 10;
const COOLDOWN_UP_FRAMES: u32 = 24;
const EMA_ALPHA: f64 = 0.05;
const EMA_FAST_ALPHA: f64 = 0.20;

impl Governor {
    pub fn new(target_fps: f64) -> Self {
        let fps = if target_fps.is_finite() && target_fps > 1.0 {
            target_fps
        } else {
            60.0
        };
        Governor {
            target_ms: 1000.0 / fps,
            ema_ms: 1000.0 / fps,
            ema_fast_ms: 1000.0 / fps,
            scale: 1.0,
            min_scale: 0.50,
            max_scale: 1.0,
            cooldown: 0,
            frames_seen: 0,
        }
    }

    pub fn with_range(target_fps: f64, min_scale: f64, max_scale: f64) -> Self {
        let mut g = Governor::new(target_fps);
        g.min_scale = min_scale.clamp(0.25, 1.0);
        g.max_scale = max_scale.clamp(g.min_scale, 1.0);
        g.scale = g.max_scale;
        g
    }

    /// Feed one rendered frame's duration. Returns the (possibly updated)
    /// render scale in `[min_scale, max_scale]`.
    pub fn update(&mut self, frame_ms: f64) -> f64 {
        if !frame_ms.is_finite() || frame_ms <= 0.0 {
            return self.scale;
        }
        // Clamp absurd spikes (alt-tab, GC pause) so one hitch cannot
        // slam the resolution to the floor. 2.2x target is still far above
        // any sustained-heavy-frame signal the controller must react to.
        let clamped = frame_ms.min(self.target_ms * 2.2);
        self.ema_ms += (clamped - self.ema_ms) * EMA_ALPHA;
        self.ema_fast_ms += (clamped - self.ema_fast_ms) * EMA_FAST_ALPHA;
        self.frames_seen += 1;

        if self.cooldown > 0 {
            self.cooldown -= 1;
            return self.scale;
        }

        // Blend: mostly the stable EMA, enough fast EMA to react quickly
        // to a scene change without chasing single-frame noise.
        let effective = self.ema_ms * 0.65 + self.ema_fast_ms * 0.35;
        let ratio = effective / self.target_ms;
        if ratio > 1.15 && self.scale > self.min_scale {
            let factor = if ratio >= 2.0 {
                0.82
            } else if ratio >= 1.5 {
                0.88
            } else {
                0.93
            };
            self.scale = (self.scale * factor).max(self.min_scale);
            self.cooldown = COOLDOWN_DOWN_FRAMES;
        } else if ratio < 0.90 && self.scale < self.max_scale {
            self.scale = (self.scale * 1.03).min(self.max_scale);
            self.cooldown = COOLDOWN_UP_FRAMES;
        }
        self.scale
    }

    pub fn scale(&self) -> f64 {
        self.scale
    }

    pub fn tier(&self) -> Tier {
        Tier::from_scale(self.scale)
    }

    pub fn ema_ms(&self) -> f64 {
        self.ema_ms
    }

    pub fn target_ms(&self) -> f64 {
        self.target_ms
    }

    pub fn frames_seen(&self) -> u64 {
        self.frames_seen
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn heavy_frames_drive_scale_down() {
        let mut g = Governor::new(60.0);
        for _ in 0..600 {
            g.update(33.0); // ~30 fps raw
        }
        assert!(g.scale() <= 0.60, "scale should drop hard, got {}", g.scale());
        assert_eq!(g.tier(), Tier::Potato);
    }

    #[test]
    fn light_frames_recover_scale_to_full() {
        let mut g = Governor::new(60.0);
        for _ in 0..600 {
            g.update(33.0);
        }
        assert!(g.scale() < 0.7);
        for _ in 0..4000 {
            g.update(8.0); // plenty of headroom
        }
        assert_eq!(g.scale(), 1.0);
        assert_eq!(g.tier(), Tier::Ultra);
    }

    #[test]
    fn on_target_frames_leave_scale_stable() {
        let mut g = Governor::new(60.0);
        for _ in 0..1000 {
            g.update(16.7);
        }
        assert_eq!(g.scale(), 1.0, "dead-band must prevent pointless rescaling");
    }

    #[test]
    fn single_spike_does_not_slam_resolution() {
        let mut g = Governor::new(60.0);
        for _ in 0..120 {
            g.update(16.7);
        }
        g.update(900.0); // alt-tab hitch
        assert_eq!(g.scale(), 1.0);
    }

    #[test]
    fn invalid_input_is_ignored() {
        let mut g = Governor::new(60.0);
        assert_eq!(g.update(f64::NAN), 1.0);
        assert_eq!(g.update(-5.0), 1.0);
        assert_eq!(g.update(0.0), 1.0);
    }

    #[test]
    fn severe_overload_drops_scale_fast() {
        // 2x over budget sustained: severity steps (x0.82/x0.88) with the
        // short down-cooldown must reach the floor well within 300 frames.
        let mut g = Governor::new(60.0);
        let mut frames_to_floor = 0u64;
        for i in 1..=300 {
            g.update(33.4); // ~2x target
            if g.scale() <= 0.51 && frames_to_floor == 0 {
                frames_to_floor = i;
                break;
            }
        }
        assert!(frames_to_floor > 0, "never reached floor, scale {}", g.scale());
        assert!(frames_to_floor <= 200, "too slow: {frames_to_floor} frames");
    }

    #[test]
    fn custom_min_scale_is_respected() {
        let mut g = Governor::with_range(60.0, 0.35, 1.0);
        for _ in 0..900 {
            g.update(33.0);
        }
        assert_eq!(g.scale(), 0.35);
    }

    #[test]
    fn tier_boundaries() {
        assert_eq!(Tier::from_scale(1.0), Tier::Ultra);
        assert_eq!(Tier::from_scale(0.9), Tier::Balanced);
        assert_eq!(Tier::from_scale(0.75), Tier::Lite);
        assert_eq!(Tier::from_scale(0.6), Tier::Potato);
    }
}
