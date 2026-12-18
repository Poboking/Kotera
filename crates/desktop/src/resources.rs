//! 桌面端资源根定位（纯 std，零依赖、零平台分支外溢）。
//!
//! 桌面包有三种落地形态：绿色免安装目录（exe 与 `game/`、`fonts/` 同级）、
//! 安装器铺开的目录（exe 在 `bin/`、资源在上一级）、以及开发时直接 `cargo run`
//! （资源根在仓里的某个上溯目录）。三种形态共用同一套判据：**目录里有
//! `package.report` / `game/` / `fonts/` 任一标记，它就是资源根**。
//!
//! 边界：本模块只回答「根在哪」与「某个相对路径解析出来是不是真的存在」，
//! 不读包信息、不建目录、不决定缺资源时怎么办——那些归调用方（桌面壳 / 启动器）。

use std::path::{Path, PathBuf};

/// 资源根命中的三种标记。任一在目录内成立即认为该目录是资源根。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Marker {
    /// `package.report`：出包脚本写进资源根的包信息（存在即可，不要求是文件）。
    PackageReport,
    /// `game/`：语料根（内含 `program.erbc` 等），**必须是目录**。
    GameDir,
    /// `fonts/`：随包字体目录，**必须是目录**。
    FontsDir,
}

impl Marker {
    /// 判定顺序即命中顺序（`detect` 按此返回第一个命中的标记）。
    pub const ALL: [Marker; 3] = [Marker::PackageReport, Marker::GameDir, Marker::FontsDir];

    /// 该标记在资源根里的名字。
    pub fn name(self) -> &'static str {
        match self {
            Marker::PackageReport => "package.report",
            Marker::GameDir => "game",
            Marker::FontsDir => "fonts",
        }
    }

    /// 目录内该标记是否成立（`game` / `fonts` 必须是目录；`package.report` 存在即可）。
    pub fn hit(self, dir: &Path) -> bool {
        let want_dir = !matches!(self, Marker::PackageReport);
        entry_matches(dir, self.name(), want_dir)
    }
}

/// 资源根。`root` 一旦建立就不再变（不改工作目录、不做相对路径重解析）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Resources {
    pub root: PathBuf,
}

impl Resources {
    /// 解析顺序：`explicit` > 环境变量 `ERATW_ROOT` > 可执行文件所在目录 > 可执行文件父目录
    /// > 当前工作目录及其上溯 3 级。第一个命中的候选即返回。
    ///
    /// `explicit` 是「调用方（启动器 / 玩家 / 出包参数）明确指定的根」，**给了就必须命中**：
    /// 指错时返回 `None` 而不是安静地退到 `ERATW_ROOT` 或 exe 目录——否则玩家把数据目录
    /// 选错时，游戏会拿着另一份资源照常起来，问题只在很久以后以「素材不对」的样子暴露。
    pub fn discover(explicit: Option<&Path>) -> Option<Self> {
        if let Some(p) = explicit {
            return Self::at(p);
        }
        let mut seen: Vec<String> = Vec::new();
        for cand in Self::candidates() {
            let key = fold_key(&cand);
            if seen.contains(&key) {
                continue;
            }
            seen.push(key);
            if let Some(found) = Self::at(&cand) {
                return Some(found);
            }
        }
        None
    }

    /// 隐式候选序列（显式路径之外的全部）。按优先级排列，含 cwd 上溯 3 级。
    fn candidates() -> Vec<PathBuf> {
        let mut out: Vec<PathBuf> = Vec::with_capacity(8);
        if let Some(env) = std::env::var_os("ERATW_ROOT") {
            if !env.is_empty() {
                out.push(PathBuf::from(env));
            }
        }
        if let Ok(exe) = std::env::current_exe() {
            if let Some(dir) = exe.parent() {
                out.push(dir.to_path_buf());
                if let Some(up) = dir.parent() {
                    out.push(up.to_path_buf());
                }
            }
        }
        if let Ok(cwd) = std::env::current_dir() {
            let mut cur = Some(cwd);
            let mut up = 0;
            while let Some(dir) = cur {
                out.push(dir.clone());
                if up == 3 {
                    break;
                }
                up += 1;
                cur = dir.parent().map(|p| p.to_path_buf());
            }
        }
        out
    }

    /// 把 `root` 当成资源根试一次：必须是目录且至少命中一个标记。
    pub fn at(root: impl AsRef<Path>) -> Option<Self> {
        let root = root.as_ref();
        if !root.is_dir() {
            return None;
        }
        Self::detect(root).map(|_| Self {
            root: root.to_path_buf(),
        })
    }

