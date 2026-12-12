//! Content-addressed cache for preprocessed programs.
//!
//! Key = FNV-1a hash of the final assembled source. Value = the source
//! itself, kept in memory (bounded LRU) and optionally on disk under
//! `<gameDir>/novashaders/cache/<hash>.glsl`. A hit means: identical bytes
//! already went through the pipeline once, skip the work entirely. The file
//! starts with a magic comment carrying the hash so a truncated/corrupted
//! entry is detected and evicted instead of fed to the GPU driver.

use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;

const MAGIC_PREFIX: &str = "// novashaders:v1 ";

pub struct ProgramCache {
    dir: Option<PathBuf>,
    memory: HashMap<String, String>,
    order: VecDeque<String>,
    capacity: usize,
    hits: u64,
    misses: u64,
}

impl ProgramCache {
    pub fn new(dir: Option<PathBuf>, capacity: usize) -> Self {
        ProgramCache {
            dir,
            memory: HashMap::new(),
            order: VecDeque::new(),
            capacity: capacity.max(1),
            hits: 0,
            misses: 0,
        }
    }

    pub fn get(&mut self, hash: &str) -> Option<String> {
        if let Some(src) = self.memory.get(hash) {
            self.hits += 1;
            return Some(src.clone());
        }
        if let Some(dir) = &self.dir {
            let path = dir.join(format!("{hash}.glsl"));
            if let Ok(content) = std::fs::read_to_string(&path) {
                if content.starts_with(&format!("{MAGIC_PREFIX}{hash}")) {
                    self.hits += 1;
                    self.put_memory(hash.to_string(), content.clone());
                    return Some(strip_magic(&content));
                }
            }
        }
        self.misses += 1;
        None
    }

    pub fn put(&mut self, hash: &str, source: &str) {
        if let Some(dir) = &self.dir {
            let _ = std::fs::create_dir_all(dir);
            let path = dir.join(format!("{hash}.glsl"));
            let _ = std::fs::write(&path, format!("{MAGIC_PREFIX}{hash}\n{source}"));
        }
        self.put_memory(hash.to_string(), source.to_string());
    }

    fn put_memory(&mut self, hash: String, source: String) {
        if !self.memory.contains_key(&hash) {
            self.order.push_back(hash.clone());
            while self.order.len() > self.capacity {
                if let Some(old) = self.order.pop_front() {
                    self.memory.remove(&old);
                } else {
                    break;
                }
            }
        }
        self.memory.insert(hash, source);
    }

    pub fn stats(&self) -> (u64, u64) {
        (self.hits, self.misses)
    }

    pub fn len(&self) -> usize {
        self.memory.len()
    }

    pub fn is_empty(&self) -> bool {
        self.memory.is_empty()
    }
}

fn strip_magic(content: &str) -> String {
    match content.find('\n') {
        Some(idx) => content[idx + 1..].to_string(),
        None => content.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::optimize::hash_hex;

    #[test]
    fn memory_roundtrip() {
        let mut c = ProgramCache::new(None, 8);
        let src = "#version 330\nvoid main() {}\n";
        let h = hash_hex(src);
        assert!(c.get(&h).is_none());
        c.put(&h, src);
        assert_eq!(c.get(&h).unwrap(), src);
        assert_eq!(c.stats(), (1, 1));
    }

    #[test]
    fn disk_roundtrip_and_corruption_eviction() {
        let dir = std::env::temp_dir().join(format!("novashaders-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let src = "#version 330\nvoid main() { gl_FragColor = vec4(1.0); }\n";
        let h = hash_hex(src);
        {
            let mut c = ProgramCache::new(Some(dir.clone()), 8);
            c.put(&h, src);
        }
        {
            let mut c = ProgramCache::new(Some(dir.clone()), 8);
            assert_eq!(c.get(&h).unwrap(), src);
        }
        // Corrupt the entry: magic mismatch must be treated as a miss.
        std::fs::write(dir.join(format!("{h}.glsl")), "garbage").unwrap();
        let mut c = ProgramCache::new(Some(dir.clone()), 8);
        assert!(c.get(&h).is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn lru_evicts_oldest() {
        let mut c = ProgramCache::new(None, 2);
        c.put("a", "1");
        c.put("b", "2");
        c.put("c", "3");
        assert!(c.get("a").is_none());
        assert!(c.get("c").is_some());
    }
}
