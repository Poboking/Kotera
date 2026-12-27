#Requires -Version 7.0
<#
.SYNOPSIS
  RUST6 R-7「四道闸」一键回归（一条命令跑完并落盘读数）。

.DESCRIPTION
  依次跑：
    [0] cargo build --release --bins                      （闸的前置产物）
    [1] 语义表导出闸   —— Kotlin erbcc dump-{builtins,opcodes,fold,funcodes} 重新导出到
                          临时目录，与 tools/erbcc-rs/tests/data/ 的入库快照逐字节比 sha；
                          随后跑 cargo test --test table_fixtures --test fold_oracle。
                          **只读校验**：本脚本从不写 tests/data（导出落临时目录）。
    [2] 词法对拍闸     —— Kotlin dump-tokens 与 Rust token-dump 各导一份 TSV，比 sha/行数。
                          dump-tokens 两侧都不吃 --game-root（Kotlin Main.kt:77 的用法只有
                          <语料根>/--limit/--out），所以比的是「出厂 lexer 配置」下的前端等价性
                          （实测 allow_full_space=true），与编译口径 allow_full_space=false 不同：
                          这条闸证两腿对同一输入产出同一份 TSV，不证 lexer 配置选得对。
    [3] 容器重写闸     —— rewrite 读基线产物 → 模型 → 重写，要求 9/9 段逐字节相同（目录模式含侧车）。
    [4] 族级对拍闸     —— family-cmp 全量（默认经带信号量的 fc.ps1 包装，避免多 lane 叠跑打爆内存）。

  读数摘要打印到 stdout，同时落 $ReportDir/rust6-gates-<Lane>.md 与各闸原始日志。

  缺省路径按公共占位根填，其他机器用参数/环境变量覆盖；语料根与基线都只读。

  判据说明：
    - [1] 只判「重导出 == 入库快照」（sha 逐字节），漂移算 FAIL-DRIFT 并留 csv，**不改夹具**；
    - [2] 只判两腿 sha 相等；TSV 的绝对条数随语料代际变化（2026-12-02 在 261116 staging
      口径实测 4517 文件 / 3,511,384 逻辑行 / 11,990,397 token / 38,240 处行级错误 /
      15,544,540 行 / 565,407,550 B；AGENTS 里 4,370 文件那组是 261111 换代前的读数，
      两者不可直接比，别拿它当红绿判据）；
    - [3] 判 exit 0 + 「整份逐字节相同」+ 侧车两条（stmt.idx 配对/CRC/重建、meta 引号串）；
    - [4] 判 exit 0 且硬差异为 0；软差异与缺口台账只记录不判红。

.EXAMPLE
  pwsh -File devtools/rust6_gates.ps1 -Lane l10-gates
.EXAMPLE
  pwsh -File devtools/rust6_gates.ps1 -Lane probe -SkipToken -SkipFamily
