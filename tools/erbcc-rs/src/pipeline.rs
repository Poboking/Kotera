//! PERF-08 前端并行调度（PLAN §8.7）：`parse+lower` 按文件的固定线程池并行 + 主线程
//! 按 relpath 装载序合并。
//!
//! 高内聚纪律：**开线程只允许发生在本模块**，`cmd_*` 壳层与 `family.rs` 都不许自己
//! `thread::spawn`；`family.rs` 只提供「单文件解析」这一纯函数，调度与合并全部归这里。
//!
//! 设计约束（= PERF-PARALLEL-AUDIT 三条死结论的落实面）：
//!
//! 1. **宏表装载与 setup 前置保持串行**：宏表装载序敏感（审计 §3 死结论）、`form_brace::init`
//!    等进程级 OnceLock 前置都留在串行相位；本模块只并行 prescan 与 parse+lower 两个
//!    「每文件独立」相位（合计占 collect 98%+）。
//! 2. **relpath 序是语义序**（审计 §2-④ 死结论）：合并阶段在主线程**单线程按文件
//!    装载序**回放 —— worker 只产出局部结果（含 prescan 局部表），先到者胜/长者胜的
//!    跨文件裁决由调用方在合并期按序重放；合并前不碰任何共享可变状态（审计 §2-⑤）。
//! 3. **`--jobs 1` 走老代码路径**：`family.rs` 的串行循环原样保留，本模块只在
//!    `jobs > 1` 时被调用（最硬判据：逐字节等价的回退开关）。
//!
//! 线程池形态：`std::thread::scope` 固定 `jobs` 个线程、原子计数器动态分发文件
//! （负载均衡只影响执行位置，合并按装载序回放保证确定性），零新增 crate。
//! worker 起手回调（`worker_init`）用于安装线程局部签名表
//! （`form_call::install_shared`，同源 `Arc`）；守卫活过整个 worker 生命周期。
use std::thread;

/// 默认并行度：`min(可用核数, 16)`。
///
/// PLAN §8.7 口径「min(物理核, 8)」：std 无物理核数 API 且禁新增 crate，用
/// [`std::thread::available_parallelism`]（逻辑核）后截断 —— 本机 88 逻辑核时落 16，
/// 达成「默认别拉满防 gradle 并发互踩」的意图。`1` = 完全串行。
pub fn default_jobs() -> usize {
    thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(1)
        // PERF-12/13（2026-12-07 第 4 轮）：上限 **8 → 16**。
        //
        // 第 2 轮把上限从 16 降回 8 的判据（103.3 s vs 100.6 s）是在**系统堆**下得的：
        // 那时全量 100 s 里有 60 s 花在分配上，线程越多越互相踩，测不出核数收益。
        // 换 mimalloc 后同一判据作废，重测三段吃核的相位（全量语料、同一份产物）：
        //
        // | jobs | collect-total | probe-parallel | emit-parallel | 三相加总 |
        // | 8    | 3,817 / 3,467 | 852 / 865      | 1,359 / 1,641 | 6.0 s    |
        // | 16   | 2,971 / 3,013 | 452 / 460      | 738 / 993     | 4.2 s    |
        // | 32   | 2,898 / 2,934 | 342 / 342      | 664 / 803     | 3.9 s    |
        //
        // 32 只比 16 再快 0.3 s，却把「122,289 套 per-unit 中间结构同时驻留」的峰值内存
        // 再抬一档，故取 16。
        .min(16)
}

/// 按文件并行跑 `work`，主线程按装载序（`items` 的下标序）合并、语义与串行逐字节一致。
///
/// - `jobs <= 1` 或单文件：**不进 scope**，主线程直跑（调用方串行路径仍走自己的老循环，
///   这里只兜底层调用）；`worker_init` 在该分支**不会被调用**（主线程的线程局部状态
///   由调用方在进入前装好，与现状一致）。
/// - `jobs > 1`：scope 内固定 `jobs` 个 worker（原子计数器动态分发）；每个 worker 起手
///   调一次 `worker_init(worker_idx)`（返回的守卫活到该 worker 收工）。
/// - 错误合并语义 = 串行版：**装载序下第一个 `Err` 胜出**（与「逐文件处理、遇错即返」
///   同一结果；worker 内部照常跑完，错误在合并期按序裁决）。
/// - worker panic 视为语料级失败（返回 `Err`），不让 panic 跨 `scope` 边界逃逸。
///
/// `T`（输入）与 `work`/`worker_init` 闭包只共享 `&`（`Sync`）；`G`（worker 守卫）与
/// `R`（单文件产物）在线程间移动（`Send`）。借用数据不得逃出本函数 —— `R` 必须 owned
/// （`family.rs` 的 `Vec<Unit>` 即 owned 产物，audit ②③ 已证其只依赖本文件 + 只读表）。
pub fn map_preserving_order<T, R, G, W, F>(
    items: &[T],
    jobs: usize,
    worker_init: W,
    work: F,
) -> Result<Vec<R>, String>
where
    T: Sync,
    R: Send,
    G: Send,
    W: Fn(usize) -> G + Sync,
    F: Fn(usize, &T) -> Result<R, String> + Sync,
{
    if jobs <= 1 || items.len() < 2 {
        let mut out = Vec::with_capacity(items.len());
        for (i, item) in items.iter().enumerate() {
            out.push(work(i, item)?);
        }
        return Ok(out);
    }
    let jobs = jobs.min(items.len());
    // 动态负载均衡：原子计数器分发文件下标（worker 领到谁算谁）——语料文件大小长尾
    // 分布，静态条带会让大文件所在的 worker 拖尾；分发只影响**执行**位置，产物按
    // 下标回槽合并，与执行顺序无关，确定性不受影响。
    // （声明在 scope 外：worker 借 `&next` 属 'env 外部借用，正是 thread::scope 的用途。）
    let next = std::sync::atomic::AtomicUsize::new(0);
    thread::scope(|s| {
        let mut handles = Vec::with_capacity(jobs);
        for t in 0..jobs {
            // 按引用捕获（`&Sync` 即 `Send`）：W/F/Sync 闭包不在线程间移动，只共享。
            let init = &worker_init;
            let work_fn = &work;
            let next_ref = &next;
            handles.push(s.spawn(move || {
                // worker 起手：装本线程的线程局部签名表（同源 Arc），守卫活到收工。
                let _guard = init(t);
                let mut local = Vec::new();
                loop {
                    let i = next_ref.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                    if i >= items.len() {
                        break;
                    }
                    local.push((i, work_fn(i, &items[i])));
                }
                local
            }));
        }
        // 合并：主线程单线程按**装载序**回放（审计 §2-④/⑤ 死结论）。
        let mut slots: Vec<Option<Result<R, String>>> = (0..items.len()).map(|_| None).collect();
        for h in handles {
            let local = h
                .join()
                .map_err(|_| "并行 worker 异常退出（panic）".to_string())?;
            for (i, r) in local {
                slots[i] = Some(r);
            }
        }
        let mut out = Vec::with_capacity(items.len());
        for slot in slots {
            match slot {
                Some(Ok(units)) => out.push(units),
                Some(Err(e)) => return Err(e),
                None => return Err("并行合并缺槽（内部不变量破坏）".to_string()),
            }
        }
        Ok(out)
    })
}