    /// 目录里第一个命中的标记；空目录 / 不存在返回 `None`。
    pub fn detect(dir: &Path) -> Option<Marker> {
        Marker::ALL.into_iter().find(|m| m.hit(dir))
    }

    /// 拼出 `root/rel`，**只有真的存在**才返回（不存在 = `None`，不返回「可能将来存在」的路径）。
    pub fn resolve(&self, rel: &str) -> Option<PathBuf> {
        let p = self.root.join(rel);
        p.exists().then_some(p)
    }

    /// 语料根：真正持有 `program.erbc` 的那个目录，优先 `root/game/`。
    /// 两者都没有 `program.erbc`（例如还没编译）时退回存在的 `root/game/`——它是约定名，
    /// 调用方自行判断里面是否可用。
    pub fn game_root(&self) -> Option<PathBuf> {
        let game = self.root.join("game");
        if entry_matches(&game, "program.erbc", false) {
            return Some(game);
        }
        if entry_matches(&self.root, "program.erbc", false) {
            return Some(self.root.clone());
        }
        game.is_dir().then_some(game)
    }

    /// 报告目录 `root/reports`。**不建目录**：调用方要写盘时自行 `create_dir_all`。
    pub fn report_dir(&self) -> PathBuf {
        self.root.join("reports")
    }
}

/// 大小写：Windows / macOS 的文件系统缺省不区分大小写，Linux 区分。
const CASE_INSENSITIVE_FS: bool = cfg!(any(windows, target_os = "macos"));

/// `dir/name` 是否存在（`want_dir` 时还要求是目录）。大小写不敏感平台上先按字面找，
/// 找不到再扫一遍目录按名字折叠比较——外置盘（exFAT / NTFS 挂载策略不同）上字面比较
/// 未必等同于文件系统的比较规则，扫一遍是最省心的兜底。
fn entry_matches(dir: &Path, name: &str, want_dir: bool) -> bool {
    let direct = dir.join(name);
    if want_dir {
        if direct.is_dir() {
            return true;
        }
    } else if direct.exists() {
        return true;
    }
    if !CASE_INSENSITIVE_FS {
        return false;
    }
    let Ok(rd) = std::fs::read_dir(dir) else {
        return false;
    };
    for entry in rd.flatten() {
        let file_name = entry.file_name();
        let Some(text) = file_name.to_str() else {
            continue;
        };
        if !text.eq_ignore_ascii_case(name) {
            continue;
        }
        if want_dir {
            if entry.path().is_dir() {
                return true;
            }
        } else {
            return true;
        }
    }
    false
}

/// 候选去重键：大小写不敏感平台上折叠，避免同一目录被 stat 两遍。
fn fold_key(p: &Path) -> String {
    let s = p.to_string_lossy();
    if CASE_INSENSITIVE_FS {
        s.to_ascii_lowercase()
    } else {
        s.into_owned()
    }
}

