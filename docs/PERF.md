# 性能记录 / Performance Log

> 这里只记**跑出来的数字**，以及复现它的命令。没有数字的承诺不算承诺；没有命令的数字无法复核。

## 环境

| 项 | 值 |
|---|---|
| 机器 | Windows 11，单机，本地 NVMe（一台开发机，未做 NUMA/绑核） |
| JDK | 21（Temurin） |
| GC | 标注处为准；对账与"深表"基准用 `-XX:+UseSerialGC`（故意用最朴素的 GC，让堆上限说明问题） |
| 计时 | 进程外 wall clock，**含 JVM 启动**（约 0.15–0.3s），单次运行，无预热 |

单次、冷 JVM 的数字偏保守：真实服务进程预热后通常更快。反过来，单次运行也意味着没有把 GC 抖动摊平——所以不要把这些数字当成上界。

---

## 1. 引擎：宽表，1,000,000 行结果

工作负载：1,000 个池 × 1,000 个目标，`tools/gen_bench.py .bench/engine 1000 1000`。输入只有 1,000 行金额、**1,000,000 行驱动**；输出 100 万行。输出与 Go 参考实现**逐字节一致**（五件产物）。

| 实现 | 1 worker | 4 workers | 堆 |
|---|---|---|---|
| Go 参考实现 | 6.18s | 3.88s | — |
| 本实现 | 3.24s | **2.32s** | 256MB |

堆下限的演进（同一台机器，`-XX:+UseSerialGC`，4 workers）：

| 堆 | 只有流式执行器 | 执行器 + 列式驱动表 |
|---|---|---|
| 48MB | OutOfMemoryError | OutOfMemoryError |
| 64MB | OutOfMemoryError | **PASS（2.68s）** |
| 96MB | OutOfMemoryError | PASS（2.27s） |
| 128MB | OutOfMemoryError | PASS（2.23s） |
| 192MB | OutOfMemoryError | PASS（2.26s） |
| 256MB | PASS | PASS |

这个形状只有 1,000 行金额，所以瓶颈从来不是金额行，而是**驱动表**：100 万行驱动必须常驻，因为分摊要随机
访问权重，不能流式。原来一行驱动是一个 `DriverRow` + `Coord` + `String[]`，约 90 字节；现在按列存成
`int[维度]` + `long 权重`，同样一百万行约 28 字节/行。**下限从 256MB 掉到 64MB**，耗时还略降（垃圾少了）。
深表（金额行多、驱动小）的对比见第 2 节。

---

## 2. 引擎：深表，10,000,000 行输入 @ 64MB

工作负载：`tools/gen_bench.py .bench/scale-10m 100 100 10000000` —— 1,000 万行金额，滚进 100 个池、100 个目标（只有 10,000 行驱动）。这是真实导出最常见的样子：几百万条分录，汇总到几百个成本池。

| 输入行数 | 输入文件 | 堆 | 溢出预算 | 耗时 | 证据体积 | 结果 |
|---|---|---|---|---|---|---|
| 5,000,000 | 230MB | **64MB** | 250,000（默认） | 7.7s | 520MB | PASS，总额精确守恒 |
| 10,000,000 | 460MB | **64MB** | 250,000（默认） | 14.5s | 1,040MB | PASS，总额精确守恒 |
| 10,000,000 | 460MB | **48MB** | 50,000 | 13.2s | 1,040MB | PASS，总额精确守恒 |

同一份数据在不同时间跑会有 ±10% 的抖动（这台机器同时在编译和写盘），所以看数量级，不要看小数点。

行数翻倍、堆不变、耗时近似线性——这就是"峰值跟预算走、不跟输入走"的意思。48MB 那一行说明预算本身也是可调的：容器越小，把 `--max-rows` 调低，多花的只是磁盘 I/O。

守恒值：`101831995000.00`，输入与输出相等，账本/守恒/血缘/成员五件产物齐全（`source_to_pool.csv` 恰好 10,000,001 行 = 表头 + 每一条输入行）。

**改造前这个工作负载跑不起来**：128MB 下连 100 万行金额都会 OOM。差别不在算术，在持有：

- 金额行不再被读成一个 `List<Row>`；`CsvInput` 用 `StreamingCsvReader` 逐条推给执行器。
- 每个阶段缓冲区是 `RowStore`，超过 `maxRowsInMemory`（默认 250,000 行）就把先前与之后的行走同一个编码写到临时文件，顺序不变、可重放。
- 数据集 SHA-256 改为流式摘要（原来是 `Files.readAllBytes`，200MB 的导出文件光算摘要就要 200MB 堆——这是本次压测抓出来的真实缺陷）。

峰值内存现在跟"预算 + 池数"走，不跟输入走。

---

## 3. 对账：100 万行 / 两侧