#>
[CmdletBinding()]
param(
    # 含语料补丁的 staging 副本（family-cmp 的 --game-root 也指它；ERB 子目录是语料根）
    [string]$Corpus = '/nonexistent/work-root/kotera-android/tools/erbcc/build/corpus-staging/42ae9e79a9b1340e',
    # 基线产物：目录（含 program.erbc + 侧车）或直接 program.erbc
    [string]$Baseline = '/nonexistent/work-root/erbc-baseline/erbc.v1',
    [string]$ReportDir = '/nonexistent/work-root/_reports',
    [string]$Lane = 'rust6',
    # family-cmp 信号量包装（组长 2026-12-02 广播：禁止多 lane 直接叠跑全量 family-cmp）
    [string]$FamilyWrapper = '/nonexistent/work-root/_reports/fc.ps1',
    [switch]$DirectFamily,
    [switch]$SkipTables,
    [switch]$SkipToken,
    [switch]$SkipRewrite,
    [switch]$SkipFamily,
    [switch]$KeepDumps,
    # 单闸墙钟上限（分钟）；超时记 FAIL-TIMEOUT 并继续下一闸
    [int]$GateTimeoutMin = 60
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

# 本机控制台代码页可能是 936：Rust/Java 腿的 stdout 都是 UTF-8，被按 GBK 解码后落进
# Tee-Object 的日志就是乱码，随后 `Get-Content -Raw` 里的中文正则（'整份逐字节相同' 等）
# 全部失配 ⇒ 闸 3 在「实际全绿」时报假红（2026-12-04 实踩）。三条一起钉死 UTF-8。
$OutputEncoding = [System.Text.Encoding]::UTF8
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
[Console]::InputEncoding = [System.Text.Encoding]::UTF8

$RepoRoot = Split-Path -Parent $PSScriptRoot          # <repo>/kotera-android
$Crate    = Join-Path $RepoRoot 'tools/erbcc-rs'
$Fixtures = Join-Path $Crate 'tests/data'
$Stamp    = Get-Date -Format 'yyyyMMdd_HHmmss'
$WorkDir  = Join-Path $ReportDir "rust6-gates-$Lane/$Stamp"
$ReportMd = Join-Path $ReportDir "rust6-gates-$Lane.md"
$ReportLog= Join-Path $ReportDir "rust6-gates-$Lane.log"
New-Item -ItemType Directory -Force $WorkDir | Out-Null

# ---------------------------------------------------------------- 小工具
$script:Results = [System.Collections.Generic.List[object]]::new()

function Write-Both([string]$line) {
    Write-Host $line
    Add-Content -LiteralPath $ReportLog -Value $line -Encoding utf8
}

function Add-Result([string]$id, [string]$name, [string]$status, [double]$secs, [string]$detail) {
    $row = [pscustomobject]@{ Id = $id; Gate = $name; Status = $status
                              Seconds = [math]::Round($secs, 1); Detail = $detail }
    $script:Results.Add($row)
    Write-Both ("[{0}] {1} : {2}  {3:N1}s  {4}" -f $id, $name, $status, $secs, $detail)
}

function Get-EnvOr([string]$name, [string]$fallback) {
    $v = [Environment]::GetEnvironmentVariable($name)
    if ([string]::IsNullOrWhiteSpace($v)) { return $fallback }
    return $v
}

# GRADLE_USER_HOME 候选序：先共享根 `.tooling` 的 mine 档（依赖齐全、可离线），
# 再退 `$KOTERA_GRADLE_USER_HOME`。后者在并行 lane 争用时 `caches/journal-1/journal-1.lock`
# 会「拒绝访问」直接把整个 build 打死（2026-12-04 实踩：闸 1/2 连坐假红）。
function Resolve-GradleUserHome {
    $root = Get-EnvOr 'KOTERA_ROOT' '/nonexistent/work-root/kotera-android'
    $cands = @(
        (Join-Path $root '.tooling/gradle-home-mine'),
        $env:KOTERA_GRADLE_USER_HOME,
        (Join-Path $root '.tooling/gradle-home')
    )
    foreach ($g in $cands) {
        if ($g -and (Test-Path (Join-Path $g 'caches'))) { return $g }
    }
    return $null
}

function Resolve-JavaHome {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin/java.exe'))) { return $env:JAVA_HOME }
    $root = Get-EnvOr 'KOTERA_ROOT' '/nonexistent/work-root/kotera-android'
    $cands = @(
        (Join-Path $root '.tooling/jdk-17.0.20.1+1'),
        (Join-Path $root '.tooling/jdk-17')
    )
    foreach ($c in $cands) {
        if ($c -and (Test-Path (Join-Path $c 'bin/java.exe'))) { return $c }
    }
    throw "找不到 JDK：设 JAVA_HOME，或在 <KOTERA_ROOT>/.tooling 下放 JDK"
}

function Invoke-Gradle([string[]]$gradleArgs, [string]$log) {
    $java = Resolve-JavaHome
    $oldJava = $env:JAVA_HOME
    $env:JAVA_HOME = $java
    if (-not $env:GRADLE_USER_HOME) {
        $g = Resolve-GradleUserHome
        if ($g) { $env:GRADLE_USER_HOME = $g }
    }
    Push-Location $RepoRoot
    try {
        & (Join-Path $RepoRoot 'gradlew.bat') @gradleArgs 2>&1 | Tee-Object -FilePath $log | Out-Null
        return $LASTEXITCODE
    } finally {
        Pop-Location
        $env:JAVA_HOME = $oldJava
    }
}

# Kotlin 腿入口：installDist 的 erbcc.bat；缺/旧则先构建（只在缺省路径，不碰源码）。
function Ensure-KotlinErbcc {
    $bat = Join-Path $RepoRoot 'tools/erbcc/build/install/erbcc/bin/erbcc.bat'
    $needBuild = -not (Test-Path $bat)
    if (-not $needBuild) {
        $batTime = (Get-Item $bat).LastWriteTimeUtc
        $srcDirs = @((Join-Path $RepoRoot 'core-vm/src/main/kotlin'),
                     (Join-Path $RepoRoot 'tools/erbcc/src/main/kotlin'))
        foreach ($d in $srcDirs) {
            if (-not (Test-Path $d)) { continue }
            $newest = Get-ChildItem $d -Recurse -File -Filter '*.kt' -ErrorAction SilentlyContinue |
                      Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
            if ($newest -and $newest.LastWriteTimeUtc -gt $batTime) { $needBuild = $true; break }
        }
    }
    if ($needBuild) {
        Write-Both "[prep] 构建 Kotlin 腿 :tools:erbcc:installDist（首次约 3-8 分钟）"
        $log = Join-Path $WorkDir 'gradle-installDist.log'
        $code = Invoke-Gradle @('--configure-on-demand', ':tools:erbcc:installDist') $log
        if ($code -ne 0) { throw "gradlew :tools:erbcc:installDist 退出码 $code（见 $log）" }
    }
    if (-not (Test-Path $bat)) { throw "Kotlin 腿缺失：$bat" }
    return $bat
}

function Get-Sha([string]$path) { (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant() }

# 大 TSV 的统计走 python（流式；PowerShell 逐行数 1400 万行会拖死闸）。
function Get-TsvStats([string]$path) {
    $py = Get-Command python -ErrorAction SilentlyContinue
    if (-not $py) { return $null }
    $code = @'
import sys, os, hashlib
p = sys.argv[1]
h = hashlib.sha256()
with open(p, 'rb') as f:
    for chunk in iter(lambda: f.read(1 << 20), b''):
        h.update(chunk)
files = logical = tokens = errors = lines = 0
with open(p, 'rb') as f:
    for ln in f:
        lines += 1
        if ln.startswith(b'file '):
            files += 1
            try:
                logical += int(ln.rsplit(b' ', 1)[1])
            except Exception:
                pass
        elif ln.startswith(b'T '):
            tokens += 1
        elif ln.startswith(b'E '):
            errors += 1
print("bytes=%d lines=%d files=%d logical=%d tokens=%d errors=%d sha=%s" % (os.path.getsize(p), lines, files, logical, tokens, errors, h.hexdigest()))
'@
    $tmp = Join-Path $WorkDir 'tsvstats.py'
    Set-Content -LiteralPath $tmp -Value $code -Encoding utf8
    $out = & python $tmp $path 2>&1
    if ($LASTEXITCODE -ne 0) { return $null }
    $dict = @{}
    foreach ($kv in (($out -join ' ') -split '\s+')) {
        $i = $kv.IndexOf('=')
        if ($i -gt 0) { $dict[$kv.Substring(0, $i)] = $kv.Substring($i + 1) }
    }
    return $dict
}

# Kotlin 腿（gradlew 与 installDist 的 erbcc.bat）都靠 JAVA_HOME 找 java；
# 本机 JAVA_HOME 常为空，erbcc.bat 里 "%JAVA_EXE%" 会退 9009（cmd 找不到程序）。统一在这里钉死。
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = Resolve-JavaHome }
$env:PATH = (Join-Path $env:JAVA_HOME 'bin') + ';' + $env:PATH
if (-not $env:GRADLE_USER_HOME) {
    $g = Resolve-GradleUserHome
    if ($g) { $env:GRADLE_USER_HOME = $g }
}

Write-Both "# RUST6 四道闸 · lane=$Lane · $Stamp"
Write-Both ("repo={0}" -f $RepoRoot)
Write-Both ("corpus={0}" -f $Corpus)
Write-Both ("baseline={0}" -f $Baseline)
Write-Both ("work={0}" -f $WorkDir)

# ---------------------------------------------------------------- 基线路径归一
if (Test-Path -LiteralPath $Baseline -PathType Container) {
    $BaselineDir = (Resolve-Path -LiteralPath $Baseline).Path
    $BaselineErbc = Join-Path $BaselineDir 'program.erbc'
} else {
    $BaselineErbc = (Resolve-Path -LiteralPath $Baseline).Path
    $BaselineDir = Split-Path -Parent $BaselineErbc
}
if (-not (Test-Path -LiteralPath $BaselineErbc)) { throw "基线 program.erbc 不存在：$BaselineErbc" }
$CorpusErb = Join-Path $Corpus 'ERB'
if (-not (Test-Path -LiteralPath $CorpusErb)) { throw "语料 ERB 子目录不存在：$CorpusErb" }

# ---------------------------------------------------------------- [0] cargo build
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$buildLog = Join-Path $WorkDir 'cargo-build.log'
# 产物被占用很常见：别的 lane 正在跑 family-cmp / token-dump 会锁住 target/release/*.exe，
# cargo 报 "failed to remove file ... 拒绝访问 (os error 5)"。重试 3 次，仍失败才算真红。
$buildCode = 1
for ($attempt = 1; $attempt -le 3; $attempt++) {
    Push-Location $Crate
    try {
        & cargo build --release --bins 2>&1 | Tee-Object -FilePath $buildLog | Out-Null
        $buildCode = $LASTEXITCODE
    } finally { Pop-Location }
    if ($buildCode -eq 0) { break }
    $tailText = if (Test-Path -LiteralPath $buildLog) { Get-Content -LiteralPath $buildLog -Raw } else { '' }
    if ($attempt -lt 3 -and $tailText -match 'failed to remove file|os error 5|拒绝访问') {
        Write-Both "[0] 构建产物被占用（多半是别的 lane 的 family-cmp/token-dump 在跑）：第 $attempt/3 次重试，等 15s"
        Start-Sleep -Seconds 15
        continue
    }
    break
}
$sw.Stop()
if ($buildCode -ne 0) {
    Add-Result '0' 'cargo build --release --bins' 'FAIL' $sw.Elapsed.TotalSeconds "exit=$buildCode（见 $buildLog）"
    Write-Both "构建失败，后续闸跳过。"
    exit 1
}
Add-Result '0' 'cargo build --release --bins' 'PASS' $sw.Elapsed.TotalSeconds 'release 全 bin'

$FamilyExe = Join-Path $Crate 'target/release/family-cmp.exe'
$RewriteExe = Join-Path $Crate 'target/release/rewrite.exe'
$TokenExe = Join-Path $Crate 'target/release/token-dump.exe'

# ---------------------------------------------------------------- [1] 语义表导出闸
if (-not $SkipTables) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    try {
        $bat = Ensure-KotlinErbcc
        $tables = @(
            @{ cmd = 'dump-builtins'; file = 'builtins.tsv' },
            @{ cmd = 'dump-opcodes';  file = 'opcodes.tsv'  },
            @{ cmd = 'dump-fold';     file = 'fold.tsv'     },
            @{ cmd = 'dump-funcodes'; file = 'funcodes.tsv' }
        )
        $rows = @()
        $allSame = $true
        foreach ($t in $tables) {
            $dst = Join-Path $WorkDir $t.file
            $log = Join-Path $WorkDir ("dump-" + $t.cmd + ".log")
            & $bat $t.cmd '--out' $dst 2>&1 | Tee-Object -FilePath $log | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "$($t.cmd) 退出码 $LASTEXITCODE（见 $log）" }
            $fix = Join-Path $Fixtures $t.file
            $want = Get-Sha $fix
            $got = Get-Sha $dst
            $same = $want -eq $got
            if (-not $same) { $allSame = $false }
            $rows += [pscustomobject]@{ Table = $t.file; Same = $same; Sha = $got; Want = $want
                                        Bytes = (Get-Item $dst).Length; Fixture = $fix }
            Write-Both ("  表 {0}: {1}  sha={2}  fixture={3}  bytes={4}" -f
                $t.file, $(if ($same) { '一致' } else { '**漂移**' }), $got, $want, (Get-Item $dst).Length)
        }
        # cargo test（只点名两道夹具闸）
        $testLog = Join-Path $WorkDir 'cargo-test-tables.log'
        Push-Location $Crate
        try {
            & cargo test --release --test table_fixtures --test fold_oracle 2>&1 |
                Tee-Object -FilePath $testLog | Out-Null
            $testCode = $LASTEXITCODE
        } finally { Pop-Location }
        $passed = 0; $failedTests = 0
        foreach ($line in (Get-Content -LiteralPath $testLog)) {
            if ($line -match 'test result: \w+\. (\d+) passed; (\d+) failed') {
                $passed += [int]$matches[1]; $failedTests += [int]$matches[2]
            }
        }
        if ($testCode -ne 0 -or $failedTests -gt 0) {
            throw "夹具测试红：passed=$passed failed=$failedTests（见 $testLog）"
        }
        $sw.Stop()
        $rows | Export-Csv -LiteralPath (Join-Path $WorkDir 'tables-diff.csv') -Encoding utf8
        if (-not $allSame) {
            $detail = "导出与入库快照不一致（见 tables-diff.csv；**不擅自改夹具**，交组长裁）；夹具测试 $passed/0"
            Add-Result '1' '语义表导出闸' 'FAIL-DRIFT' $sw.Elapsed.TotalSeconds $detail
        } else {
            $detail = "4 表逐字节一致（builtins/opcodes/fold/funcodes）；table_fixtures+fold_oracle $passed passed / 0 failed"
            Add-Result '1' '语义表导出闸' 'PASS' $sw.Elapsed.TotalSeconds $detail
        }
    } catch {
        $sw.Stop()
        Add-Result '1' '语义表导出闸' 'FAIL' $sw.Elapsed.TotalSeconds $_.Exception.Message
    }
} else { Write-Both "[1] 语义表导出闸: SKIP" }

