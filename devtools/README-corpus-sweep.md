# erbcc 离线语料扫荡（encode 期崩溃）

`devtools/erbcc_corpus_sweep.py` 把一批第三方语料逐一真编，统计 **encode 期崩溃**
（`ErbcEncodeException`，抛点见 `core-vm/src/main/kotlin/com/kotera/port/core/code/ErbcWriter.kt`
与同目录 `FlatStatements.kt`；异常类定义在 `ErbcFormat.kt:385`）。

为什么单开一个脚本：这类失败是**落盘期**才炸的 —— 解析与逐函数编译可以全绿（0 失败、0 解析失败），
然后在写 `.erbc` 容器时当场拒写。定向单测只钉 eraTW 4.98x 一种语料，看不见第三方语料的
形状；只有把 `C:/game` 下的十几款挨个编一遍才会暴露。

## 前置：一份 erbcc 产物

脚本直接 `java -cp <dist>/lib/* com.kotera.port.erbcc.MainKt` 启动，**不调 gradle**。
产物来自：

    python /nonexistent/work-root/compat-series/tools/build_slot.py acquire <lane>   # 本仓多 lane 并发纪律
    ./gradlew --configure-on-demand :tools:erbcc:installDist
    python /nonexistent/work-root/compat-series/tools/build_slot.py release <lane>

落点 `tools/erbcc/build/install/erbcc`（脚本默认）。要做「修复前 vs 修复后」对比时，
把其中一份产物整目录拷走，再用 `--dist <拷贝>` 指定 —— 不要在对比中途重编同一目录。

## 用法

    # 只列会扫哪些语料（不编译、不启动 JVM）
    python devtools/erbcc_corpus_sweep.py --corpus-root C:/game --list

    # 自检：只跑 3 款小语料
    python devtools/erbcc_corpus_sweep.py --corpus-root C:/game \
        --out tools/erbcc/build/corpus-sweep --only eraSQC,eraMaouEx,eraAV

    # 全量（十几款，约 1 小时；建议后台跑）
    python devtools/erbcc_corpus_sweep.py --corpus-root C:/game \
        --out /nonexistent/work-root/compat-series/verify --report-name corpus-sweep

参数要点：`--only`（逗号分隔子串匹配）、`--timeout`（每款秒数，超时杀进程树）、
`--out` / `--report-name`、`--dist` / `--classpath`、`--java`、
`--heap`（默认 6g，同 `:tools:erbcc:compileCorpus`）、`--limit`（只编前 N 个文件，
冒烟用）、`--keep-artifacts`（默认跑完删产物只留日志）、`--fail-on-encode-crash`（有崩溃退 3）。

## 产物

`--out` 下：

- `<name>.json` —— 机器可读，逐款 exit / 耗时 / verdict / encode 文案 / 首个异常栈 / 编译读数；
- `<name>.md` —— 人读，环境 + 汇总表 + 每笔 encode 崩溃的现场；
- `<name>-logs/<语料>.{out,err,log}.txt` —— 原始输出，**一律 UTF-8**。

每编完一款就原子重写两份报告（先写 `.tmp` 再 rename），中途被掐断也留得下已完成读数。
日志按 UTF-8 落盘而不管控制台：Windows 控制台默认 GBK，直接看屏会把中文异常文案吃成乱码。

verdict 口径：`ENCODE_CRASH`（本脚本要抓的）/ `OK` / `COMPILE_FAIL`（只是解析或
逐函数编译失败，第三方语料缺方言能力时的**正常**形态，strict 档本来就退 1）/ `TIMEOUT` /
`OOM` / `CRASH_OTHER` / `EXIT_<n>`。

## 纪律

- 只读语料：`C:/game`、`reference` 下一个字节都不改；输出只落 `--out`。
- 不调 gradle 就不需要抢槽；要现编产物（`installDist`）才抢，编完立刻 release。
- 同一时刻最多 2 个 gradle：扫荡本身可以与其他只读 lane 并行，但它自己串行跑语料（一款一个
  `-Xmx6g` 的 JVM，并行会互相挤内存）。
- 多 lane 共享工作树时，产物目录可能被别的 lane 的 `installDist` 覆盖 —— 要固定口径就拷走一份。

## 与 C 组（Encode 不变量）的关系

1. 修之前先跑一遍全量，记下崩溃语料与文案（`<name>.md` 的「encode 崩溃现场」节）；
2. lane-01 修完后重编 `installDist`，用同一 `--corpus-root` / `--report-name` 再跑；
3. 两份 JSON 逐款比 `verdict` + `encode_messages` 即得前后对比；期望结果是
   `ENCODE_CRASH` 清零、而 `COMPILE_FAIL` 读数**不变**（修复不该顺手放过解析失败）。