数据：`tools/gen_reconcile_bench.py .bench/reconcile 1000000`，每侧 100 万行、18.9MB，参考侧每 10000 行多一分钱（应报 100 处差异）。

| 方式 | 堆 | 耗时 | 结果 |
|---|---|---|---|
| 内存版（`reconcile`） | 64MB | — | **OutOfMemoryError** |
| 内存版（`reconcile`） | 1GB | 2.95s | matched=999900 different=100 |
| 流式（`--streaming`） | **64MB** | **2.21s** | matched=999900 different=100 |

内存版在 64MB 下直接 OOM，是因为它必须同时持有两侧的全部坐标；流式版只要 64MB 就能跑完，而且更快——它从来没有把两张 map 建起来。

---

## 4. 对账：1000 万行 / 两侧

数据：每侧 1000 万行、181MB，参考侧每 10000 行多一分钱（应报 1000 处差异）。

| 方式 | 堆 | 耗时 | 结果 |
|---|---|---|---|
| 流式（32 分片） | 128MB | 22.8s | matched=9999000 different=1000 |
| 流式（32 分片） | 256MB | 20.9s | matched=9999000 different=1000 |

总额：`4999950000.00` vs `4999950010.00`，用 `BigInteger` 精确求和，没有溢出。两侧输入 SHA-256 记录在报告里。

128MB 能跑完 10M，说明峰值内存跟着**最大分片**走而不是跟着输入走：每个分片约 31 万个坐标，32 个分片轮流处理。

---

## 5. 证据写入：流式 sink 的堆上限

`RunRepository.EvidenceWriter` 让一次运行的证据边产生边写库，不再先攒成一个内存对象再落库。测法：对 SQLite 写入 N 条 `allocation_result`，`-Xmx64m -XX:+UseSerialGC`，写完后用 `SELECT COUNT(*)` 核对条数。

| 证据行数 | 堆 | 耗时 | 核对 |
|---|---|---|---|
| 200,000 | 64MB | 0.50s | 200,000 |
| 1,000,000 | **64MB** | 1.88s | 1,000,000 |
| 5,000,000 | **64MB** | 9.36s | 5,000,000 |

三行用的是同一个 64MB 堆，行数翻 25 倍耗时线性增长而堆不变——这就是批量提交（每 1000 行一批、每批提交）的直接结果：峰值内存跟着**批次大小**走，不跟着输出规模走。

注意这里测的是**机制**，不是数据库吞吐。SQLite 单文件、`synchronous=OFF`，写吞吐远高于真实 MySQL 事务日志落盘的开销；数字的意义是"堆不涨"，不是"MySQL 能跑多快"。

---

## 6. 复现

```bash
# 宽表：1000 池 x 1000 目标（100 万行输出，100 万行驱动）
python tools/gen_bench.py .bench/engine 1000 1000
java -cp allocation-kernel/target/classes io.allocation.kernel.AllocationCli \
     run .bench/engine/rule.json .bench/engine/out --workers 4

# 同样的宽表，压到 192MB 堆（要跑得动，说明驱动表是唯一的大件）
java -Xmx192m -XX:+UseSerialGC -cp allocation-kernel/target/classes \
     io.allocation.kernel.AllocationCli run .bench/engine/rule.json .bench/engine/out-192m --workers 4

# 深表：1000 万行金额 -> 100 池 x 100 目标，64MB 堆
python tools/gen_bench.py .bench/scale-10m 100 100 10000000
java -Xmx64m -XX:+UseSerialGC -cp allocation-kernel/target/classes \
     io.allocation.kernel.AllocationCli run .bench/scale-10m/rule.json .bench/scale-10m/out --workers 4

# 深表：同样的数据，但把溢出预算降到 5 万行（更小的容器）
java -Xmx48m -XX:+UseSerialGC -cp allocation-kernel/target/classes \
     io.allocation.kernel.AllocationCli run .bench/scale-10m/rule.json .bench/scale-10m/out-48m \
     --workers 4 --max-rows 50000

# 对账基准
python tools/gen_reconcile_bench.py .bench/reconcile 1000000
java -Xmx64m -XX:+UseSerialGC -cp allocation-kernel/target/classes \
     io.allocation.kernel.AllocationCli reconcile \
     --actual .bench/reconcile/actual.csv \
     --reference .bench/reconcile/reference.csv \
     --precision 2 --streaming --out .bench/reconcile/report

# 千万行对账
python tools/gen_reconcile_bench.py .bench/reconcile-10m 10000000
java -Xmx128m -XX:+UseSerialGC -cp allocation-kernel/target/classes \
     io.allocation.kernel.AllocationCli reconcile \
     --actual .bench/reconcile-10m/actual.csv \
     --reference .bench/reconcile-10m/reference.csv \
     --precision 2 --streaming --out .bench/reconcile-10m/report

# 证据写入（需要 sqlite-jdbc 与 slf4j-api，它们只在测试作用域里）
CP="allocation-kernel/target/classes:$(find ~/.m2/repository/org/xerial/sqlite-jdbc \
     ~/.m2/repository/org/slf4j/slf4j-api -name '*.jar' ! -name '*sources*' | paste -sd: -)"
javac -cp "$CP" -d .bench/bench-classes tools/bench/EvidenceBench.java
java -Xmx64m -XX:+UseSerialGC -cp "$CP:.bench/bench-classes" EvidenceBench 1000000
```