# ---------------------------------------------------------------- [2] 词法对拍闸
if (-not $SkipToken) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    try {
        $bat = Ensure-KotlinErbcc
        $kt = Join-Path $WorkDir 'tokens-kotlin.tsv'
        $rs = Join-Path $WorkDir 'tokens-rust.tsv'
        $ktLog = Join-Path $WorkDir 'dump-tokens-kotlin.log'
        $rsLog = Join-Path $WorkDir 'dump-tokens-rust.log'
        # Kotlin 侧整份 TSV 在 StringBuilder 里攒（500MB 文本 ≈ 1-2GB 堆），显式给大堆
        $oldOpts = $env:JAVA_OPTS
        $env:JAVA_OPTS = '-Xmx8g'
        try {
            & $bat 'dump-tokens' $CorpusErb '--out' $kt 2>&1 | Tee-Object -FilePath $ktLog | Out-Null
            $ktCode = $LASTEXITCODE
        } finally { $env:JAVA_OPTS = $oldOpts }
        if ($ktCode -ne 0) { throw "Kotlin dump-tokens 退出码 $ktCode（见 $ktLog）" }
        & $TokenExe $CorpusErb '--out' $rs 2>&1 | Tee-Object -FilePath $rsLog | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Rust token-dump 退出码 $LASTEXITCODE（见 $rsLog）" }

        $ktSha = Get-Sha $kt; $rsSha = Get-Sha $rs
        $ktStats = Get-TsvStats $kt; $rsStats = Get-TsvStats $rs
        $same = $ktSha -eq $rsSha
        $parts = @()
        if ($ktStats) {
            $parts += ("Kotlin: {0} 文件 / {1} 逻辑行 / {2} token / {3} 错误 / {4} 行 / {5} B" -f
                $ktStats.files, $ktStats.logical, $ktStats.tokens, $ktStats.errors, $ktStats.lines, $ktStats.bytes)
            $parts += ("Rust  : {0} 文件 / {1} 逻辑行 / {2} token / {3} 错误 / {4} 行 / {5} B" -f
                $rsStats.files, $rsStats.logical, $rsStats.tokens, $rsStats.errors, $rsStats.lines, $rsStats.bytes)
        } else {
            $parts += ("Kotlin: {0} B sha={1}" -f (Get-Item $kt).Length, $ktSha)
            $parts += ("Rust  : {0} B sha={1}" -f (Get-Item $rs).Length, $rsSha)
        }
        $parts += ("sha 相等={0}（{1}）" -f $same, $ktSha)
        foreach ($p in $parts) { Write-Both "  $p" }
        $sw.Stop()
        $detail = ($parts -join '；')
        if ($same) {
            Add-Result '2' '词法对拍闸' 'PASS' $sw.Elapsed.TotalSeconds $detail
        } else {
            Add-Result '2' '词法对拍闸' 'FAIL-DIFF' $sw.Elapsed.TotalSeconds $detail
        }
        if ($same -and -not $KeepDumps) { Remove-Item -LiteralPath $kt, $rs -Force -ErrorAction SilentlyContinue }
    } catch {
        $sw.Stop()
        Add-Result '2' '词法对拍闸' 'FAIL' $sw.Elapsed.TotalSeconds $_.Exception.Message
    }
} else { Write-Both "[2] 词法对拍闸: SKIP" }

