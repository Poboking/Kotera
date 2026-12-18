//! SFMT19937 / 原版 MTRandom 的 Rust 逐位复刻（M1 RNG 面）。
//!
//! 真值来源（只读）：
//! - `core-vm/src/jvmMain/kotlin/com/eratw/port/core/rand/Sfmt19937.kt`（Kotlin 语义基线）
//! - `reference/emuera-cs/MinorShift.Emuera.Runtime.Utils/MTRandom.cs:5-165`（C# 原始算法）
//! - `fixtures/kernel-vectors/text-rng/rng_vectors.tsv`（由 Kotlin Sfmt19937 导出的 5 种子全流向量）
//!
//! 语义要点：
//! - 状态布局：624 个 `u32` 状态字 + `i32` 游标（对应 `Long[625]` 的 [0..623] 低 32 位 + [624] idx）；
//! - `next_u64()` 第一个 u32 进高位（C# 左操作数先求值）；
//! - `next_bound(bound)` 为无符号 64 位取模，`bound > 0`；
//! - 负 `idx` 在 Kotlin 里于下一次取值时抛数组越界，Rust 侧同样 panic（不静默纠正）。

/// 状态字数（MTRandom.cs:21）。
pub const STATE_SIZE: usize = 624;
/// 快照长度：624 状态字 + 1 个 idx（MTRandom.cs:21-23、69-80）。
pub const RANDDATA_LEN: usize = 625;

const UINT32_MASK: u64 = 0xFFFF_FFFF;
const MULT: u64 = 1_812_433_253;
/// 奇偶校验掩码 {PARITY1..4}（MTRandom.cs:9-15、106）。
const PARITY: [u32; 4] = [1, 0, 0, 331_998_852];
const MASK_W3: u32 = 0xBFFF_FFF6;
const MASK_W2: u32 = 0xBFFA_FFFF;
const MASK_W1: u32 = 0xDDFE_CB7F;
const MASK_W0: u32 = 0xDFFF_FFEF;

/// 可移植快照（对应 Kotlin `state(): LongArray` 的语义内容）：[0..623] 状态字，`idx` 游标。
///
/// 存档/连接层写 625 个 32 位槽时按 `words[i]` 与 `idx as u32` 落字节；本 crate 不做字节序编码。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SfmtState {
    pub words: [u32; STATE_SIZE],
    pub idx: i32,
}

/// SFMT19937 实例（对应 `Sfmt19937`）。
#[derive(Clone, Debug)]
pub struct Sfmt19937 {
    sfmt: [u32; STATE_SIZE],
    idx: i32,
}

impl Sfmt19937 {
    /// 播种并返回（对应 `Sfmt19937(seed: Long)` → `reseed`；seed 只取低 32 位）。
    pub fn new(seed: u64) -> Self {
        let mut r = Self {
            sfmt: [0; STATE_SIZE],
            idx: STATE_SIZE as i32,
        };
        r.reseed(seed);
        r
    }

    /// 重播种 = `init_gen_rand((uint)seed)` + `period_certification` + `idx = 624`。
    pub fn reseed(&mut self, seed: u64) {
        self.sfmt[0] = (seed & UINT32_MASK) as u32;
        for i in 1..STATE_SIZE {
            let prev = self.sfmt[i - 1] as u64;
            let v = (MULT * ((prev ^ (prev >> 30)) as u64) + i as u64) & UINT32_MASK;
            self.sfmt[i] = v as u32;
        }
        self.period_certification();
        self.idx = STATE_SIZE as i32;
    }

    /// `next(bound)`：无符号 64 位取模，每次固定消耗两个 u32。
    ///
    /// 上界非正时 Kotlin `require` 抛 `IllegalArgumentException`，Rust 侧 panic（含同样语义）。
    pub fn next_bound(&mut self, bound: i64) -> i64 {
        assert!(bound > 0, "随机数上界必须为正数（实际 {bound}）");
        let v = self.next_u64() as u64;
        (v % (bound as u64)) as i64
    }

    /// `NextUInt64() = ((ulong)NextUInt32() << 32) + NextUInt32()`（高位先取）。
    pub fn next_u64(&mut self) -> u64 {
        let hi = self.next_u32() as u64;
        let lo = self.next_u32() as u64;
        (hi << 32) | lo
    }

    /// `NextDouble() = (double)NextUInt32() * 2.3283064365386963E-10`。
    pub fn next_double(&mut self) -> f64 {
        self.next_u32() as f64 * 2.328_306_436_538_696_3e-10
    }