`--streaming` 差异时退出码 3，匹配时 0，可以直接挂在 CI 上。

---

## 7. 内核微基准（JMH）：一次分摊的吞吐

前六节的数字都是端到端的 wall clock，含启动、含 IO、无预热。它们回答"这个负载要多久"，不回答"这段代码快不快"。
分摊的热路径只有一个函数——一次池的 `Apportion`——所以单独测它，才能看出改动是让引擎变快还是只是让 JVM 变慢。

```bash
mvn -q -pl allocation-bench -am package
java -jar allocation-bench/target/allocation-bench-1.0.0-SNAPSHOT.jar \
     -f 1 -wi 3 -i 5 -rf json -rff allocation-bench/jmh-baseline.json
```

| 基准 | 目标数 | ops/ms | 折算 |
|---|---|---|---|
| `split`（每次新建缓冲） | 8 | 12,704.5 | 78 ns / 次 |
| `split` | 64 | 586.7 | 1.7 µs / 次 |
| `split` | 512 | 41.0 | 24.4 µs / 次 |
| `splitReusingBuffer`（复用工作区） | 8 | 12,938.9 | 77 ns / 次 |
| `splitReusingBuffer` | 64 | 577.1 | 1.7 µs / 次 |
| `splitReusingBuffer` | 512 | 42.3 | 23.6 µs / 次 |
| `settlementOrder`（余数结算排序） | 8 | 2,721.1 | 368 ns / 次 |
| `settlementOrder` | 64 | 235.7 | 4.2 µs / 次 |
| `settlementOrder` | 512 | 19.8 | 50.5 µs / 次 |

机器：i5-12490F / 16GB / Windows 11 / Oracle JDK 21.0.9，`-f 1 -wi 3 -i 5`（每个参数各自 fork，单线程）。

**读出来的两件事**：

1. **复用缓冲几乎没有收益**（8 目标 12,704 vs 12,939，差异在噪声内；512 目标 41.0 vs 42.3）。TLAB 上的小对象
   分配便宜到测不出来。所以引擎里**没有**"每个 worker 一个工作区"这种东西——计划里写过（P8 第 3 条），
   实测证明它换不来可测的速度，只会换来一个线程安全的负担。这条数字就是不做它的理由。
2. **余数结算比分摊本身慢 4–5 倍**，因为它是排序（`settlementOrder` 每次池排一遍所有目标）。这也是为什么
   它在引擎里只在池边界调一次，而不是每行调一次。任何"每行都结算一次"的改动都会把整体拖慢一个数量级。

**回归门禁**（不在 `mvn verify` 里，见下）：

```bash
python tools/jmh_regression.py allocation-bench/jmh-baseline.json <新跑的 json>
```

任何基准比基线慢 20% 以上则退出码 1。阈值刻意宽：这台机器上的噪声是百分之几，而真正的退化历来是结构性的
（多一次遍历、循环里多一次分配），表现为几十个百分点。卡到 5% 的门禁会在第一次噪声上误报，然后所有人加
`-DskipTests`——那是门禁的死法。

---

## 8. 宽表极限：1000 万行驱动（1000 池 × 10000 目标）

这是驱动表这个"唯一必须常驻"的结构的上限实验。前几节证明的是：**输入行**可以是千万级、堆只要 64MB，
因为行可以溢写；驱动表不行——某个池要分摊，就要随机访问它所有可选目标的权重，所以它只能住在堆里
（列式，D-018：一行是"每维一个成员 id"的 `int[]` 加一个 `long` 权重，成员字符串按维去重）。
一千万行驱动的表本身在几百 MB 量级，堆下限因此上了一个数量级。

```bash
python tools/gen_bench.py .bench/targets-10m 1000 10000     # 输入 1000 行，驱动 1000 万行，规则 5 维
java -Xmx1536m -XX:+UseSerialGC -cp allocation-kernel/target/classes \
     io.allocation.kernel.AllocationCli run .bench/targets-10m/rule.json \
     .bench/targets-10m/out --workers 4
```