# ---------------------------------------------------------------- [3] 容器重写闸
if (-not $SkipRewrite) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    try {
        $log = Join-Path $WorkDir 'rewrite.log'
        Push-Location $Crate
        try {
            & $RewriteExe $BaselineDir 2>&1 | Tee-Object -FilePath $log | Out-Null
            $code = $LASTEXITCODE
        } finally { Pop-Location }
        $text = Get-Content -LiteralPath $log -Raw
        $total = $text -match '整份逐字节相同'
        $idxOk = $text -match '配对=条数一致 CRC=一致 重建=相同'
        $metaOk = $text -match '重建引号串 \d+ 条；重建=相同'
        $detail = "整份逐字节相同=$total；stmt.idx=$idxOk；meta=$metaOk"
        $sw.Stop()
        if ($code -eq 0 -and $total -and $idxOk -and $metaOk) {
            Add-Result '3' '容器重写闸' 'PASS' $sw.Elapsed.TotalSeconds $detail
        } else {
            Add-Result '3' '容器重写闸' 'FAIL' $sw.Elapsed.TotalSeconds "exit=$code；$detail（见 $log）"
        }
    } catch {
        $sw.Stop()
        Add-Result '3' '容器重写闸' 'FAIL' $sw.Elapsed.TotalSeconds $_.Exception.Message
    }
} else { Write-Both "[3] 容器重写闸: SKIP" }