#[cfg(test)]
pub(crate) mod testutil {
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicU32, Ordering};
    use std::sync::{Mutex, MutexGuard};
    use std::time::{SystemTime, UNIX_EPOCH};

    /// 进程内的环境变量闸：`std::env` 是进程级全局，Rust 测试缺省多线程并发，
    /// 两个用例同时动 `ERATW_*` 就会互相踩。凡读/写环境的用例一律先拿这把锁。
    static ENV_LOCK: Mutex<()> = Mutex::new(());

    pub fn env_lock() -> MutexGuard<'static, ()> {
        // 某个用例 panic 后锁会中毒，但环境变量本身仍可用，接着用即可。
        ENV_LOCK.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// 一次性临时目录（进程 id + 纳秒 + 序号，天然唯一），Drop 时递归删除。
    pub struct TempDir(PathBuf);

    impl TempDir {
        pub fn new(tag: &str) -> Self {
            static SEQ: AtomicU32 = AtomicU32::new(0);
            let seq = SEQ.fetch_add(1, Ordering::Relaxed);
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0);
            let dir = std::env::temp_dir().join(format!(
                "eratw-desktop-{tag}-{}-{nanos}-{seq}",
                std::process::id()
            ));
            std::fs::create_dir_all(&dir).expect("建临时目录");
            Self(dir)
        }

        pub fn dir(&self) -> &Path {
            &self.0
        }

        pub fn join(&self, rel: &str) -> PathBuf {
            self.0.join(rel)
        }

        /// 写一个文件（自动建父目录），返回绝对路径。
        pub fn write(&self, rel: &str, content: &str) -> PathBuf {
            let p = self.join(rel);
            if let Some(parent) = p.parent() {
                std::fs::create_dir_all(parent).expect("建临时子目录");
            }
            std::fs::write(&p, content).expect("写临时文件");
            p
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::testutil::{env_lock, TempDir};
    use super::*;

    #[test]
    fn detect_accepts_each_marker_and_rejects_files_for_dirs() {
        let empty = TempDir::new("res-empty");
        assert_eq!(Resources::detect(empty.dir()), None);

        let pkg = TempDir::new("res-pkg");
        pkg.write("package.report", "version=0.1.0\n");
        assert_eq!(Resources::detect(pkg.dir()), Some(Marker::PackageReport));

        let game = TempDir::new("res-game");
        std::fs::create_dir_all(game.join("game")).expect("建 game/");
        assert_eq!(Resources::detect(game.dir()), Some(Marker::GameDir));

        let fonts = TempDir::new("res-fonts");
        std::fs::create_dir_all(fonts.join("fonts")).expect("建 fonts/");
        assert_eq!(Resources::detect(fonts.dir()), Some(Marker::FontsDir));

        // 同名但是文件：game/ 要求目录，不算命中。
        let fake = TempDir::new("res-fake-game");
        fake.write("game", "not a dir");
        assert!(!Marker::GameDir.hit(fake.dir()));
        assert!(!Marker::FontsDir.hit(fake.dir()));
    }

    #[test]
    fn discover_prefers_explicit_then_env_and_never_falls_back_from_a_bad_explicit() {
        let _guard = env_lock();
        let explicit = TempDir::new("res-explicit");
        explicit.write("package.report", "x");
        let from_env = TempDir::new("res-env");
        std::fs::create_dir_all(from_env.join("game")).expect("建 game/");
        let bad = TempDir::new("res-bad");

        std::env::set_var("ERATW_ROOT", from_env.dir());
        let picked = Resources::discover(Some(explicit.dir())).expect("显式根应命中");
        assert_eq!(picked.root.as_path(), explicit.dir());

        let picked = Resources::discover(None).expect("环境变量根应命中");
        assert_eq!(picked.root.as_path(), from_env.dir());

        // 显式给了但指错：必须 None（不许静默改用 ERATW_ROOT）。
        assert!(Resources::discover(Some(bad.dir())).is_none());
        // 不是目录的显式路径同样 None。
        assert!(Resources::discover(Some(&explicit.join("package.report"))).is_none());

        std::env::remove_var("ERATW_ROOT");
    }

    #[test]
    fn resolve_requires_existence_and_reports_layout() {
        let root = TempDir::new("res-layout");
        std::fs::create_dir_all(root.join("game")).expect("建 game/");
        root.write("game/program.erbc", "erbc");
        root.write("fonts/saitamaar.ttf", "ttf");

        let res = Resources::at(root.dir()).expect("应命中资源根");
        let expected_font = root.join("fonts/saitamaar.ttf");
        let font = res.resolve("fonts/saitamaar.ttf").expect("字体应解析得到");
        assert_eq!(font, expected_font);
        assert!(res.resolve("fonts/nope.ttf").is_none());
        assert!(res.resolve("game").is_some());

        let expected_game = root.join("game");
        assert_eq!(res.game_root(), Some(expected_game));
        assert_eq!(res.report_dir(), root.join("reports"));
        // 报告目录只算不建：定位阶段不落盘。
        assert!(!res.report_dir().exists());
    }

    #[test]
    fn game_root_accepts_root_itself_and_bare_game_dir() {
        // 语料直接铺在根上（program.erbc 与标记同级）。
        let flat = TempDir::new("res-flat");
        flat.write("program.erbc", "erbc");
        flat.write("package.report", "x");
        let res = Resources::at(flat.dir()).expect("应命中资源根");
        assert_eq!(res.game_root(), Some(flat.dir().to_path_buf()));

        // 只有约定的 game/、还没有编译产物：退回该目录而不是 None。
        let bare = TempDir::new("res-bare");
        std::fs::create_dir_all(bare.join("game")).expect("建 game/");
        let res = Resources::at(bare.dir()).expect("应命中资源根");
        assert_eq!(res.game_root(), Some(bare.join("game")));

        // 两处都没有 game/：None。
        let none = TempDir::new("res-none");
        none.write("fonts/a.ttf", "ttf");
        let res = Resources::at(none.dir()).expect("字体标记足够命中");
        assert!(res.game_root().is_none());
    }
}