| 堆 | 结果 | 耗时 |
|---|---|---|
| 512MB | `OutOfMemoryError`（驱动表装入阶段） | 2.1s 后失败 |
| 1024MB | **跑不完**：10 分钟内未完成，被强杀（GC 抖动，`UseSerialGC` 全堆回收） | >600s |
| 1536MB | PASS，1,000 池 / 10,000,000 行输出，总额 11,848,199,500 一致 | **17.2s** |
| 2048MB | PASS，同上 | 17.2s |

驱动文件 237MB，输出 2.5GB（每行一条结果 + 证据），语料规模与第 1 节的百万目标宽表是同一条曲线上的两点。

**结论**：千万目标可以跑，代价是**约 1.5GB 常驻**，而不是 64MB——这不是缺陷，是"权重必须被随机访问"的
直接后果。1024MB 的失败方式值得记住：它不是 OOM 崩溃，而是**跑不完**，因为驱动表刚好装得下、但留给溢写
缓冲和 GC 的空间不够，于是全堆回收一直追不上分配。容量规划要按 1.5GB 起步，不要按"刚好装下驱动表"来算。

---

## 9. 明确没有测过的

- **超过千万目标的驱动表**。第 8 节把上限推到了 1000 万行驱动 / 1.5GB；再往上仍是同一条线性曲线，
  但那样的"池"已经不是池了，正确做法是改规则而不是加内存。
- MySQL / PostgreSQL 的写入吞吐（`JdbcRunRepository` 只验证了正确性，没有压测）。
- Spring 容器与 HTTP 层的开销（starter 已实现并有真实端口上的功能测试，但**没有吞吐数字**）。
- 多进程并发提交下的吞吐（有界准入的行为有测试，吞吐没有）。
- 溢写到磁盘时的 I/O 上限（本地 NVMe；网络盘会慢得多）。
- 检查点与断点续算（P9 的另一半）：不做，理由与触发条件写在 `docs/PLAN.md` P9——运行是秒到分钟量级，
  用一类新的有状态失败模式去换几十秒不划算。
- **翻页延迟没有测**。上界是解析出来的而不是量出来的：一页只读"页大小 × 池宽度"行账本（D-026），
  与 run 总行数无关。千万行 run 上翻一页的真实耗时应包含 1 + P 次索引点查的网络往返，未测。

## 10. 尾差排序与证据写出（2026-11-28）

基线为 `23d61e9`。同一台 i5-12490F Windows 开发机，HotSpot 21.0.9，SerialGC。
同组使用同一份输入文件和 4 个 worker，交替运行旧版和新版各三次。耗时是包含 JVM 启动和完整 CSV 证据写出的中位数。

| CLI 负载 | 最大堆 | 基线 | 本次 | 耗时变化 |
|---|---:|---:|---:|---:|
| 1,000 个池 × 1,000 个目标，100 万行结果 | 256 MB | 2.114 s | 1.825 s | −13.7% |
| 200 万行输入，100 个池 × 100 个目标 | 64 MB | 3.391 s | 3.342 s | −1.4% |

百万结果场景约为 **54.8 万行结果/秒**，包含五张证据表的写出。200 万行输入场景的差异在本次重复测量的波动范围内。

复用工作区的 JMH 单池计算结果如下。每组 2 个 fork，3 次预热和 5 次采样，每次 300 ms。
该基准只测分摊计算。

| 目标数 | 基线（ops/ms） | 本次（ops/ms） | 吞吐倍数 |
|---|---:|---:|---:|
| 64 | 567.9 ± 38.5 | 1539.4 ± 126.6 | 2.71× |
| 512 | 40.4 ± 3.0 | 181.0 ± 11.9 | 4.48× |

宽池先按原始余数值找尾差边界，只有最后一份尾差遇到同值时才比较业务坐标。
CSV 证据直接将定点金额追加到行缓冲区，并复用 UTF-8 编码缓冲区。工作区只复用临时数组，不保存计算结果。

两组新旧运行的 `results.csv`、`ledger.csv`、`source_to_pool.csv`、`reconciliation.csv` 与
`lineage_links.csv` 的 SHA-256 一致。百万结果场景切换到单 worker 并将 `--max-rows` 设为 1 后，五个摘要也相同。

```bash
mvn -pl allocation-bench -am package -DskipTests
python tools/gen_bench.py .bench/wide 1000 1000
python tools/gen_bench.py .bench/deep 100 100 2000000
java -Xmx256m -XX:+UseSerialGC -jar allocation-kernel/target/allocation-kernel-1.0.0-SNAPSHOT.jar run .bench/wide/rule.json .bench/wide-result --workers 4
java -Xmx64m -XX:+UseSerialGC -jar allocation-kernel/target/allocation-kernel-1.0.0-SNAPSHOT.jar run .bench/deep/rule.json .bench/deep-result --workers 4
java -jar allocation-bench/target/allocation-bench-1.0.0-SNAPSHOT.jar '.*splitReusingBuffer' -p targets=64,512 -f 2 -wi 3 -i 5 -w 300ms -r 300ms
```