# ---------------------------------------------------------------- [4] 族级对拍闸
if (-not $SkipFamily) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $famLog = Join-Path $ReportDir "fc-$Lane.log"
    try {
        Push-Location $Crate
        try {
            if (-not $DirectFamily -and (Test-Path -LiteralPath $FamilyWrapper)) {
                Write-Both "  经信号量包装 $FamilyWrapper（可能排队 5-15 分钟）"
                & pwsh -NoProfile -File $FamilyWrapper -Lane $Lane 2>&1 |
                    Tee-Object -FilePath (Join-Path $WorkDir 'family-cmp-console.log') | Out-Null
                $code = $LASTEXITCODE
            } else {
                Write-Both "  直跑 family-cmp（**无信号量**；多 lane 并发会打爆内存）"
                & $FamilyExe $CorpusErb '--baseline' $BaselineErbc '--game-root' $Corpus 2>&1 |
                    Tee-Object -FilePath $famLog | Out-Null
                $code = $LASTEXITCODE
            }
        } finally { Pop-Location }
        $text = if (Test-Path -LiteralPath $famLog) { Get-Content -LiteralPath $famLog -Raw } else { '' }
        $hard = [regex]::Match($text, '硬差异 (\d+) 条')
        $soft = [regex]::Match($text, '软差异 (\d+) 条')
        $gap  = [regex]::Match($text, '合计 (\d+)/(\d+)')
        $face = [regex]::Match($text, '语句面 (\d+)/(\d+)')
        $funcs= [regex]::Match($text, '函数 (\d+) 个（可覆盖 (\d+)')
        $miss = [regex]::Match($text, '缺失 (\d+)')
        $h = if ($hard.Success) { $hard.Groups[1].Value } else { '?' }
        $s = if ($soft.Success) { $soft.Groups[1].Value } else { '?' }
        $g = if ($gap.Success) { "$($gap.Groups[1].Value)/$($gap.Groups[2].Value)" } else { '?' }
        $f = if ($face.Success) { "$($face.Groups[1].Value)/$($face.Groups[2].Value)" } else { '?' }
        $fn = if ($funcs.Success) { "$($funcs.Groups[1].Value)（可覆盖 $($funcs.Groups[2].Value)）" } else { '?' }
        $mm = if ($miss.Success) { $miss.Groups[1].Value } else { '?' }
        $detail = "硬差异 $h / 软差异 $s / 缺口 $g / 语句面 $f / 函数 $fn / 缺失 $mm"
        $sw.Stop()
        if ($code -eq 0 -and $h -eq '0') {
            Add-Result '4' '族级对拍闸' 'PASS' $sw.Elapsed.TotalSeconds $detail
        } else {
            Add-Result '4' '族级对拍闸' 'FAIL' $sw.Elapsed.TotalSeconds "$detail（exit=$code，见 $famLog）"
        }
    } catch {
        $sw.Stop()
        Add-Result '4' '族级对拍闸' 'FAIL' $sw.Elapsed.TotalSeconds $_.Exception.Message
    }
} else { Write-Both "[4] 族级对拍闸: SKIP" }