    /// 取一个 u32：`idx >= 624` 时先滚动 624 字并置 `idx = 0`，返回 `sfmt[idx++]`。
    pub fn next_u32(&mut self) -> u32 {
        if self.idx >= STATE_SIZE as i32 {
            self.gen_rand_all();
            self.idx = 0;
        }
        // 负 idx 与 Kotlin `LongArray[负]` 同样越界：Rust 侧此处 panic。
        let v = self.sfmt[self.idx as usize];
        self.idx = self.idx.wrapping_add(1);
        v
    }

    /// 导出快照。
    pub fn export_state(&self) -> SfmtState {
        SfmtState {
            words: self.sfmt,
            idx: self.idx,
        }
    }

    /// 从快照重建（对应 `loadState(LongArray)`：状态字取低 32 位，idx 取 `toInt()`）。
    pub fn import_state(state: &SfmtState) -> Self {
        Self {
            sfmt: state.words,
            idx: state.idx,
        }
    }

    /// 导出 625 槽（对应 Kotlin `state(): LongArray`）：[0..623] 状态字（零扩展），[624] idx（符号扩展）。
    pub fn state_words(&self) -> [u64; RANDDATA_LEN] {
        let mut out = [0u64; RANDDATA_LEN];
        for (i, w) in self.sfmt.iter().enumerate() {
            out[i] = *w as u64;
        }
        out[STATE_SIZE] = self.idx as i64 as u64;
        out
    }

    /// 从 625 槽装载（对应 `loadState(LongArray)`：长度必须 625，否则 Kotlin `require` 抛 IllegalArgumentException）。
    pub fn load_state_words(&mut self, data: &[u64; RANDDATA_LEN]) {
        for i in 0..STATE_SIZE {
            self.sfmt[i] = (data[i] & UINT32_MASK) as u32;
        }
        self.idx = data[STATE_SIZE] as i64 as i32;
    }

    /// SFMT19937 奇偶校验（MTRandom.cs:104-134）。
    fn period_certification(&mut self) {
        let mut inner: u32 = 0;
        for i in 0..4 {
            inner ^= self.sfmt[i] & PARITY[i];
        }
        let mut k = 16;
        while k > 0 {
            inner ^= inner >> k;
            k >>= 1;
        }
        inner &= 1;
        if inner == 1 {
            return;
        }
        for i in 0..4 {
            let mut bit: u32 = 1;
            for _ in 0..32 {
                if bit & PARITY[i] != 0 {
                    self.sfmt[i] ^= bit;
                    return;
                }
                bit <<= 1;
            }
        }
    }

    /// `gen_rand_all()` → `gen_rand_all_19937()`（MTRandom.cs:136-164），156 个 128-bit 块就地滚动。
    fn gen_rand_all(&mut self) {
        let a = &mut self.sfmt;
        let mut num: usize = 0;
        let mut num2: usize = 488;
        let mut num3: usize = 616;
        let mut num4: usize = 620;
        loop {
            a[num + 3] = a[num + 3]
                ^ (a[num + 3] << 8)
                ^ (a[num + 2] >> 24)
                ^ (a[num3 + 3] >> 8)
                ^ ((a[num2 + 3] >> 11) & MASK_W3)
                ^ (a[num4 + 3] << 18);
            a[num + 2] = a[num + 2]
                ^ (a[num + 2] << 8)
                ^ (a[num + 1] >> 24)
                ^ (a[num3 + 3] << 24)
                ^ (a[num3 + 2] >> 8)
                ^ ((a[num2 + 2] >> 11) & MASK_W2)
                ^ (a[num4 + 2] << 18);
            a[num + 1] = a[num + 1]
                ^ (a[num + 1] << 8)
                ^ (a[num] >> 24)
                ^ (a[num3 + 2] << 24)
                ^ (a[num3 + 1] >> 8)
                ^ ((a[num2 + 1] >> 11) & MASK_W1)
                ^ (a[num4 + 1] << 18);
            a[num] = a[num]
                ^ (a[num] << 8)
                ^ (a[num3 + 1] << 24)
                ^ (a[num3] >> 8)
                ^ ((a[num2] >> 11) & MASK_W0)
                ^ (a[num4] << 18);
            num3 = num4;
            num4 = num;
            num += 4;
            num2 += 4;
            if num2 >= STATE_SIZE {
                num2 = 0;
            }
            if num >= STATE_SIZE {
                break;
            }
        }
    }
}