基线用相同命令构建和测量。每次 CLI 运行使用新的输出目录。

## 11. 分片对账与仅摘要模式（2026-11-29）

基线为 `52a934f`。在同一台 Windows 主机（i5-12490F、JDK 21.0.9）以 128 MiB 堆和 32 个分片交替运行新旧版本，每组各跑三次。计时包含输入、分片、比较及归档或清理。分配量是对账线程的累计对象分配量，单位为 MiB。

| 两侧 CSV 行数与差异 | 产物 | 耗时中位数 旧 → 新 | 累计分配中位数 旧 → 新 |
|---|---|---:|---:|
| 各 100 万行，1,000 条金额差异 | 完整归档 | 2.919 → 2.870 秒 | 2,097 → 1,972 MiB |
| 各 30 万行，30 万条金额差异 | 仅摘要 | 2.170 → 1.420 秒 | 1,930 → 1,062 MiB |
| 各 30 万行，30 万条金额差异 | 完整归档 | 2.221 → 2.169 秒 | 1,928 → 1,387 MiB |

两组样本均采用固定宽度的坐标，参考金额为 `12.34`，差异行实际金额为 `12.35`。百万行样本每千行有一条差异，30 万行样本每行都有差异。新旧统计、金额合计和摘要榜单一致，两组完整归档的 `summary.json` 与 `differences.csv` 分别逐字节一致。仅摘要模式在这一负载下耗时降低 34.6%，累计分配减少 45.0%。完整归档的耗时变化接近三次运行的波动范围。

另外用 `P` 和 `P!` 复验排序。基线的 1 分片和 32 分片输出行序不同。修复后两个分片配置的差异 CSV 逐字节一致。

## 12. JDBC 结果首页（2026-11-29）

基线为 `d2c2d1b`。本地 Windows 主机使用 JDK 21.0.9，在 MySQL 8.0.45 和 PostgreSQL 15.19 上各准备一个含 100 万条结果的运行。结果序号为 `3n+1`，查询第 1 页的 20 条结果，样本无账本明细。每组复用单条 JDBC 连接，新旧版本读取同一数据集。交替运行三组，每组预热 5 次后测量 21 次，表中是三次组内中位数的中位数。

| 数据库 | 旧版 | 本次 |
|---|---:|---:|
| MySQL 8.0.45 | 341.41 ms | 5.23 ms |
| PostgreSQL 15.19 | 77.69 ms | 1.68 ms |

两侧读取通过正常的 Java 结果页入口，逐次核对总行数、首页起止坐标和金额。两库执行计划均显示，已记录行数的运行会跳过结果表上的 `COUNT(*)`。应用迁移前已发布的样本仍按证据行数返回，即使它的运行进度行数不同。

当时将全量计数放在发布事务中执行一次。此处记录首页读取时延。

## 13. JDBC 结果深页（2026-11-29）

基线为 `6fc2c81`。沿用上一节的百万行稀疏序号数据，使用 JDK 21.0.9，在本地 MySQL 8.0.45 和 PostgreSQL 15.19 上读取第 45,001 页，每页 20 条。每轮复用单条 JDBC 连接，预热 3 次后测量 9 次。新旧交替运行三组，表中是各组中位数的中位数。

| 数据库 | 原偏移查询 | 使用页定位点 |
|---|---:|---:|
| MySQL 8.0.45 | 459.42 ms | 4.88 ms |
| PostgreSQL 15.19 | 137.67 ms | 1.84 ms |

每次通过 Java 结果页入口核对总数、页首尾坐标及金额。百万行使用 976 个定位点。两库执行计划中，该页访问的结果行数由 900,020 降至 948。移除测试数据的定位点后，新版按原偏移读到同一页，验证了旧记录回读。测量范围为本地 JDBC 读取，样本无账本明细。

## 14. JDBC 发布尾段（2026-11-29）

基线为 `d08ed7b`。在本地 MySQL 8.0.45 和 PostgreSQL 15.19 上使用 JDK 21.0.9 和 JDBC 默认批处理配置，从空白运行写入 10 万条结果。每次复用单条 JDBC 连接。新旧各预跑 5,000 条，再以独立 JVM 交替完成三组。尾段计时从最后一个结果批次返回开始，到 `writeAndPublish` 返回结束。表中列出各组耗时中位数。

| 数据库 | 旧版发布尾段 | 本次发布尾段 | 完整写入至发布，旧 → 新 |
|---|---:|---:|---:|
| MySQL 8.0.45 | 60.432 ms | 6.254 ms | 10.143 → 10.083 s |
| PostgreSQL 15.19 | 12.863 ms | 1.386 ms | 1.139 → 1.132 s |

