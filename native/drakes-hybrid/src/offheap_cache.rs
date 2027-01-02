//! Bounded off-heap compressed LRU cache (pure Rust, zero external dependencies, zero unsafe).
//!
//! Stores caller-provided byte payloads compressed with an LZ77 block codec inside native
//! heap memory (`Vec<u8>`), keeping large caches out of the JVM heap and invisible to the GC.
//! Keys are 192-bit `[u64; 3]` tuples so world UUIDs + coordinates/strides map with zero
//! heap allocations.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

pub const MAX_ENTRY_BYTES: usize = 8 * 1024 * 1024;
const CODEC_RAW: u8 = 0x00;
const CODEC_LZ77: u8 = 0x01;
const HASH_BITS: usize = 12;
const HASH_SIZE: usize = 1 << HASH_BITS;
const MIN_COMPRESS_INPUT: usize = 24;
const MAX_MATCH_OFFSET: usize = 65_535;
const MAX_MATCH_LEN: usize = 131; // 4 + 127
const MAX_LIT_LEN: usize = 128; // 1 + 127

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GetErr {
    NotFound,
    TooSmall(usize),
    Format,
}

#[inline]
fn hash4(b: &[u8], pos: usize) -> usize {
    let v = u32::from_le_bytes([b[pos], b[pos + 1], b[pos + 2], b[pos + 3]]);
    (v.wrapping_mul(2_654_435_761) >> (32 - HASH_BITS)) as usize
}

fn flush_literals(raw: &[u8], mut start: usize, end: usize, out: &mut Vec<u8>) {
    while start < end {
        let len = (end - start).min(MAX_LIT_LEN);
        out.push((len - 1) as u8);
        out.extend_from_slice(&raw[start..start + len]);
        start += len;
    }
}

/// Compresses `raw` using a fast LZ77 block format, falling back to `0x00` passthrough
/// when `raw.len() < 24` or compression does not save bytes.
pub fn compress(raw: &[u8]) -> Vec<u8> {
    if raw.len() < MIN_COMPRESS_INPUT || raw.len() > MAX_ENTRY_BYTES {
        let mut out = Vec::with_capacity(1 + raw.len());
        out.push(CODEC_RAW);
        out.extend_from_slice(raw);
        return out;
    }

    let mut out = Vec::with_capacity(5 + raw.len());
    out.push(CODEC_LZ77);
    out.extend_from_slice(&(raw.len() as u32).to_le_bytes());

    let mut table = [u32::MAX; HASH_SIZE];
    let mut pos = 0usize;
    let mut lit_start = 0usize;
    let limit = raw.len().saturating_sub(3);

    while pos < limit {
        let h = hash4(raw, pos);
        let cand = table[h];
        table[h] = pos as u32;

        if cand != u32::MAX {
            let c = cand as usize;
            let offset = pos - c;
            if offset >= 1
                && offset <= MAX_MATCH_OFFSET
                && raw[c..c + 4] == raw[pos..pos + 4]
            {
                let max_ext = MAX_MATCH_LEN.min(raw.len() - pos);
                let mut mlen = 4usize;
                while mlen < max_ext && raw[c + mlen] == raw[pos + mlen] {
                    mlen += 1;
                }
                if lit_start < pos {
                    flush_literals(raw, lit_start, pos, &mut out);
                }
                out.push(0x80 | ((mlen - 4) as u8));
                out.extend_from_slice(&(offset as u16).to_le_bytes());
                pos += mlen;
                lit_start = pos;
                // Keep output strictly smaller than raw passthrough; abort early if expanding.
                if out.len() >= 1 + raw.len() {
                    let mut fallback = Vec::with_capacity(1 + raw.len());
                    fallback.push(CODEC_RAW);
                    fallback.extend_from_slice(raw);
                    return fallback;
                }
                continue;
            }
        }
        pos += 1;
    }

    if lit_start < raw.len() {
        flush_literals(raw, lit_start, raw.len(), &mut out);
    }

    if out.len() >= 1 + raw.len() {
        let mut fallback = Vec::with_capacity(1 + raw.len());
        fallback.push(CODEC_RAW);
        fallback.extend_from_slice(raw);
        return fallback;
    }
    out
}

