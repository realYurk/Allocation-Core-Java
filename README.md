# Allocation Core (Java 21)

**A deterministic, auditable cost-allocation engine.** Exact integer arithmetic, largest-remainder
settlement that is independent of input order, and an evidence chain that can answer "where did this
penny go" for every row.

This is a from-scratch Java 21 implementation of the allocation semantics defined in
[`docs/SEMANTICS.md`](docs/SEMANTICS.md). It replaces a Go reference implementation that proved the
algorithm correct on 1,000,000 business coordinates; that implementation is used exactly once, to
freeze a golden corpus, and then leaves the project.

## 快速接入

### 按公司和月份把费用分到 SKU

准备两张表。费用表填 `company,period,amount,row_id`，权重表填 `company,period,sku,weight`。
权重可用销量、工时或自定义系数。规则从权重表读取当期 SKU，同一条规则可以用于不同公司和期间。
把新 SKU 加到对应公司的当期权重表即可。

```bash
mvn -pl allocation-kernel -am package -DskipTests
java -jar allocation-kernel/target/allocation-kernel-1.0.0-SNAPSHOT.jar run allocation-example/data/sku/sku-overhead.json target/sku-demo
```

样例会把 112.51 分到 4 条结果，每家公司和月份各自守恒。查看 `target/sku-demo/results.csv`。
接入已有 Java 或 Spring 服务时，可以直接提交业务查询结果。参见 [SKU 接入示例和字段映射](allocation-example/data/sku/README.md)。