每次校验发布总数、深页的最后一行及实际执行的 SQL。默认配置下，两库均直接记录已确认的行数。另开启两种驱动的批量重写选项，5,000 行的运行均按证据表计数，总数和深页读取正确。完整写入耗时的变化在本次采样波动内。

## 15. CLI 压缩审计归档（2026-11-29）

使用 1,000 个池、每池 1,000 个目标的宽表样本，共 100 万条终端结果。在同一台 Windows 主机上使用 JDK 21.0.9、128 MiB 堆和 4 workers，同一个 JAR 交替运行普通模式和 `--gzip-evidence` 各三次。计时包含 JVM 启动和目录发布，容量统计整个发布目录。

| 模式 | 目录体积 | 耗时中位数 |
|---|---:|---:|
| 普通 CSV | 263.93 MB | 2.571 秒 |
| `CSV.gz` 审计归档 | 49.52 MB | 5.854 秒 |

归档体积下降 81.2%。三组解压后的五张证据表均与普通 CSV 的 SHA-256 一致，三次压缩文件的 SHA-256 也分别一致。三个归档均通过 `verify-evidence`，压缩结果和普通结果直接进行流式对账，100 万条全部匹配。

## 16. Java 8 CLI 规模验证

使用 `codex/java8` 的 `90926c1` 工件。同一个 JAR 在 Windows 11 本机运行，CPU 为 i5-12490F，
内存为 16 GiB，运行时分别为 HotSpot 8u202 和 21.0.9。每种运行时交替执行三次，取中位数。
基准采用 SerialGC、4 workers 和 25 万行落盘阈值，计入 JVM 启动、读取输入和写出完整 CSV 证据。
表中的内存是配置的 Java 堆上限。

| 负载 | 最大堆 | Java 8 | Java 21 |
|---|---:|---:|---:|
| 1,000 池 × 1,000 目标，100 万条结果 | 96 MiB | 2.457 秒 | 2.036 秒 |
| 200 万条金额输入，100 池 × 100 目标，1 万条结果 | 64 MiB | 6.221 秒 | 3.494 秒 |

额外以 1 worker 运行落盘路径，宽表阈值为 128 行，深表为 5 万行。工具从输入和结果 CSV 独立核对各池
金额，校验五张审计表的行数与 SHA-256。跨运行时、重复执行及切换 worker 和落盘配置后，五张表均逐字节一致。
统计适用于本地 CLI 和这两组输入，JDBC 吞吐及整进程内存另行测量。

另用深表样本固定 Java 8、64 MiB 堆和 4 workers，交替测量两种落盘阈值各三次。阈值从 25 万行降至
5 万行后，耗时中位数从 6.097 秒降至 5.251 秒，减少 13.9%。五张审计表仍逐字节一致。

从仓库根目录用 Java 8 执行以下命令。每次指定一个新输出目录。

```bash
mvn -pl allocation-kernel -am package -DskipTests
JAR=allocation-kernel/target/allocation-kernel-java8-1.0.0-SNAPSHOT.jar
python3 tools/gen_bench.py .bench/java8-wide 1000 1000
python3 tools/gen_bench.py .bench/java8-deep 100 100 2000000
python3 tools/bench_allocation.py .bench/java8-wide .bench/java8-wide-out \
  --runner jdk8 java "$JAR" --heap-mib 96
python3 tools/bench_allocation.py .bench/java8-deep .bench/java8-deep-out \
  --runner jdk8 java "$JAR" --heap-mib 64 --spill-rows 50000
```

横向比较时在任一命令追加 `--runner jdk21 /path/to/jdk-21/bin/java "$JAR"`。工具保留每次运行的证据，
并在输出目录生成 `benchmark.json`，记录各次耗时、输入和证据摘要。上述两组各自跑完两种 JVM 会写出约 4 GiB 的证据。
复测 5 万行阈值时，使用深表命令和新输出目录，设置 `--max-rows 50000 --spill-rows 10000`。

## 17. Java 8 JDBC 发布与深页实测

引擎版本为 `ccf585a`，本机 Windows 11、i5-12490F、16 GiB 内存，客户端使用 HotSpot 8u202、
`-Xmx64m` 和 SerialGC。每次写入 100 个池、100,000 条终端结果、100,000 条账本和 100,000 条入池证据。
单客户端连接本地数据库。MySQL 8.0.45 使用 Connector/J 8.0.33，PostgreSQL 15.19 使用 pgJDBC 42.7.15。