/// Decompresses `comp` into `out`, returning the uncompressed byte count on success.
pub fn decompress(comp: &[u8], out: &mut [u8]) -> Option<usize> {
    let &mode = comp.first()?;
    match mode {
        CODEC_RAW => {
            let raw = &comp[1..];
            if out.len() < raw.len() {
                return None;
            }
            out[..raw.len()].copy_from_slice(raw);
            Some(raw.len())
        }
        CODEC_LZ77 => {
            if comp.len() < 5 {
                return None;
            }
            let raw_len = u32::from_le_bytes([comp[1], comp[2], comp[3], comp[4]]) as usize;
            if raw_len > MAX_ENTRY_BYTES || out.len() < raw_len {
                return None;
            }
            let mut i = 5usize;
            let mut written = 0usize;
            while i < comp.len() {
                let tag = comp[i];
                i += 1;
                if tag < 128 {
                    let lit_len = (tag as usize) + 1;
                    let next_i = i.checked_add(lit_len)?;
                    let next_w = written.checked_add(lit_len)?;
                    if next_i > comp.len() || next_w > raw_len {
                        return None;
                    }
                    out[written..next_w].copy_from_slice(&comp[i..next_i]);
                    i = next_i;
                    written = next_w;
                } else {
                    let mlen = ((tag & 0x7F) as usize) + 4;
                    let next_i = i.checked_add(2)?;
                    if next_i > comp.len() {
                        return None;
                    }
                    let offset = u16::from_le_bytes([comp[i], comp[i + 1]]) as usize;
                    i = next_i;
                    let next_w = written.checked_add(mlen)?;
                    if offset == 0 || offset > written || next_w > raw_len {
                        return None;
                    }
                    for _ in 0..mlen {
                        out[written] = out[written - offset];
                        written += 1;
                    }
                }
            }
            if written == raw_len {
                Some(raw_len)
            } else {
                None
            }
        }
        _ => None,
    }
}

struct Node {
    key: [u64; 3],
    compressed: Box<[u8]>,
    raw_len: usize,
    prev: Option<usize>,
    next: Option<usize>,
}

/// O(1) arena-backed intrusive LRU store bounded by both compressed byte budget and entry count.
pub struct OffHeapCache {
    max_bytes: usize,
    max_entries: usize,
    slots: Vec<Option<Node>>,
    free: Vec<usize>,
    index: HashMap<[u64; 3], usize>,
    head: Option<usize>,
    tail: Option<usize>,
    used_bytes: usize,
    raw_bytes: usize,
    hits: u64,
    misses: u64,
    puts: u64,
    evictions: u64,
    invalidations: u64,
}

impl OffHeapCache {
    pub fn new(max_bytes: usize, max_entries: usize) -> Self {
        Self {
            max_bytes,
            max_entries,
            slots: Vec::new(),
            free: Vec::new(),
            index: HashMap::new(),
            head: None,
            tail: None,
            used_bytes: 0,
            raw_bytes: 0,
            hits: 0,
            misses: 0,
            puts: 0,
            evictions: 0,
            invalidations: 0,
        }
    }

    fn unlink(&mut self, idx: usize) {
        let (prev, next) = {
            let n = self.slots[idx].as_ref().expect("slot must exist");
            (n.prev, n.next)
        };
        match prev {
            Some(p) => {
                if let Some(pn) = self.slots[p].as_mut() {
                    pn.next = next;
                }
            }
            None => self.head = next,
        }
        match next {
            Some(nx) => {
                if let Some(nn) = self.slots[nx].as_mut() {
                    nn.prev = prev;
                }
            }
            None => self.tail = prev,
        }
        if let Some(n) = self.slots[idx].as_mut() {
            n.prev = None;
            n.next = None;
        }
    }

    fn push_front(&mut self, idx: usize) {
        let old_head = self.head;
        if let Some(n) = self.slots[idx].as_mut() {
            n.prev = None;
            n.next = old_head;
        }
        match old_head {
            Some(h) => {
                if let Some(hn) = self.slots[h].as_mut() {
                    hn.prev = Some(idx);
                }
            }
            None => self.tail = Some(idx),
        }
        self.head = Some(idx);
    }

    fn move_to_front(&mut self, idx: usize) {
        if self.head == Some(idx) {
            return;
        }
        self.unlink(idx);
        self.push_front(idx);
    }

    fn remove_slot(&mut self, idx: usize) {
        self.unlink(idx);
        if let Some(node) = self.slots[idx].take() {
            self.used_bytes = self.used_bytes.saturating_sub(node.compressed.len());
            self.raw_bytes = self.raw_bytes.saturating_sub(node.raw_len);
            self.index.remove(&node.key);
            self.free.push(idx);
        }
    }