# ---------------------------------------------------------------- 汇总
$failed = @($script:Results | Where-Object { $_.Status -ne 'PASS' })
Write-Both ""
Write-Both "================ RUST6 GATES 读数摘要 ================"
$md = [System.Text.StringBuilder]::new()
[void]$md.AppendLine("# RUST6 四道闸读数（lane=$Lane，$Stamp）")
[void]$md.AppendLine('')
[void]$md.AppendLine('| # | 闸 | 状态 | 耗时 | 读数 |')
[void]$md.AppendLine('|---|---|---|---|---|')
foreach ($r in $script:Results) {
    Write-Both ("  {0,-2} {1,-26} {2,-12} {3,8:N1}s  {4}" -f $r.Id, $r.Gate, $r.Status, $r.Seconds, $r.Detail)
    [void]$md.AppendLine(("| {0} | {1} | {2} | {3:N1}s | {4} |" -f $r.Id, $r.Gate, $r.Status, $r.Seconds, ($r.Detail -replace '\|', '/')))
}
[void]$md.AppendLine('')
[void]$md.AppendLine("语料：" + $Corpus)
[void]$md.AppendLine("基线：" + $BaselineErbc)
[void]$md.AppendLine("工作目录：" + $WorkDir)
[void]$md.AppendLine('')
$verdict = if ($failed.Count -eq 0) { 'PASS（全部闸绿）' } else { "FAIL（$($failed.Count) 道闸非绿）" }
Write-Both ("结论：{0}" -f $verdict)
[void]$md.AppendLine("**结论：$verdict**")
Set-Content -LiteralPath $ReportMd -Value $md.ToString() -Encoding utf8
Write-Both ("报告：{0}" -f $ReportMd)
Write-Both ("日志：{0}" -f $ReportLog)

if ($failed.Count -gt 0) { exit 1 } else { exit 0 }