先以 2,051 条结果分别预跑默认配置和驱动批量重写，再交替运行两种配置各三次，取中位数。发布耗时包括
打开写入连接、构造合成证据、批写和发布。发布尾段从最后一条证据传入仓储后开始计时，包含尾批及发布事务。
深页使用 `resultsAtOffset` 从偏移 90,000 读取 20 条，每次使用新 JDBC 连接。每轮预读 3 次、记录 9 次，
表格汇总三轮的中位数。数据生成规则的求值、应用连接池和业务并发在此测量范围之外。

| 数据库 | 驱动批量重写 | 写入至发布 | 发布尾段 | 深页读取 | 每秒终端结果 |
|---|---|---:|---:|---:|---:|
| MySQL 8.0.45 | 关闭 | 45.260 秒 | 21.972 毫秒 | 8.510 毫秒 | 2,209 |
| MySQL 8.0.45 | 开启 | 11.914 秒 | 92.444 毫秒 | 7.403 毫秒 | 8,394 |
| PostgreSQL 15.19 | 关闭 | 5.212 秒 | 2.791 毫秒 | 22.770 毫秒 | 19,185 |
| PostgreSQL 15.19 | 开启 | 4.372 秒 | 26.296 毫秒 | 22.035 毫秒 | 22,872 |

MySQL 保持 `innodb_flush_log_at_trx_commit=1`、`sync_binlog=1` 并启用 binlog。PostgreSQL 保持
`fsync=on`、`synchronous_commit=on`。在这组负载上，驱动批量重写让 MySQL 整批耗时下降 73.7%，
PostgreSQL 下降 16.1%。两库的发布尾段均变长。驱动未逐条确认写入时，仓储在发布前按实际存储核对行数。
宿主可通过 MySQL 的 `rewriteBatchedStatements=true` 或 PostgreSQL 的 `reWriteBatchedInserts=true`
试跑同一批业务输入。

每组核对持久化结果数和金额、账本与入池证据行数、采集完成标记、定位点数量，以及深页的 20 条完整记录。
测量在专用测试实例中进行。工具创建并清理本次生成的数据库或 schema，填充和清理 DDL 不计入耗时。

```bash
mvn -pl allocation-kernel -am package -DskipTests
KERNEL=allocation-kernel/target/allocation-kernel-java8-1.0.0-SNAPSHOT.jar
MYSQL_DRIVER="$HOME/.m2/repository/com/mysql/mysql-connector-j/8.0.33/mysql-connector-j-8.0.33.jar"
PG_DRIVER="$HOME/.m2/repository/org/postgresql/postgresql/42.7.15/postgresql-42.7.15.jar"
mkdir -p .bench/jdbc-publication
CP="$KERNEL:$MYSQL_DRIVER:$PG_DRIVER"
javac -encoding UTF-8 -cp "$CP" -d .bench/jdbc-publication tools/bench/JdbcPublicationBench.java
ALLOCATION_BENCH_URL=jdbc:mysql://127.0.0.1:3306 ALLOCATION_BENCH_USER=root \
  java -Xmx64m -XX:+UseSerialGC -cp "$CP:.bench/jdbc-publication" JdbcPublicationBench mysql 100000 3
ALLOCATION_BENCH_URL=jdbc:postgresql://127.0.0.1:5432/allocation_tests ALLOCATION_BENCH_USER=postgres \
  java -Xmx64m -XX:+UseSerialGC -cp "$CP:.bench/jdbc-publication" JdbcPublicationBench postgres 100000 3
```

在仓库根目录使用 JDK 8 编译和运行，Windows 上的 classpath 分隔符为 `;`。需要口令时通过
`ALLOCATION_BENCH_PASSWORD` 传入。测试账号需要创建和清理临时数据库或 schema 的权限。

## 18. Java 8 JDBC 分段行数核验

基线为 `5c54eda`。沿用第 17 节的主机、JDK、64 MiB 堆、驱动、数据库写入持久化设置和 100,000
条终端结果样本。只测量开启驱动批量重写的配置。旧版和新版交替执行，版本各运行三次，每次使用新 JVM，
先预跑 2,051 条再测量。表格为三个样本的中位数。

| 数据库 | 发布尾段旧版 | 发布尾段新版 | 尾段耗时降幅 | 写入至发布旧版 → 新版 |
|---|---:|---:|---:|---:|
| MySQL 8.0.45 | 100.357 毫秒 | 10.496 毫秒 | 89.5% | 10.250 → 10.864 秒 |
| PostgreSQL 15.19 | 27.019 毫秒 | 4.664 毫秒 | 82.7% | 4.266 → 4.317 秒 |

驱动提供的影响行数不确定时，写入阶段每累计至少 16,384 条未核验记录，就用现有主键计数一个序号区间。
发布事务核对已验证位置之后的记录。每轮核对了实际存储的结果、账本和来源行数、结果金额和深页记录。
这组样本的整批写入至发布中位数分别增加 6.0% 和 1.2%。测量来自本地单客户端。