    fn evict_tail(&mut self) -> bool {
        let Some(t) = self.tail else {
            return false;
        };
        self.remove_slot(t);
        self.evictions += 1;
        true
    }

    /// Compresses and inserts `raw` under `key`. Returns stored compressed bytes (0 if skipped).
    pub fn put(&mut self, key: [u64; 3], raw: &[u8]) -> usize {
        if raw.len() > MAX_ENTRY_BYTES || self.max_entries == 0 || self.max_bytes == 0 {
            if let Some(&idx) = self.index.get(&key) {
                self.remove_slot(idx);
                self.invalidations += 1;
            }
            return 0;
        }
        let comp = compress(raw).into_boxed_slice();
        let comp_len = comp.len();
        if comp_len > self.max_bytes {
            if let Some(&idx) = self.index.get(&key) {
                self.remove_slot(idx);
                self.invalidations += 1;
            }
            return 0;
        }

        if let Some(&idx) = self.index.get(&key) {
            if let Some(node) = self.slots[idx].as_mut() {
                self.used_bytes = self.used_bytes.saturating_sub(node.compressed.len()) + comp_len;
                self.raw_bytes = self.raw_bytes.saturating_sub(node.raw_len) + raw.len();
                node.compressed = comp;
                node.raw_len = raw.len();
            }
            self.move_to_front(idx);
            while (self.used_bytes > self.max_bytes || self.index.len() > self.max_entries)
                && self.index.len() > 1
            {
                if !self.evict_tail() {
                    break;
                }
            }
            self.puts += 1;
            return comp_len;
        }

        while self.used_bytes + comp_len > self.max_bytes || self.index.len() >= self.max_entries {
            if !self.evict_tail() {
                break;
            }
        }

        let idx = match self.free.pop() {
            Some(free_idx) => {
                self.slots[free_idx] = Some(Node {
                    key,
                    compressed: comp,
                    raw_len: raw.len(),
                    prev: None,
                    next: None,
                });
                free_idx
            }
            None => {
                let next_idx = self.slots.len();
                self.slots.push(Some(Node {
                    key,
                    compressed: comp,
                    raw_len: raw.len(),
                    prev: None,
                    next: None,
                }));
                next_idx
            }
        };
        self.used_bytes += comp_len;
        self.raw_bytes += raw.len();
        self.index.insert(key, idx);
        self.push_front(idx);
        self.puts += 1;
        comp_len
    }

    /// Looks up `key` and decompresses into `out`. Does not alter hit/miss counters on `TooSmall`.
    pub fn get(&mut self, key: [u64; 3], out: &mut [u8]) -> Result<usize, GetErr> {
        let Some(&idx) = self.index.get(&key) else {
            self.misses += 1;
            return Err(GetErr::NotFound);
        };
        let raw_len = self.slots[idx].as_ref().expect("indexed slot").raw_len;
        if out.len() < raw_len {
            return Err(GetErr::TooSmall(raw_len));
        }
        self.move_to_front(idx);
        let res = {
            let comp = &self.slots[idx].as_ref().expect("indexed slot").compressed;
            decompress(comp, out)
        };
        match res {
            Some(n) => {
                self.hits += 1;
                Ok(n)
            }
            None => Err(GetErr::Format),
        }
    }

    pub fn remove(&mut self, key: [u64; 3]) -> bool {
        let Some(&idx) = self.index.get(&key) else {
            return false;
        };
        self.remove_slot(idx);
        self.invalidations += 1;
        true
    }

    pub fn remove_by_prefix(&mut self, k0: u64, k1: u64) -> usize {
        let matches: Vec<usize> = self
            .index
            .iter()
            .filter_map(|(k, &idx)| if k[0] == k0 && k[1] == k1 { Some(idx) } else { None })
            .collect();
        let count = matches.len();
        for idx in matches {
            self.remove_slot(idx);
        }
        self.invalidations += count as u64;
        count
    }

    pub fn clear(&mut self) -> usize {
        let count = self.index.len();
        self.slots.clear();
        self.free.clear();
        self.index.clear();
        self.head = None;
        self.tail = None;
        self.used_bytes = 0;
        self.raw_bytes = 0;
        self.invalidations += count as u64;
        count
    }