归档时给 `run` 加 `--gzip-evidence`，再用 `verify-evidence <outputDir>` 核对五类证据、规则和摘要。`reconcile` 可直接读取归档里的 `results.csv.gz`。 [CLI 审计归档](docs/API.md#14-cli-审计归档)

### 多阶段分摊

内核 JAR 同时可以作为 Maven 依赖和命令行工具使用。以下命令在仓库根目录执行。

```bash
mvn -pl allocation-kernel -am package -DskipTests
java -jar allocation-kernel/target/allocation-kernel-1.0.0-SNAPSHOT.jar validate allocation-example/data/rules/cost-allocation.json
java -jar allocation-kernel/target/allocation-kernel-1.0.0-SNAPSHOT.jar run allocation-example/data/rules/cost-allocation.json target/allocation-demo
```

样例按人数把成本分到部门，再按权重分到科目。运行会输出 36 条明细及对应的对账和血缘文件，
`run_summary.json` 中的输入和输出总额均为 `410000.00`。再次运行时使用新的输出目录。

| 场景 | 接入方式 |
|---|---|
| Java 批任务或现有应用 | 添加 `io.allocation:allocation-kernel:1.0.0-SNAPSHOT`，使用 `AllocationTemplate`，可接 CSV、内存数据或业务游标。 |
| Spring Boot 应用 | 添加 `io.allocation:allocation-spring:1.0.0-SNAPSHOT`，注入 `AllocationTemplate`，通过配置目录或 `RuleResolver` 提供规则。 |
| 从旧系统迁移 | 用相同业务坐标跑一批数据，调用 `reconcile` 对比旧系统金额，调用 `explain` 追溯差异的来源与尾差。 |

Starter 默认提供 Java API。需要 HTTP 时显式启用 REST、接入授权，并注册可用的数据集。可导入接口文件开始联调。 [REST 接入契约](docs/API.md#2-rest-契约) · [OpenAPI 接口文件](docs/openapi.yaml)

在本机接入其他 Maven 工程前，执行 `mvn -pl allocation-spring -am install -DskipTests` 安装上述 SNAPSHOT。
按业务 JSON 配置维度、分组、层级与筛选、目标、驱动权重和阶段路由。
参见[两阶段规则](allocation-example/data/rules/cost-allocation.json)和[Java 及 Spring 接入指南](docs/API.md#1-java-侧入口推荐用法)。

---

## Why this exists

Allocation looks like division. It is not.

On 1,000,000 rows totalling 4.5 trillion units, naive per-row rounding drifts by **+329.22** with
`double` and **+995.30** with integer rounding. That is not a precision artefact, it is an
unreconcilable set of books. The problem was never division — it is *who receives the remainder*, and
that answer has to be conserved, deterministic, and independent of file order.

| | naive `double` | naive integer | this engine |
|---|---|---|---|
| drift over 1M rows | +329.22 | +995.30 | **0** |

## Design constraints (non-negotiable)

| Constraint | Consequence |
|---|---|
| Money is a scaled `long`, never `double`/`BigDecimal` in the kernel | no representation drift, no GC churn |
| Every arithmetic op is proven non-overflowing | a wrapped amount never reaches a report |
| Division only via `Apportion` (integer quotient + explicit remainder settlement) | conservation is structural |
| Tie-break on business identity, never row order | reshuffling a CSV cannot move a cent |
| Parallelism only at pool level, output collected in key order | identical bytes for any worker count |
| `allocation-kernel` has **zero** third-party runtime dependencies | usable from a unit test, a batch job, or Spring |
| Fail-closed: any violation aborts the run, publishes nothing | "partially correct books" cannot exist |

Full ruleset: [`docs/CONSTITUTION.md`](docs/CONSTITUTION.md).

Correctness is proven by two independent witnesses, not by the tests passing once. The golden corpus
(`allocation-conformance`, frozen from the Go reference) proves the port still computes what the
proven implementation computed; a jqwik property suite with an independent `BigInteger` rational
oracle (`ApportionPropertiesTest`, a million random inputs including signed weights and
`Long.MIN_VALUE`) proves it is mathematically correct where the reference might itself be wrong.
Either alone would be self-verification; together they are evidence. See [`docs/ORACLE.md`](docs/ORACLE.md).

## Modules

| Module | Purpose | Dependencies |
|---|---|---|
| `allocation-kernel` | parser, planner, executor, evidence, reconciliation, service layer, CLI | **JDK only** |
| `allocation-conformance` | golden corpus + differential harness (the acceptance gate) | kernel, JUnit |
| `allocation-spring` | Spring Boot 4.2 starter with optional REST binding (`/allocation/**`) | kernel, spring-boot-webmvc |
| `allocation-bench` | JMH baselines for the hot path; never on a host's classpath | kernel, JMH |
| `allocation-example` | a runnable host app: two-pass overhead allocation, zero config, demo at startup | spring, boot-web |

## Requirements

- JDK 21 (records, sealed types, pattern matching, virtual threads)
- Maven 3.9+

## Build

```bash
mvn verify
```

The verification gate runs the kernel, golden corpus, starter and example suites, including REST calls to a real
application on a random port. GitHub Actions also runs JDBC integration tests on MySQL 8.4 and PostgreSQL 15 and 18.
See the [database setup and integration-test commands](docs/API.md#4-数据库-ddl).

Want to see it work before reading anything?

```bash
mvn -pl allocation-example -am package -DskipTests
cd allocation-example
java -jar target/allocation-example-1.0.0-SNAPSHOT.jar
```

```bash
mvn -q -pl allocation-bench -am package   # benchmarks
java -jar allocation-bench/target/allocation-bench-*.jar -f 1 -wi 3 -i 5
```

## Status

| Area | State |
|---|---|
| Money, largest-remainder settlement, tie-break by identity | done — byte-identical to the frozen Go corpus |
| Rule model, planner, multi-stage executor (MERGE, filters, hierarchies) | done |
| Evidence, idempotent runs, JDBC persistence | SQLite, MySQL 8, and PostgreSQL 15 and 18 have real database tests |
| Reconciliation (in-memory and sharded-on-disk) | done — 10M × 2 rows in 128MB |
| Scale: 10M amount rows in a 64MB heap | done (`docs/PERF.md`) |
| Service layer: preview / submit / status / result / explain / reconcile / cancel | done, with live progress |
| Spring starter + REST contract (`docs/API.md` §2) | done, verified over a real socket |
| Runnable example (`allocation-example`) | done — zero config, two stages, reconciles against a frozen file |
| Data that lives in a table | done — implement `AllocationInput`, pass it as `AmountSource.Custom` (`docs/API.md` §1.2) |
| Multi-tenancy | done — declare one `TenantProvider`; runs of other tenants are a 404 (`docs/API.md` §5.2) |
| Rule immutability | done — a run stores its own rule bytes and verifies the digest on every read (`docs/API.md` §4, D-035) |
| Pluggable authorisation, run lifecycle events | done (`AllocationAuthorizer`, `AllocationListener`, composed if several) |
| Metrics for actuator/Prometheus | done — 10 run-level meters from the listener, no query per scrape (`docs/API.md` §5.1) |
| JMH baseline + regression comparison | done (`docs/PERF.md` §7) |
| Interruption recovery | The opt-in single-instance sweep drains old runs and discards unpublished JDBC evidence. Checkpoint-based resume remains open. |
| Ten-million *target* driver tables | measured: 10,000,000 driver rows need ~1.5GB of heap (17.2s); below 1.5GB the run does not finish |

Milestone-by-milestone history and the reasoning behind each decision: [`docs/PLAN.md`](docs/PLAN.md),
[`docs/DECISIONS.md`](docs/DECISIONS.md).

## Licence

TBD. Until a licence is added, all rights are reserved; do not redistribute.
