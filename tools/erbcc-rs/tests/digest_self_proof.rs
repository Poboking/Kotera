//! 钉表自证辅助（`digest_parity` / `manifest_parity` 共用）。
//!
//! 只让失败信息可读、可自证：**不放宽任何断言**。比对分两步：
//! 1. 先比 `compiler-sources` 计数 —— 不等 = 源数漂移（增删/改名 `.kt`）；
//! 2. 计数相等再比 `compiler-digest` —— 不等 = 编译器源码内容漂移。
//!
//! 每条失败信息都并排打印：钉表登记的 digest/源数、当前树重算的 digest/源数、
//! 源树根三元组、基准清单路径，以及重生成处置指引。

use std::path::Path;

use erbcc_rs::digest::compiler_digest;
use erbcc_rs::types::{find_repo_root, current_dir, COMPILER_SOURCE_ROOTS};

/// 钉表登记的编译器指纹（从基准 `manifest.txt` 的两行读出）。
pub struct PinnedDigest {
    pub digest: String,
    pub sources: usize,
}

fn roots_display() -> String {
    COMPILER_SOURCE_ROOTS.join(" | ")
}

fn context_block(
    label: &str,
    pinned: &PinnedDigest,
    got_digest: &str,
    got_sources: usize,
    manifest: &Path,
    verdict: &str,
) -> String {
    format!(
        "{label}：{verdict}。\n\
         钉表登记   : digest {pinned_digest}\n\
         钉表登记   : sources {pinned_sources}\n\
         当前树重算 : digest {got_digest}\n\
         当前树重算 : sources {got_sources}\n\
         源树根     : {roots}\n\
         基准清单   : {manifest}\n\
         处置       : 源树变更后必须重跑 regen（口径见 tests/data/rust-manifest/README.md）",
        pinned_digest = pinned.digest,
        pinned_sources = pinned.sources,
        roots = roots_display(),
        manifest = manifest.display(),
    )
}

/// 比对当前树重算指纹与钉表；任一步不符即 panic，信息带全量对照。
pub fn assert_compiler_digest_matches(pinned: &PinnedDigest, manifest: &Path, label: &str) {
    let repo = find_repo_root(&current_dir())
        .unwrap_or_else(|| panic!("{label}：找不到仓库根（MARKER_REL 应从 cwd 上溯可见）"));
    let got = compiler_digest(&repo)
        .unwrap_or_else(|e| panic!("{label}：Rust compiler_digest 失败：{e:?}"));

    // 第 1 步：源数。计数不等单独成类，避免被内容哈希淹没。
    if got.file_count != pinned.sources {
        panic!(
            "{}",
            context_block(
                label,
                pinned,
                &got.digest,
                got.file_count,
                manifest,
                "compiler-sources 计数不等（源数漂移：增删/改名 .kt）"
            )
        );
    }

    // 第 2 步：内容。源数相同但哈希不同 = 编译器源码内容漂移。
    if got.digest != pinned.digest {
        panic!(
            "{}",
            context_block(
                label,
                pinned,
                &got.digest,
                got.file_count,
                manifest,
                "compiler-digest 内容不等（源数相同，编译器内容漂移）"
            )
        );
    }
}