    pub fn stats(&self) -> [i64; 8] {
        [
            self.index.len() as i64,
            self.used_bytes as i64,
            self.raw_bytes as i64,
            self.hits as i64,
            self.misses as i64,
            self.puts as i64,
            self.evictions as i64,
            self.invalidations as i64,
        ]
    }
}

// ---- Handle registry (shared across threads via Mutex<OffHeapCache>) ----
static REGISTRY: Mutex<Vec<Option<Arc<Mutex<OffHeapCache>>>>> = Mutex::new(Vec::new());

pub fn create(max_bytes: usize, max_entries: usize) -> i64 {
    let cache = Arc::new(Mutex::new(OffHeapCache::new(max_bytes, max_entries)));
    let mut reg = REGISTRY.lock().unwrap_or_else(|e| e.into_inner());
    for (i, slot) in reg.iter_mut().enumerate() {
        if slot.is_none() {
            *slot = Some(cache);
            return (i + 1) as i64;
        }
    }
    reg.push(Some(cache));
    reg.len() as i64
}

pub fn get_handle(h: i64) -> Option<Arc<Mutex<OffHeapCache>>> {
    if h <= 0 {
        return None;
    }
    let reg = REGISTRY.lock().unwrap_or_else(|e| e.into_inner());
    reg.get((h as usize).checked_sub(1)?)?.clone()
}