复跑时，沿用第 17 节的编译、连接和 JVM 参数。使用同一份基准类，分别将 classpath 中的内核 JAR 换成两个版本，
将基准程序的参数设为 `mysql 100000 1 rewrite` 或 `postgres 100000 1 rewrite`，交替执行两版各三次。

## 19. Java 8 JDBC 合并行数核验

基线为 `6cc3a31`。沿用第 18 节的设备、持久化设置、64 MiB 堆、驱动批量重写和 100,000 条结果样本，
交替执行新旧版本各三次。每轮核对实际存储的证据行数、金额和深页结果。表格列出三个样本的中位数。

| 数据库 | 写入至发布旧版 → 新版 | 发布尾段旧版 → 新版 |
|---|---:|---:|
| MySQL 8.0.45 | 9.078 → 9.130 秒 | 16.163 → 14.297 毫秒 |
| PostgreSQL 15.19 | 3.983 → 3.719 秒 | 3.276 → 3.170 毫秒 |

结果与来源证据同时到达核验点时，两个序号区间在一次查询中分别计数。同一写入器复用预编译语句，
收尾批次直接核对最后一个已验证位置之后的记录。34,001 条结果的回归用例覆盖两次分段核验和一次发布核验，
共执行三次计数查询并预编译一次，尾段的结果和来源行数不同。单侧达到阈值时单独核验。

整批耗时在这组本机单客户端样本中，MySQL 中位数增加 0.6%，PostgreSQL 中位数减少 6.6%。
复跑命令沿用第 18 节。

## 20. Java 8 JDBC 来源摘要复用

基线为 `a47a720`。沿用第 18 节的环境、驱动批量重写和 100,000 条结果样本，入池证据按池连续写入，
旧版和新版交替各运行三次。基准通过 HotSpot 的线程分配计数器记录 `writeAndPublish` 期间
客户端写入线程累计创建的对象字节数。整轮累计分配量包含反复使用堆空间时创建的对象。下表为中位数。

| 数据库 | 累计分配旧版 → 新版 | 分配降幅 | 写入至发布旧版 → 新版 |
|---|---:|---:|---:|
| MySQL 8.0.45 | 2,275.368 → 2,144.406 MiB | 5.8% | 10.030 → 10.005 秒 |
| PostgreSQL 15.19 | 650.712 → 527.969 MiB | 18.9% | 4.319 → 4.135 秒 |

写入器复用自己的 SHA-256 计算器。阶段和池坐标精确相同的相邻入池事件可共用摘要，写入器最多保留
最近一组入池身份。测试交错写入大小写不同的阶段、重音不同的池和使用同一字符串作子行 ID 的血缘事件，
再从新仓储实例核对每组来源和血缘。每轮基准另核对持久化行数、金额和深页。

复跑命令沿用第 18 节，基准输出的 `client_alloc_mib` 为累计分配量，`NaN` 表示当前运行环境没有启用该计数器。
分配降幅取决于入池事件顺序，这组样本的同池事件连续。

## 21. Java 8 JDBC 证据批次大小

沿用第 18 节的本机数据库、持久化设置、驱动批量重写和 64 MiB 客户端堆。使用同一个内核 JAR，
将流式写入的批次大小设为 1,000 或 4,000 个证据事件，两种配置各交替执行三次。每轮包含
100,000 条终端结果、等量的账本和入池证据，以及 100 条池记录。

| 数据库 | 写入至发布 1,000 → 4,000 | 整批耗时降幅 | 发布尾段 1,000 → 4,000 |
|---|---:|---:|---:|
| MySQL 8.0.45 | 8.826 → 6.998 秒 | 20.7% | 10.407 → 18.116 毫秒 |
| PostgreSQL 15.19 | 3.636 → 3.479 秒 | 4.3% | 3.828 → 7.464 毫秒 |

表格为三个样本的中位数。这个负载共有 300,100 个证据事件，写入与发布事务从 301 次降至 76 次。
每轮独立核对物理行数、金额、深页记录和来源完成标记。集成测试从第二条连接验证 4,000 个事件的实际
提交边界，并在中断后检查暂存记录清理。测试也覆盖用 4,000 事件配置提交、用默认配置重放同一 SKU 批次。
数据来自本地单客户端。增大批次会改变 JDBC 缓冲量和事务长度，表中也记录了尾段耗时。

复跑沿用第 18 节的 JVM 和连接参数，将同一版基准的最后一个参数分别设为 `1000` 和 `4000`。
例如在 MySQL 上分别使用 `mysql 100000 1 rewrite 1000` 和 `mysql 100000 1 rewrite 4000`。
