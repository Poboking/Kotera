//! 阶段计时 —— 编译器性能工作的度量基建（`ERBCC_TIMING=1` 开启）。
//!
//! 只读一个环境变量、只在开启时记 `Instant`；不触碰任何产物字节，也不改变任何控制流，
//! 故可长期留在主干：关闭态的开销是每次 [`Timing::from_env`] 一次 `std::env::var`
//! 加每相位一次布尔判断。
//!
//! 为什么不用第三方 profiler：本项目要求「读数可复现、随代码入库、任何机器能重跑」，
//! `perf` / `vtune` / ETW 在 CI 与协作者机器上都不可得。阶段计时是唯一的最小公共集；
//! 需要函数级火焰图时再单独上 profiler，不作为入库判据。
//!
//! 用法（只看不判红，**任何闸都不许拿它当判据**）：
//!
//! ```text
//! ERBCC_TIMING=1 target/release/family-cmp <语料> --baseline ... --funcodes ...
//! ```
//!
//! 输出形如（stderr 一行，便于 `grep '^\[erbcc-timing\]'`）：
//!
//! ```text
//! [erbcc-timing] label=collect walk+sort=96ms decl-scan=38ms prescan=7941ms setup=204ms parse+lower=191002ms total=199281ms
//! ```

use std::time::{Duration, Instant};

/// 累计式阶段计时器：一次 [`lap`](Self::lap) 记下「距上一次 lap 的耗时」。
pub struct Timing {
    on: bool,
    label: String,
    /// 上一次 lap 的时刻；`from_env` 时置为构造时刻。
    last: Instant,
    marks: Vec<(&'static str, Duration)>,
}

impl Timing {
    /// 读 `ERBCC_TIMING`（非空且不为 `0` 即开），并记下起点。
    ///
    /// `label` 只进输出行，用于区分同一进程内多个计时器（如 `collect` / `emit`）。
    pub fn from_env(label: &str) -> Self {
        Self {
            on: enabled(),
            label: label.to_string(),
            last: Instant::now(),
            marks: Vec::new(),
        }
    }

    /// 关闭态的计时器（单测里显式要一个不上报的实例时用）。
    pub fn off(label: &str) -> Self {
        Self {
            on: false,
            label: label.to_string(),
            last: Instant::now(),
            marks: Vec::new(),
        }
    }

    pub fn is_on(&self) -> bool {
        self.on
    }

    /// 记一段：耗时 = 距上次 lap（或构造）的墙钟。
    ///
    /// 关闭态直接返回，不分配、不入表 —— 因此可以放心插在热路径的相位边界上。
    pub fn lap(&mut self, name: &'static str) {
        if !self.on {
            return;
        }
        let now = Instant::now();
        self.marks.push((name, now.duration_since(self.last)));
        self.last = now;
    }

    /// 把已记的相位打成一行 stderr。关闭态什么都不做。
    pub fn report(&self) {
        if !self.on || self.marks.is_empty() {
            return;
        }
        let mut line = format!("[erbcc-timing] label={}", self.label);
        let mut total = Duration::ZERO;
        for (name, d) in &self.marks {
            total += *d;
            line.push(' ');
            line.push_str(name);
            line.push('=');
            line.push_str(&format!("{}ms", d.as_millis()));
        }
        line.push_str(&format!(" total={}ms", total.as_millis()));
        eprintln!("{line}");
    }
}

/// `ERBCC_TIMING` 是否开启（同一进程内可能被问多次，直接读环境变量即可，代价可忽略）。
fn enabled() -> bool {
    std::env::var("ERBCC_TIMING")
        .map(|v| !v.is_empty() && v != "0")
        .unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 关闭态：不记任何相位、`report` 不 panic（这条保证「插桩可以留在主干」）。
    #[test]
    fn off_timer_records_nothing() {
        let mut t = Timing::off("probe");
        t.lap("a");
        t.lap("b");
        assert!(t.marks.is_empty());
        assert!(!t.is_on());
        t.report();
    }
}