pub fn free(h: i64) {
    if h <= 0 {
        return;
    }
    let mut reg = REGISTRY.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(slot) = (h as usize).checked_sub(1).and_then(|i| reg.get_mut(i)) {
        *slot = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::thread;

    #[test]
    fn compressed_storage_does_not_retain_raw_sized_allocation() {
        let mut cache = OffHeapCache::new(65536, 16);
        cache.put([1, 2, 3], &vec![7u8; 1_000_000]);
        let node = cache.slots[cache.index[&[1, 2, 3]]].as_ref().unwrap();
        assert_eq!(std::mem::size_of_val(&*node.compressed), node.compressed.len());
        assert!(node.compressed.len() < 65536);
    }

    fn roundtrip_check(raw: &[u8]) -> Vec<u8> {
        let comp = compress(raw);
        let mut out = vec![0u8; raw.len()];
        let n = decompress(&comp, &mut out).expect("valid decompression");
        assert_eq!(n, raw.len());
        assert_eq!(out, raw);
        comp
    }

    #[test]
    fn codec_roundtrips_and_ratios() {
        roundtrip_check(&[]);
        roundtrip_check(&[42]);
        roundtrip_check(&[1, 2, 3, 4, 5, 6, 7, 8, 9, 10]);
        roundtrip_check(&vec![7u8; 23]);

        // Highly repetitive Minecraft-like column/tile bytes
        let mut terrain = Vec::with_capacity(16_384);
        for i in 0..16_384 {
            terrain.push(match i % 32 {
                0..=20 => 1,
                21..=28 => 3,
                _ => (i & 7) as u8,
            });
        }
        let comp = roundtrip_check(&terrain);
        assert!(comp.len() < terrain.len() / 2, "comp={} raw={}", comp.len(), terrain.len());

        // Overlapping RLE match
        let rle = vec![b'A'; 10_000];
        let comp_rle = roundtrip_check(&rle);
        assert!(comp_rle.len() < 250, "comp_rle={}", comp_rle.len());

        // Incompressible pseudo-random bytes -> falls back to 0x00 passthrough
        let mut x = 0x9E37_79B9_7F4A_7C15u64;
        let mut rand_bytes = vec![0u8; 2048];
        for b in &mut rand_bytes {
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            *b = (x >> 24) as u8;
        }
        let comp_rand = roundtrip_check(&rand_bytes);
        assert_eq!(comp_rand.len(), rand_bytes.len() + 1);
        assert_eq!(comp_rand[0], CODEC_RAW);
    }

    #[test]
    fn decoder_rejects_corrupt_and_truncated_streams() {
        let raw = vec![b'Z'; 512];
        let comp = compress(&raw);
        let mut out = vec![0u8; 512];
        assert!(decompress(&[], &mut out).is_none());
        assert!(decompress(&[99, 1, 2], &mut out).is_none());
        assert!(decompress(&comp[..comp.len() - 1], &mut out).is_none());
        assert!(decompress(&comp, &mut out[..100]).is_none());
        // Offset 0 back-reference is invalid
        let bad_off = [CODEC_LZ77, 10, 0, 0, 0, 0, b'a', 0x80, 0, 0];
        assert!(decompress(&bad_off, &mut out).is_none());
    }

    #[test]
    fn lru_eviction_by_entries_and_bytes_and_mru_promotion() {
        let mut c = OffHeapCache::new(10_000, 3);
        let p1 = vec![1u8; 64];
        let p2 = vec![2u8; 64];
        let p3 = vec![3u8; 64];
        let p4 = vec![4u8; 64];
        c.put([0, 0, 1], &p1);
        c.put([0, 0, 2], &p2);
        c.put([0, 0, 3], &p3);
        let mut buf = vec![0u8; 64];
        // Promote key 1 to MRU; now key 2 is LRU
        assert_eq!(c.get([0, 0, 1], &mut buf), Ok(64));
        c.put([0, 0, 4], &p4);
        assert_eq!(c.get([0, 0, 2], &mut buf), Err(GetErr::NotFound));
        assert_eq!(c.get([0, 0, 1], &mut buf), Ok(64));

        // Byte-budget eviction with incompressible payloads
        let mut bc = OffHeapCache::new(100, 10);
        let a: Vec<u8> = (0..40).map(|i| (i * 73) as u8).collect();
        let b: Vec<u8> = (0..40).map(|i| (i * 97) as u8).collect();
        let d: Vec<u8> = (0..40).map(|i| (i * 131) as u8).collect();
        bc.put([1, 1, 1], &a); // 41 bytes
        bc.put([1, 1, 2], &b); // 41 bytes -> total 82
        bc.put([1, 1, 3], &d); // needs 41 -> evicts key 1 -> total 82
        let mut out = vec![0u8; 40];
        assert_eq!(bc.get([1, 1, 1], &mut out), Err(GetErr::NotFound));
        assert_eq!(bc.get([1, 1, 2], &mut out), Ok(40));
        assert_eq!(bc.get([1, 1, 3], &mut out), Ok(40));
        assert_eq!(bc.stats()[6], 1); // 1 eviction
    }

    #[test]
    fn update_in_place_prefix_remove_clear_and_oversized() {
        let mut c = OffHeapCache::new(500, 8);
        let big_incomp: Vec<u8> = (0..600).map(|i| ((i * 251) ^ (i >> 2)) as u8).collect();
        assert_eq!(c.put([1, 2, 9], &big_incomp), 0); // oversized compressed > 500 -> skipped

        c.put([10, 20, 1], &[1u8; 100]);
        c.put([10, 20, 2], &[2u8; 200]);
        c.put([10, 99, 1], &[3u8; 100]);
        // Update existing key 10,20,1 with different size
        c.put([10, 20, 1], &[4u8; 150]);
        let mut out = vec![0u8; 50];
        assert_eq!(c.get([10, 20, 1], &mut out), Err(GetErr::TooSmall(150)));
        out.resize(150, 0);
        assert_eq!(c.get([10, 20, 1], &mut out), Ok(150));
        assert!(out.iter().all(|&b| b == 4));

        assert_eq!(c.remove_by_prefix(10, 20), 2);
        assert_eq!(c.stats()[0], 1);
        assert!(c.remove([10, 99, 1]));
        assert!(!c.remove([10, 99, 1]));
        assert_eq!(c.clear(), 0);
        c.put([1, 1, 1], &[5u8; 40]);
        assert_eq!(c.clear(), 1);
        let st = c.stats();
        assert_eq!(st[0], 0);
        assert_eq!(st[1], 0);
        assert_eq!(st[2], 0);
        assert_eq!(st[7], 4); // 2 prefix + 1 remove + 1 clear
    }

    #[test]
    fn handle_lifecycle_and_multithreaded_safety() {
        let h = create(64 * 1024, 256);
        assert!(h > 0 && get_handle(h).is_some());
        let arc = get_handle(h).unwrap();
        let mut joins = Vec::new();
        for tid in 0..4u64 {
            let a = Arc::clone(&arc);
            joins.push(thread::spawn(move || {
                let mut buf = vec![0u8; 256];
                for i in 0..50u64 {
                    let payload = vec![(tid ^ i) as u8; 128];
                    let mut guard = a.lock().unwrap();
                    guard.put([tid, 0, i], &payload);
                    assert_eq!(guard.get([tid, 0, i], &mut buf), Ok(128));
                }
            }));
        }
        for j in joins {
            j.join().unwrap();
        }
        drop(arc);
        free(h);
        assert!(get_handle(h).is_none());
        assert!(get_handle(0).is_none());
    }
}
