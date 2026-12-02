# 接口契约与接入指南 / API Contract

> 面向两类读者：① 要在若依工程里调用它的后端开发；② 实现它的 AI。
> 契约一旦发布，字段只增不改；破坏性变更必须走 `[SEMANTICS]` 并升 major。

---

## 0. 实现状态

| 层 | 状态 |
|---|---|
| 服务层（`io.allocation.kernel.service`） | ✅ 已实现：`AllocationTemplate` 的七个方法（含 `cancel`）、幂等键、虚拟线程执行、有界准入、**运行中实时进度**（`status()` 在 run 执行期间返回 `pools/totalPools/rows`，不是只在结束时给数） |
| 对账（`io.allocation.kernel.reconcile`） | ✅ 已实现：坐标级比较、容差、重复策略、科目汇总、差异文件。**服务层与 CLI 都走分片流式实现** `ShardedReconciler`：结果分页读库、参考流式读文件、磁盘分片比较（千万行、128MB 堆，见 `docs/PERF.md`）；内存版 `Reconciler` 只用于小数据与测试 |
| 数据库 schema（`ddl/`） | ✅ 已实现：SQLite、本地和 CI 的 MySQL 及 PostgreSQL 真实数据库测试 |
| 存储适配器 | ✅ JDBC（`JdbcRunRepository`，零运行时依赖，由 `JdbcRunRepositoryTest` 与 `JdbcServiceTest` 对真实库验证）；MyBatis 适配器可选，非必需 |
| REST 控制器（§2）与 starter 装配（§6） | ✅ 已实现并**在真实端口上验证**（`AllocationHttpTest`：`@SpringBootTest(RANDOM_PORT)`，宿主包下不扫描本组件，所有 Bean 都来自 `AutoConfiguration.imports`）：`allocation-spring` 七个端点全通（preview / submit / status / result / explain / reconcile / cancel），错误码到 HTTP 状态在 `AllocationExceptionHandler` 里只有一张表，`stageId`/`allocationId`/`poolKey` 随错误响应返回；starter 用 `@ConditionalOnMissingBean` 装配引擎与 Web 层，宿主可整体替换。测试 24 个（`AllocationControllerTest` 19 + `AllocationAutoConfigurationTest` 5），跑真实引擎而非 mock |
| 取消（§2.7） | ✅ 已实现：`AllocationTemplate.cancel(runId)`，池批次边界生效，终态 `CANCELLED` 且**不发布**任何证据；不属于本进程的 run 返回 `false`（`ALLOC_011` 见 §3） |
| 引擎执行器 | ✅ 已实现：金额流式读入、阶段缓冲区按预算溢写磁盘、驱动表列式常驻、池级有序并行；1000 万行金额或 100 万行驱动都在 64MB 堆内可完成（`docs/PERF.md`）。**限制**：驱动表必须整体常驻（列式）——100 万行驱动在 64MB 内可跑，1000 万行驱动需要约 1.5GB（实测，`docs/PERF.md` §8） |

本节以下的 REST 与配置契约**已经定稿**：实现时不得改字段，只能增字段。

---

## 1. Java 侧入口（推荐用法）

```java
@Service
public class CostAllocationService {

    private final AllocationTemplate allocation;   // 由 starter 自动装配

    // ① 试算：同步，单池或小批量，返回明细，不落库
    public Preview preview(String ruleCode, List<AmountRow> rows) {
        return allocation.preview(PreviewCommand.builder()
                .ruleCode(ruleCode)
                .rows(rows)
                .explain(true)          // 返回每行权重/分母/余数
                .build());
    }

    // ② 提交：异步，返回 runId，立即返回
    public String submit(String ruleCode, AmountSource source) {
        return allocation.submit(RunCommand.builder()
                .ruleCode(ruleCode)
                .source(source)                  // 可插拔：CSV / JDBC / 内存
                .idempotencyKey("2026-01-" + ruleCode)
                .build()).runId();
    }

    // ③ 查询 / 等待
    public RunView status(String runId)        { return allocation.status(runId); }
    public RunResult await(String runId, Duration t) { return allocation.await(runId, t); }

    // ④ 对账
    public ReconcileReport reconcile(String runId, Path reference) {
        return allocation.reconcile(ReconcileCommand.builder()
                .runId(runId).reference(reference).tolerance("0").build());
    }

    // ⑤ 解释某一分钱
    public Explain explain(String runId, Map<String,String> coord) {
        return allocation.explain(runId, coord);
    }
}
```

### 1.1 核心类型

```java
public record Money(long units, int scale) {}          // 内核唯一金额类型

public record AmountRow(Map<String,String> coord, Money amount) {}

public sealed interface AmountSource {
    record Csv(Path baseDirectory)                     implements AmountSource {}
    record InMemory(List<AmountRow> rows)              implements AmountSource {}
    record Custom(AllocationInput input)               implements AmountSource {}   // 见 §1.2
}

public record Preview(List<AllocatedLine> lines, Conservation conservation, List<Warning> warnings) {}
public record AllocatedLine(Map<String,String> coord, Money amount, ShareTrace trace) {}
public record ShareTrace(Money poolAmount, long weight, long denominator, int remainderRank, boolean gotResidual) {}
```

### 1.2 数据在表里：`AmountSource.Custom`

宿主的数据通常不在 CSV 里。`AmountSource.Custom` 让宿主把自己实现的 `AllocationInput` 交给 `submit`，
并且**只**走流式方法——`forEachAmount` / `forEachDriver`——所以内存是"一行"，不是"一张表"：

```java
public final class MapperInput implements AllocationInput {

    private final AmountMapper mapper;      // 若依里就是你的 @Mapper
    private final String where;

    @Override public List<Row> readAmounts(String dataset) { throw new UnsupportedOperationException(); }

    @Override public void forEachAmount(String dataset, Consumer<Row> consumer) {
        mapper.streamAmounts(where, rs -> consumer.accept(new Row(
                new Coord(new String[]{rs.getString("plant"), rs.getString("account")}),
                Decimal.parseScaled(rs.getString("amount"), 2),
                new String[]{rs.getString("id")})));
    }

    @Override public List<DriverRow> readDrivers(String dataset, String weightField) { throw new UnsupportedOperationException(); }

    @Override public void forEachDriver(String dataset, String weightField, Consumer<DriverRow> consumer) {
        mapper.streamWeights(where, weightField, rs -> consumer.accept(new DriverRow(
                new Coord(new String[]{rs.getString("plant"), rs.getString("account")}),
                Decimal.parseScaled(rs.getString("weight"), 6))));
    }

    /** 带 idempotencyKey 时，返回与实际读取同一快照的数据身份。 */
    @Override public String fingerprint(String dataset, String weightField) {
        return mapper.snapshotDigest(dataset, weightField, where);
    }
}

allocation.submit(RunCommand.builder()
        .ruleCode("cost-allocation")
        .source(new AmountSource.Custom(new MapperInput(mapper, "period = '2026-01'")))
        .build());
```

接入约定：

1. **`readAmounts` / `readDrivers` 不会被调用**，实现成抛异常是最好的写法——它能在任何一次回归里立刻暴露"有人把流式路径改回了读全表"。
2. **行序必须稳定**（主键序、`ORDER BY` 都行）。结果里 `row_id` 会嵌入行序号，顺序变了行号就变，语料对账会红。
3. **重量单位是 10^6**（`DriverRow.weight` 是缩放整数），金额是 10^-precision 的缩放整数，二者都不接受 `double`。
4. **用不可变快照版本或稳定内容摘要标识数据**。行数、求和和最大更新时间可能在明细变化后保持相同，无法单独作为幂等指纹。每个金额数据集和驱动权重字段都需要标识各自实际读取的快照。

`AmountSource.Custom` 只在 Java 侧可用：HTTP 调用方拿不到 JVM 对象，所以 `POST /allocation/runs` 仍然只接受
`csv` 与 `memory`（§2.2）。这是有意的边界，不是遗漏。

### 1.3 直接使用业务系统提供的规则、金额和权重

以下 Java 代码把同一份业务数据用于试算和正式提交。`ruleJson` 是遵循 `allocation-ir/2.0` 的规则文本，
可来自配置文件、数据库或配置中心。示例数据集名和权重字段应与规则一致。

```java
import io.allocation.kernel.exec.InMemoryInput;
import io.allocation.kernel.service.*;
import io.allocation.kernel.spec.SpecCodec;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

class AllocationIntegration {
    static RunResult run(String ruleJson, List<Map<String, String>> costs,
                         List<Map<String, String>> weights, String batchKey) {
        var rule = RuleResolver.RuleDocument.fromJson("overhead", ruleJson, Path.of("."));
        RuleResolver resolver = code -> rule.code().equals(code) ? Optional.of(rule) : Optional.empty();
        var data = InMemoryInput.builder(SpecCodec.parse(rule.json()))
                .amounts("amounts", costs)
                .drivers("drivers", "weight", weights)
                .build();

        try (var allocation = new DefaultAllocationTemplate(new InMemoryRunRepository(), resolver,
                Path.of("allocation-work"))) {
            var preview = allocation.preview(PreviewCommand.builder()
                    .ruleCode("overhead").input(data).explain(true).build());
            System.out.println(preview.conservation());

            var submitted = allocation.submit(RunCommand.builder().ruleCode("overhead")
                    .source(new AmountSource.Custom(data)).idempotencyKey(batchKey).build());
            allocation.await(submitted.runId(), Duration.ofSeconds(30));
            return allocation.result(submitted.runId(), 1, 100);
        }
    }
}
```

`costs` 的每行使用规则声明的维度名，加 `amount` 金额字段和可选的 `row_id`。
`weights` 的每行使用目标维度名和 `weight` 字段。金额和权重都传十进制字符串。
可重复注册不同的金额数据集，以及同一驱动数据集下的不同权重字段。
`InMemoryInput` 保存注册时的内容并生成指纹，因此在同一仓储内，复用幂等键提交相同数据会返回原运行，
复用幂等键提交有变化的数据会返回 `ALLOC_005`。宿主应用可复用同一个 `AllocationTemplate` 和运行仓储来处理后续请求。

在 Spring Boot 中，把 `RuleResolver` 声明为 Bean，直接注入 `AllocationTemplate`。
数据量较大时以游标实现 `AllocationInput`，覆盖流式金额和驱动方法。`.input(...)` 试算可读取多个金额数据集，
默认合计最多 100,000 条原始金额行。按目标数量选择小批次试算，完整批次通过异步 `submit` 处理。
已有 Java `.rows(...)` 和 REST 试算继续使用规则中配置的驱动 CSV。

### 1.4 CLI 审计归档

`run --gzip-evidence` 将五张证据表流式写成 `.csv.gz`，同时保存原始 `rule.json` 和 `run_summary.json`。整份目录随运行成功发布。每张表解压后的字节与普通运行一致，包含原 CSV 的 BOM、列顺序和金额格式。

`verify-evidence <outputDir>` 按 `evidence_manifest.json` 检查这七个文件的存储字节 SHA-256。全部匹配时退出码为 0。缺失、变更或清单格式错误时退出码为 1。清单用于检查文件完整性。

`reconcile` 的实际和参考数据均可使用普通 CSV 或 `.csv.gz`。大文件使用 `--streaming`，无需先解压到磁盘。对账中输入 SHA-256 取源文件的存储字节。

---

## 2. REST 契约

可将 [OpenAPI 3.1 契约](openapi.yaml) 导入 API 工具或生成客户端。契约随仓库交付，由测试核对 Spring 路由、参数和 DTO。部署地址与登录方式由宿主指定。

Starter 在默认配置下只提供 Java API。启用 `allocation.web.enabled=true` 后，宿主需注册一个
`AllocationAuthorizer`，从自己的登录体系检查请求。仅在受信本地环境可显式设置
`allocation.web.allow-unauthenticated=true`。示例服务使用该开关并绑定本机回环地址。

HTTP 请求保留 `path` 字段，值使用宿主注册的数据集 ID。有效 ID 为 1 至 128 个 ASCII 字母、数字、下划线或连字符，并以字母或数字开头。提交匹配 `allocation.web.csv-sources`，对账匹配 `allocation.web.csv-references`。宿主维护映射中的路径、规则和文件内容。ID 格式错误返回 `ALLOC_001`，未注册或不可访问返回 `ALLOC_010`。应用使用 `TenantProvider` 时，声明一个 `AllocationDatasetResolver` Bean 按当前调用方查找数据集并校验归属。该 Bean 也可用于对接数据目录。

统一前缀 `/allocation`，统一响应包 `{ code, msg, data, traceId, errorCode }`（与若依 `AjaxResult` 对齐）。成功时 `errorCode` 为空，失败时提供稳定业务码。
认证交给宿主；本组件只要求 `AllocationAuthorizer` 被实现。

### 2.1 `POST /allocation/preview`

同步试算受 §5 中的容量限制。超出单次预算或并发名额时返回 `ALLOC_007` 和 HTTP 413。可以缩小样本，或改用异步 `submit`。

```json
{
  "ruleCode": "cost-center-2026-01",
  "rows": [
    { "coord": { "period":"2026-01", "plant":"P0", "sku":"Unassigned", "account":"Cost-A", "currency":"CUR" },
      "amount": "1234.56" }
  ],
  "explain": true
}
```

响应 `data`：

```json
{
  "lines": [
    { "coord": { "period":"2026-01","plant":"P0","sku":"S0","account":"Cost-A","currency":"CUR" },
      "amount": "370.37",
      "trace": { "poolAmount":"1234.56","weight":28,"denominator":182,"remainderRank":1,"gotResidual":true } }
  ],
  "conservation": { "input":"1234.56", "output":"1234.56", "balanced": true },
  "warnings": [ { "code":"W_TARGET_MISSING_DRIVER", "message":"目标 S2 在 Driver 中无权重，已被排除" } ]
}
```

### 2.2 `POST /allocation/runs`

```json
{
  "ruleCode": "cost-center-2026-01",
  "source": { "type":"csv", "path":"january-batch" },
  "idempotencyKey": "2026-01-cost-center",
  "options": { "workers": 4, "retainLines": false, "failOnMissingTarget": false }
}
```

`202 Accepted` → `{ "runId": "01J9...", "status": "PENDING", "idempotentReplay": false }`

重复提交同一 `idempotencyKey`：返回同一 `runId`，`idempotentReplay=true`，**不重算**。

### 2.3 `GET /allocation/runs/{runId}`

```json
{ "runId":"01J9...", "status":"RUNNING",
  "progress": { "stageId":"allocate-dept", "pools": 620, "totalPools": 1000, "rows": 620000 },
  "startedAt":"2026-11-07T14:00:00Z", "elapsedMs": 3200 }
```

`status ∈ PENDING | RUNNING | PUBLISHED | FAILED | CANCELLED`

`FAILED` 时 `failureCode` 给出持久化的失败码，例如 CSV 输入变化时为 `ALLOC_016`。旧记录没有失败码时可为空，
其余状态省略该字段。

`progress` 在 run 执行期间是**实时**的：`totalPools` 在分摊开始前就已确定，`pools` 每完成一个池（更准确说：
每一批并发池）推进一次，都在执行器自己的循环里取数，不是估算。run 到终态后这些数字来自 **run 记录本身**
（`pools` = `pool_count`，`rows` = `row_count`，都是发布时随状态一起写下的），因此重启后仍然可读——实时进度
本身不做持久化，它是"此刻为真"的数字。终态时 `pools == totalPools`：一个结束了的 run 就是它自己的 100%，
这个数字不再去数一遍证据（一次 10 万池的 run 不该为了显示一个数字翻 10 万行，见 D-034）。

**`stageId` 是必须读的字段**，因为它说明三个计数属于谁：

| 取值 | 含义 |
|---|---|
| 阶段 id（如 `allocate-dept`） | 三个数只描述**这一个阶段**。多阶段规则换阶段时 `pools` 会从满回到 0，`totalPools` 换成新阶段的分母——这是换了一个口径，不是进度倒退 |
| `null` | 三个数是**整个 run** 的合计（所有阶段）。终态时一定是这一种：数字来自已提交的证据，没有"当前阶段"可指 |

一个阶段内部的进度条请用 `pools / totalPools`；跨阶段的总体进度请自己记"哪个阶段完成了"（或数
`status` 之后的总行数），**不要**把不同 `stageId` 的两个 `pools` 相减。

### 2.4 `GET /allocation/runs/{runId}/result?page=1&size=500`

分页按实际结果行定位，超出末页返回空列表。账本按本页涉及的目标查询，尾差排名直接来自结算时保存的值。
未 `PUBLISHED` 的 run 返回 `ALLOC_006`。

JDBC 发布时存储实际保存的行数，新运行的分页 `total` 直接使用该值。关闭明细保留时，`total` 为零，运行进度仍反映计算行数。旧运行和批量导入记录按证据行计数。

新发布的 JDBC 运行每隔 1,024 条结果保存一个页定位点。跳页时从最近的定位点读取，再跳过区间内的剩余行。直接跳页和逐页读取使用相同的顺序。历史记录和导入结果缺少定位点时从原有偏移查询读取。

### 2.5 `POST /allocation/runs/{runId}/reconcile`

```json
{ "reference": { "type":"csv", "path":"january-reference" },
  "tolerance": "0",
  "duplicatePolicy": "AGGREGATE" }
```

响应：

```json
{ "status":"DIFFERENCES", "matched": 999987, "amountDiffered": 8, "missing": 3, "extra": 2,
  "differenceFile": "/var/allocation/reconcile/01J9/v4-<referenceSha256>-<optionsSha256>/differences.csv",
  "summaryFile": "/var/allocation/reconcile/01J9/v4-<referenceSha256>-<optionsSha256>/summary.json" }
```

报告由运行 ID、完整参考 SHA-256 和全部对账选项的 SHA-256 确定。参考文件或选项改变时生成独立报告。
同一口径重复对账仍执行核对，已有摘要及差异文件验证通过后返回原目录。新目录使用 `v4` 前缀，旧报告仍可通过原路径读取。

差异 CSV 按完整坐标的规范键排序。摘要的最大差异按绝对金额降序，同金额时依规范键排序。相同数据切换分片数时，差异 CSV 的行序和摘要条目保持一致。

`summary.json` 和 `differences.csv` 一同发布。摘要 schema 为 `allocation-reconcile/1.0`，包含维度顺序、精度、容差、重复策略、分片数、摘要条数上限、两侧输入和差异统计。校验 `differences.sha256` 可确认归档中的 CSV 字节。
输入的 `source-bytes` 摘要直接针对读取的源文件。JDBC 等非文件输入的 `row-stream-v1` 摘要按读取顺序连接每行的 4 字节坐标字节数、8 字节有符号金额最小单位值和 UTF-8 规范坐标。整数使用大端序。流式 CLI 的对账目录也包含这两个文件。

服务层的对账走的是**分片流式实现**（结果分页读库、参考文件流式读、磁盘分片比较），不是内存版：千万行
的 run 在服务里也能对，不需要先把结果集读成一个 List。

### 2.6 `GET /allocation/runs/{runId}/explain?period=...&plant=...&sku=...`

按规则维度名展开坐标，例如 `?company=ACME&period=2026-01&sku=SKU-A`。OpenAPI 使用 `style: form` 和 `explode: true` 描述此格式。如果生成的客户端将字典序列化为单个 `coord` 参数，请为该调用配置查询参数序列化，或直接发送展开后的 GET 请求。

返回该坐标的完整决策链：来源池 → 权重 → 分母 → 余数排名 → 是否获得残余 → 生效规则 SHA-256。
历史账本没有保存排名时，`remainderRank` 返回 `-1`，`gotResidual` 仍按实际金额与截断商计算。

### 2.7 `POST /allocation/runs/{runId}/cancel`

取消在池批次边界及发布前生效，已暂存的证据不会作为账本发布。

```json
{ "runId":"01J9...", "accepted": true, "status": "RUNNING" }
```

`accepted=false` 表示 run 已接受过取消、已经开始处理终态，或由其他进程执行。
`accepted=true` 表示本次取消已受理，仓储可写时 run 最终进入 `CANCELLED`。
`status` 是请求取消前读到的状态。不存在或无权查看的 run 在 REST 入口统一返回 `ALLOC_014`（404）。
Java 的 `cancel(runId)` 对这两种情况均返回 `false`。

---

## 3. 错误码

| 码 | HTTP | 含义 | 触发 |
|---|---|---|---|
| `ALLOC_001` | 400 | 规则非法 | schema/维度/阶段校验失败 |
| `ALLOC_002` | 400 | 金额格式非法 | 精度超限、溢出、非法字符 |
| `ALLOC_003` | 422 | 守恒失败 | 池级或全局不平 |
| `ALLOC_004` | 422 | 无可用 Driver | 某池候选为空 |
| `ALLOC_005` | 409 | 幂等冲突 | 同 key 但规则、输入或结果策略不同 |
| `ALLOC_006` | 409 | 结果未发布 | 查询未 PUBLISHED 的 run |
| `ALLOC_007` | 413 | 超出请求容量 | 试算超过行数、驱动计算量或并发上限，或 HTTP 提交超过宿主允许的执行预算 |
| `ALLOC_008` | 504 | 运行超时 | 超出 `allocation.job.timeout` |
| `ALLOC_009` | 500 | 内部错误 | 未分类异常（必须带 traceId） |
| `ALLOC_010` | 403 | 无权限 | `AllocationAuthorizer` 拒绝 |
| `ALLOC_011` | 409 | 已取消 | 调用方取消；不是故障，run 状态为 `CANCELLED` |
| `ALLOC_012` | 409 | 进程中断 | 恢复将中断的 `RUNNING` 或 `PENDING` 运行标记为 `FAILED`。调用方通过 §2.3 的 `status` 读取此失败码。 |
| `ALLOC_013` | 422 | 幂等键无法验证 | 带幂等键的请求无法取得数据指纹，例如 CSV 不可读或 `AmountSource.Custom` 未提供指纹 |
| `ALLOC_014` | 404 | 没有这个 run | id 不存在，**或者它属于另一个租户**（§5.2）。两者同一个码：告诉调用方"不是你的"就等于确认这个 id 是真的，而 run id 是陌生人与一家公司成本明细之间唯一的东西。在本次之前的版本里这种情况返回 `400` + `ALLOC_001`，那是把"找不到"说成了"你的规则有问题" |
| `ALLOC_015` | 500 | 规则摘要不匹配 | run 存的规则字节与它记录的 digest 对不上——有人用 SQL 客户端改了行、同名规则被重新发布、或磁盘文件变了。此时这些整数该用什么 precision、什么维度顺序来打印已经说不清，回答它们是"看起来权威的错误数字"。`500` 不是 `400`：请求没问题，是服务端的控制文档坏了 |
| `ALLOC_016` | 409 | CSV 输入无法核验 | 已记录指纹的 CSV 与实际解析的字节不同，或待执行的数据集从未成功取得指纹。异步运行记为 `FAILED`，禁止发布结果 |
| `ALLOC_017` | 503 | 分摊服务已关闭 | 新运行无法接收。关闭与派发重叠时，已登记且尚未受理取消的运行记为 `FAILED`，并返回已有 runId |

**规则**：错误响应必须含 `stageId` / `allocationId` / `poolKey`（若适用），否则视为实现不完整。

---

## 4. 数据库 DDL

DDL 是代码，只保留一份，放在 `ddl/`：

| 文件 | 目标 |
|---|---|
| `ddl/allocation-mysql8.sql` | MySQL 8.0.17+ |
| `ddl/allocation-postgres.sql` | PostgreSQL 15+ |
| `ddl/allocation-sqlite.sql` | 本地与测试；由 `SchemaTest` 在 CI 中实际执行 |

CI 运行 MySQL 8.4 的 `JdbcMySqlTest` 及 PostgreSQL 15 和 18 的 `JdbcPostgresTest`。
覆盖建表、稀疏序号分页和对账、租户隔离与幂等。PostgreSQL 用例另覆盖并发提交、已刷盘证据的失败回收、长坐标发布与解释、旧库索引迁移。

使用专用测试库可本地运行 PostgreSQL 验证。测试会在所选库中创建和清理各自生成的 schema，请为测试用户提供建 schema 的权限。

```bash
mvn -pl allocation-kernel test -Dtest=JdbcPostgresTest \
  -Dpostgres.url=jdbc:postgresql://127.0.0.1:5432/allocation_tests \
  -Dpostgres.user=allocation -Dpostgres.password=allocation-ci
```

MySQL 对应参数为 `-Dtest=JdbcMySqlTest -Dmysql.url=jdbc:mysql://127.0.0.1:3306 -Dmysql.user=... -Dmysql.password=...`。

Java 8 分支另外在原生 JDK 8 下运行 `JdbcPublicationTest`。它用三种数据库验证 SKU 金额、重建服务后的幂等重放、
分批发布、深页结果和来源证据，以及已提交暂存批次的失败清理。MySQL 和 PostgreSQL 用例开启驱动批量重写。
用 JDK 8 本地运行 PostgreSQL 用例时，沿用上面的连接参数，将 Maven 命令改为
`mvn -pl allocation-conformance -am test '-Dtest=JdbcPublicationTest#postgresPublication'`。
MySQL 使用 `JdbcPublicationTest#mysqlPublication` 及对应连接参数，测试用户需具备创建和清理测试数据库的权限。

**现有 JDBC 库升级前**，执行一次 [尾差证据迁移](../ddl/migrations/001-settlement-order.sql)。
新建库直接使用对应 DDL。迁移保留历史明细，旧行的排名标记为未知。

现有 MySQL 库另需执行 [租户与幂等键迁移](../ddl/migrations/002-mysql-exact-identities.sql)。
该迁移重建相关索引，使租户与幂等键区分大小写、重音和尾随空格。升级前备份，按表大小安排迁移窗口。

现有 PostgreSQL 库另需执行 [长坐标索引迁移](../ddl/migrations/003-postgres-long-coordinates.sql)。
它在同一事务内创建新索引并移除旧索引，保留所有明细。用包含分摊表的 schema 作为搜索路径，按账本大小安排写入维护窗口。

现有 JDBC 库需应用 [结果行数迁移](../ddl/migrations/004-jdbc-result-count.sql)。迁移新增可空列，历史运行无需回填。使用当前 DDL 建立的新库已包含此列。

已有库升级前，按数据库应用 [MySQL 分页定位迁移](../ddl/migrations/005-mysql-result-anchors.sql) 或 [PostgreSQL／SQLite 分页定位迁移](../ddl/migrations/005-jdbc-result-anchors.sql)。迁移只创建空的定位表，历史记录无需回填。

本次升级还需要 [MySQL 来源证据迁移](../ddl/migrations/006-mysql-provenance.sql) 或 [PostgreSQL／SQLite 来源证据迁移](../ddl/migrations/006-jdbc-provenance.sql)。按数据库类型选择一个脚本。它创建空的 `allocation_provenance`，历史运行无需回填。

在已有库上启用按目标行查询账本的索引时，执行 [MySQL 007 迁移](../ddl/migrations/007-mysql-ledger-target-row.sql) 或 [PostgreSQL／SQLite 007 迁移](../ddl/migrations/007-jdbc-ledger-target-row.sql)。索引覆盖已有账本行，MySQL 脚本执行一次。

`allocation_run`、`allocation_pool`、`allocation_line`、`allocation_result` 和 `allocation_provenance` 保存分摊证据，`allocation_result_anchor` 保存分页定位点。
对账结果通过 `ReconcileOutcome` 返回，`summary.json` 和 `differences.csv` 可用于离线核验及归档。

`allocation_result` 存的是最终答案（一条终端输出行），`allocation_line` 存的是它怎么来的
（每条分配决策的权重、分母、份额）。前者供分页查询，后者供 `explain` 与审计。两者都按 `seq` 升序，
`seq` 就是引擎的写出顺序，分页翻过去不会重排。

坐标在 `allocation_result.coordinate` 里存成**一个 JSON 数组**，而不是每个维度一列：规则可以声明
1..30 个维度，固定列集不存在；存引擎自己的规范键，读回来的字符串和现在算出来的逐字节相同。

**旧库升级**（`tenant_id` 之前建过表的）：`ALTER TABLE allocation_run ADD COLUMN tenant_id VARCHAR(64) NOT NULL
DEFAULT ''`，再把 `idempotency_key` 上的唯一键换成 `(tenant_id, idempotency_key)`（MySQL：`ALTER TABLE allocation_run DROP INDEX uk_idem, ADD UNIQUE KEY uk_idem (tenant_id, idempotency_key)`；
PostgreSQL 的旧约束名是 `allocation_run_idempotency_key_key`）。SQLite 不能改约束，重跑
`ddl/allocation-sqlite.sql` 到新库即可。存量行的 `tenant_id` 落 `''`——它们会成为"系统上下文可见、任何租户
不可见"的历史，这正是升级时的正确语义。

如果已经建过 `allocation_reconcile`，直接 `DROP TABLE`：没有任何代码写它（D-033）。

**规则随 run 走**：`allocation_run` 还存着一列 `rule_json`——这个 run 执行的规则文档，逐字节。它的意义见
D-035：一个 run 必须能用自己执行时的那份规则来解释自己的整数，而不是用"今天同名规则"。`rule_sha256` 是这
些字节的 digest，读取时会被**验证**而不是采信；一列存 JSON 而不是 `JSON`/`jsonb` 类型，是因为 MySQL 的
`JSON` 与 PostgreSQL 的 `jsonb` 都会重新排版（键序、空白、数字格式），而 digest 是原始字节的摘要——被数据库
重排过的文档会让每个 run 都通不过自己的完整性检查。

**旧库升级**（还没有 `rule_json` 列的）：`ALTER TABLE allocation_run ADD COLUMN rule_json LONGTEXT NULL`
（PostgreSQL 用 `TEXT`）。存量行的这一列为 `NULL`，读取时退回"按 code 查当前规则 + 校验 digest"的老路径——
如果规则没变，照常可读；如果变了，报 `ALLOC_015` 而不是给出一个错位的答案。这正是这次迁移要响亮的信号。

**金额约定**：所有 `*_amount` 列都是「10^-precision 个最小单位」的整数，precision 来自规则（0..6）。`123456` 在 precision=2 时表示 `1234.56`。用 `BIGINT` 而不是 `DECIMAL`，是为了让数据库里存的值和
引擎里算的值是同一个整数，搬运过程中不可能发生二次舍入。`allocation_run` 里存这个 precision 的列名叫
`scale`，不是 `precision`——`PRECISION` 在 MySQL 和 PostgreSQL 都是保留字，而 JDBC 仓库用一份 SQL 跑三个
方言（D-038）。`allocation_pool` 的主键是 `(run_id, seq)`，与 `allocation_line` / `allocation_result` 同一
脊柱：`pool_key` 是任意长度的坐标键（最多 30 维度），不能进主键，`seq` 是引擎的单一递增写出序（D-038/D-039）。

**幂等**：`allocation_run` 上 `(tenant_id, idempotency_key)` 的唯一约束就是幂等的实现，不是缓存。并发提交
同 key 时，数据库只允许一个赢，另一个读到赢家。键按租户隔离（§5.2）：两家公司都把月度批次叫 `2026-01`
是正常的，第二次提交既不会失败，也不会拿到第一次的结果。

**租户**：`allocation_run.tenant_id` 默认 `''`，单租户部署下永远是这个值，唯一键因此退化回
"`idempotency_key` 唯一"，与从前逐字相同——同一份 SQL 在两种部署下都跑，没有"多租户模式"开关。子表
（`allocation_pool` / `allocation_line` / `allocation_result` / `allocation_provenance` / `allocation_result_anchor`）**没有** `tenant_id`：
`run_id` 是全局主键，这些行只能经由一个 run 到达，而租户在 run 上已经判过了。需要"按租户列出 run"的
宿主，自己加一个 `(tenant_id, create_time)` 索引——组件从不发这条查询。

**幂等键的"同一次请求"由内容决定**：`request_sha256` = 规则字节 + 每个数据集的内容摘要（不是路径，
不是大小，不是时间戳）。所以重新导出一份数字变了的 `amounts.csv` 再提交，会得到 `ALLOC_005` 而不是
上一次的旧答案；原样重写同样的字节则仍然是重放。

CSV 输入会同时解析和校验实际读取的字节，避免提交与执行之间的文件改动产生摘要不符的账本。
发布失败且输入发生变化时，准备好稳定的输入文件后使用新幂等键提交。自定义 `AllocationInput` 需要让指纹和流式
读操作指向同一业务数据版本，例如固定的导出批次或数据库快照。

新提交也比较 `options.retainLines` 和 `options.failOnMissingTarget`。调整 `workers` 或 `maxRowsInMemory`
仍会返回原运行。数据库结构无需调整。升级前的摘要没有记录这两个选项，已有记录仍按默认选项的旧摘要重放。
使用非默认选项的历史请求可按原 `runId` 查询。要以非默认选项重新运行，使用新的幂等键。

Java 内存输入、REST `memory` 输入和 `AmountSource.Custom` 的摘要使用带长度的编码，
坐标和自定义指纹中可以包含换行及分隔符。内存金额以规则精度下的最小单位为准，坐标按规则的维度顺序读取。
历史 CSV 请求仍可重放。旧编码的内存或自定义运行
仍可用原 `runId` 查询。复用其旧幂等键会返回 `ALLOC_005`，启用新编码时请使用新键。

**时间列是 BIGINT 纪元毫秒**，不是 `DATETIME`：三个方言必须能走同一份 JDBC 代码，而时区语义属于
展示层，不属于账本。

**明细可选**：`retainResultLines=false` 时只写 `allocation_pool`（池级证据），`allocation_line` 留空。
超过 500 万行建议关闭明细，保留归档文件。

**结果发布**由 `RunRepository.writeAndPublish` 负责。内置 JDBC 实现使用写入证据的同一条连接，在最终事务中
提交账本尾批和运行状态。内置内存实现也保护已结束的运行。自定义仓储可覆盖此方法以实现同等的事务保证。
默认方法先完成并关闭 `EvidenceWriter`，再更新运行状态，兼容已有仓储实现。

Java 8 分支可通过 `new JdbcRunRepository(dataSource, tenantProvider, true, 4_000)` 指定流式证据批次大小。
第四个参数为正整数，默认 1,000。每批累计池、账本、结果、来源与血缘事件，达到阈值时写入并提交。
批次越大，提交频率越低，驱动缓冲和单次事务处理的数据量也会增加。[Java 8 批次实测](PERF.md#21-java-8-jdbc-证据批次大小)

**关闭**调用 `DefaultAllocationTemplate.close()` 后停止接收新运行，已派发的任务继续运行。拥有数据源的宿主
应保持数据源可用，直到已派发任务结束。已登记但因关闭未能派发的运行保留终态供查询。

### JDBC 来源和血缘

Spring Boot 通过 `allocation.retain-provenance=true` 启用。直接使用 Java 时，可构造 `new JdbcRunRepository(dataSource, tenantProvider, true)`。默认关闭。提交运行还需保留结果明细。

- 用结果行的 `rowId` 调用 `lineageForChild(runId, childRowId, afterSequence, limit)`，读取 MERGE、COALESCE 等已记录边的父行。
- 用父行 ID 调用 `ledgerForTargetRow(runId, parentRowId, afterSequence, limit)`，直接读取目标行 ID 精确匹配的账本决策。再把决策的阶段和池传给 `membershipsForPool(runId, stageId, poolKey, afterSequence, limit)`，读取入池的来源行 ID 和金额。
- 三个 Java 方法分别按各自的证据顺序分页。首批传 `afterSequence=0`，随后传返回的 `nextSequence`，值为 `null` 时已到末尾。每页 1 至 5,000 条。金额单位取该运行的精度。

查询沿用发布状态和租户可见性校验。关闭采集后仍可查询此前保存的证据。

调用 `provenanceCaptureStatus(runId)` 区分空页的含义。`CAPTURED` 表示采集随运行发布，空页表示当前条件没有匹配项。`UNCONFIRMED` 表示缺少采集完成记录，适用于历史运行、采集关闭或未保留结果明细的运行。旧运行已有的证据仍可分页读取。该方法沿用 006 表结构。

## 5. 配置项

**已实现（`AllocationProperties`，前缀 `allocation`，全部有默认值）**：

```yaml
allocation:
  working-directory: allocation-data   # run 的证据目录（staging + 原子改名发布）
  rules-directory: allocation-rules    # <ruleCode>.json 所在目录
  storage: auto                       # auto, jdbc 或 memory
  retain-provenance: false            # JDBC 可选。新运行保留明细时存来源和血缘
  # data-source-bean-name: allocationDataSource
  workers: 1                           # 默认池级并行度；单次运行可覆盖
  max-rows-in-memory: 250000           # 阶段缓冲区溢写阈值，决定峰值堆
  queue-capacity: 16                   # 准入上限，满了返回 ALLOC_007
  recover-interrupted-runs: false      # 启动时把上个进程遗留的 RUNNING/PENDING 钉成 FAILED(ALLOC_012)
  preview:
    max-amount-rows: 100000
    max-driver-rows: 100000
    max-generated-rows: 250000
    max-driver-evaluations: 1000000
    max-concurrent: 2
  web:
    enabled: false                     # 开启后配置 AllocationAuthorizer
    allow-unauthenticated: false        # 可信本机演示可显式关闭授权要求
    csv-sources:                       # 可选，将批次 ID 映射到服务器文件夹
      january-batch: /data/2026-01
    csv-references:                    # 可选，将参考 ID 映射到服务器 CSV
      january-reference: /data/reference/2026-01.csv
  metrics:
    enabled: true                      # 有 MeterRegistry 时上报运行指标；见 §5.1
```

`auto` 选择唯一或首选的 `DataSource`，完全没有数据源时使用内存。生产环境可设为 `jdbc`，
缺少数据源或存在歧义时启动失败。多数据源环境可通过 `data-source-bean-name` 指定分摊专用数据源。
宿主自行注册的 `RunRepository` 优先使用。

HTTP 提交可以下调单次运行的 `options.workers` 与 `options.maxRowsInMemory`。超出宿主的 `allocation.workers` 或 `allocation.max-rows-in-memory` 返回 `ALLOC_007`。Java API 保留宿主对执行参数的控制。

试算对参与运行的所有数据集累计金额及驱动行数。驱动行按数据集和权重字段组合统计。阶段路由写入行数与各阶段输出行数各自使用 `max-generated-rows`，中间阶段也计入。驱动索引构建和逐池候选扫描累计到 `max-driver-evaluations`。纯 Java 宿主可把 `PreviewLimits` 传给 `DefaultAllocationTemplate`，Spring 通过上述配置修改同一组参数。

`recover-interrupted-runs` 默认关闭：只有"一个进程独占数据库"时，"早于本次启动"才等于"没人管了"。
单实例部署（绝大多数若依场景）可以打开；多实例部署打开它，会把另一个实例正在跑的 run 在纸面上判死。

开启后，Starter 以每种状态最多 1,000 条为一批，逐批处理本次启动之前的中断运行。内置 JDBC 仓储将失败状态和暂存证据清理放在同一事务内，保留已发布结果。Java 宿主需要单批控制时可调用 `RunRecovery.abandonInterrupted`，需要处理整个积压时可调用 `abandonAllInterrupted`。重算使用新幂等键。

### 5.1 指标（可选，需要 actuator 或 micrometer）

加上 `spring-boot-starter-actuator` 就自动生效，**不需要任何配置**；不加就没有指标 Bean（`allocation.metrics.enabled=false`
是给"加了 actuator 但不想要这些序列"的部署用的）。指标来自 `AllocationListener`，不是每次抓取去查库。

| 指标 | 类型 | 标签 | 含义 |
|---|---|---|---|
| `allocation.run.submitted` | counter | `rule` | 被接受的提交（含 replay） |
| `allocation.run.replayed` | counter | `rule` | 幂等键命中，没有产生新 run。持续上涨是客户端在重试，不是负载 |
| `allocation.run.started` | counter | — | 真正开始执行的 run |
| `allocation.run.finished` | counter | `outcome`=`published\|failed\|cancelled` | 终态分布 |
| `allocation.run.failure` | counter | `code`=`ALLOC_0xx` | 失败原因；与上一条的 `outcome=failed` 是同一件事的两个切面 |
| `allocation.run.queue.time` | timer | `rule` | 提交 → 开始。**这个数涨了就意味着加 worker 或压队列** |
| `allocation.run.duration` | timer | `rule` | 开始 → 终态，不含排队 |
| `allocation.run.pools` / `.rows` | distribution | — | 每次发布 run 的池数与结果行数 |
| `allocation.run.amount` | distribution | — | 每次发布 run 的输出金额，单位是内核的整数最小单位 |
| `allocation.run.in.flight` | gauge | — | 本进程内已提交未终态的 run |

三条刻意的缺席，都在 D-027 里写了原因：**池级指标**（10 万池的 run 会为了统计自己多分配 10 万个对象）、
**残余分布**（"多少池拿了余数"是正确性问题，答案在账本的 `got_residual` 与 `explain`，不在监控里）、
**分位数/直方图**（要就在宿主侧开 `management.metrics.distribution.percentiles`，组件不替所有部署决定这笔开销）。

`rule` 是域名，`code` 是错误码，两者都是部署期常量；run id 永远不做标签。

**未实现（写在这里只是说明曾经的计划，配了也不会生效）**：`job.timeout`、`job.cancel-poll-interval`、
`storage.*`、`integrity.*`、`limits.*`。对应的能力目前在别处：并行度是 `workers`，明细保留是每次提交的
`options.retainLines`，preview 容量由 `allocation.preview` 配置，精度上限由规则 schema
本身约束（0..6）。

### 5.2 多租户（可选，一个 Bean）

```java
@Bean
TenantProvider allocationTenantProvider() {
    return TenantHelper::getTenantId;   // 若依：当前登录用户的租户；没有租户上下文时返回 null
}
```

声明之后：提交时把调用方的租户写进 `allocation_run.tenant_id`；所有"把 run id 变成 run"的路径
（`status` / `await` / `result` / `explain` / `reconcile` / `cancel`）都按租户查询。对不可见运行，
REST 统一返回 `ALLOC_014`（404），Java 的 `cancel(runId)` 返回 `false`。未声明租户提供器时查询不过滤。

三条必须知道的事：

1. **幂等键按租户隔离**。`uk_idem` 是 `(tenant_id, idempotency_key)`：两家公司都把月度批次叫 `2026-01`
   是正常的，第二次提交既不会冲突，也不会拿到第一次的结果。
2. **租户只读一次，在提交线程上**。引擎的执行线程不继承你的 `ThreadLocal`，所以租户在 `submit` 那一刻
   被取一次、写进 run 行；此后 worker 只写子表和状态，不再需要它。宿主如果自己起线程池调用 `submit`，
   必须自己把租户带过去——和任何基于 `ThreadLocal` 的框架对异步调用的要求一样。
3. **`null` 是系统上下文，不过滤**。批处理、启动时清理中断 run、运维查账都没有租户，也都不该被挡住。
   要"每个请求都必须带租户"这种更严的规则，写在 `AllocationAuthorizer` 里——它看得见请求，存储层看不见。

**为什么子表没有 `tenant_id`**：`run_id` 是全局主键，`allocation_pool` / `allocation_line` /
`allocation_result` 只能经由一个 run 到达，而租户在 run 上已经判过了。给百万行明细加一列只承载可推导信息的
字符串，是拿存储和写放大换一个已经成立的保证。

**数据权限（若依 `@DataScope`）不是这里的扩展点**：它约束的是"这个人能看到哪些成本中心"，也就是**输入数据**，
而引擎不知道某一行属于哪个部门。要在 SQL 里过滤就写在宿主的 `AllocationInput` / `AmountSource.Custom` 里
（§1.2）——那里有部门列名，这里没有。run 级的可见性由租户（存储层）与 `AllocationAuthorizer`（边界）两层
负责，不缺东西。

---

## 6. 扩展点（SPI）

| 接口 | 默认实现 | 现状 | 宿主可替换 |
|---|---|---|---|
| `AmountSource` | 规则目录下的 CSV / 调用方内存行 | ✅ 已实现 | 数据从哪来；数据在库里的宿主用 `Custom`（§1.2） |
| `RunRepository` | 有 `DataSource` 走 JDBC，否则内存 | ✅ 已实现 | 存储实现（MyBatis Mapper 亦可） |
| `RuleResolver` | `DirectoryRuleResolver`（`allocation.rules-directory`） | ✅ 已实现 | 规则从库/配置中心来 |
| `AllocationInput` | `CsvInput` | ✅ 已实现 | 覆盖流式的 `forEachAmount` / `forEachDriver`，用 `AmountSource.Custom` 交给 `submit` |
| `Executor.Progress` | 无操作 | ✅ 已实现 | 运行期进度（池数/行数）的外部上报 |
| `AllocationListener` | 无操作 | ✅ 已实现 | 运行事件（提交/开始/发布/失败/取消）；**可以声明多个**，按 Bean 顺序组合 |
| `AllocationMetrics` | 有 `MeterRegistry` 时自动注册 | ✅ 已实现（`allocation-spring`） | 见 §5.1；宿主声明同类型 Bean 即可接管 |
| `AllocationAuthorizer` | 全部放行 | ✅ 已实现（`allocation-spring`） | 接若依 `@PreAuthorize` |
| `TenantProvider` | 无租户（落 `''`，不过滤） | ✅ 已实现 | 接若依 `TenantHelper`（§5.2）；数据权限走 `AllocationInput`，不是这里 |

SPI 原则：**默认实现必须能在空配置下工作**；宿主替换不应触碰内核代码。

**事件的粒度**：`AllocationListener` 只报运行级事件，不报池级事件——一次 10 万池的运行会产出 10 万条事件，
而池级进度已经由 `Executor.Progress` 以计数器形式提供（热路径上读一个数，不分配对象）。事件在**运行自己的
线程上**回调，实现必须快且不得抛异常；引擎会捕获并记日志，所以一个坏监听器不会把成功的运行变成失败的运行。

**多个监听器是一等场景，不是例外**：宿主有自己的审计钩子，而 starter 可能自带一个（指标）。`allocation-spring`
把容器里的所有 `AllocationListener` 用 `AllocationListener.allOf` 组合后交给引擎，**每个监听器单独 try/catch**
——否则第一个抛异常的监听器会让后面的收不到事件，而"审计表挂了导致监控也瞎了"是最难查的那类故障。只有一个
监听器时不做包装，一个都没有时传共享的 no-op 实例（引擎按引用比较，跳过整个通知路径）。

**鉴权在边界，不在内核**。`AllocationAuthorizer` 是 `allocation-spring` 里的装饰器（`AuthorizingAllocationTemplate`），
在调用引擎之前检查，所以被拒绝的请求不会建 run、不读规则、不开连接；顺带保证了"无权读"与"不存在"返回同一个
403，不泄露 run id 是否存在。内核不认识"调用者"，编造一个它无法验证的身份比承认边界在这里更糟。
**进程内调用不受此项约束**：宿主自己调用 `AllocationTemplate` 的代码已经被宿主信任，需要同一套规则就自己调
`check` —— 那一行代码知道调用者是谁，而这个接口不知道。

> **内核级输入契约（已实现）**：`AllocationInput` 除了返回列表的 `readAmounts` / `readDrivers`，还提供
> `forEachAmount(dataset, consumer)` 与 `forEachDriver(dataset, weightField, consumer)`。执行器只走流式
> 这两条。宿主自己实现的输入（JDBC 游标、对象存储流等）**应当覆盖它们**——默认实现会把整表读进 `List`，
> 正确性一分不差，堆会差一个数量级。这样的输入通过 `AmountSource.Custom` 交给 `submit`（§1.2）；在这条
> 通道补上之前，§6 的这句建议在 Java 侧是做不到的，因为 `AmountSource` 只接受 CSV 目录和已经解码好的行列表。金额行流式读入后进可溢写的 `RowStore`；驱动行流式读入后进列式
> `DriverTable`（驱动不能溢写，因为分摊要随机访问权重）。
> 运行期内存预算：`Executor.Options.maxRowsInMemory`（默认 250,000 行，超过即溢写临时文件），
> 命令行对应 `--max-rows N`。

---

## 7. 接入若依的 30 分钟清单

> [示例应用](../allocation-example/README.md)展示了 Spring 自动装配、两阶段规则、总额和决策链，以及冻结结果对账。

1. `mvn install` 组件（或用企业私服坐标）
2. 在 Spring Boot 4.2 业务模块的 `pom.xml` 加入 `allocation-spring`，注入 Java API。使用 REST 时再按 §2 启用。纯 Java 项目可只引入 `allocation-kernel`。
3. 执行 `ddl/allocation-mysql8.sql`（5 张表）
4. `application.yml` 加 `allocation:` 段（可全部省略）
5. 准备规则 JSON：放进 `allocation.rules-directory`，文件名即规则码（`<ruleCode>.json`）；
   从库里读规则则声明一个 `RuleResolver` Bean
6. 实现（可选）`AllocationAuthorizer` Bean → 关联若依权限；声明之后引擎会被自动包一层，七个端点全部经过它：

   ```java
   @Bean
   AllocationAuthorizer allocationAuthorizer() {
       return (action, runId) -> {
           String permission = switch (action) {
               case PREVIEW, SUBMIT -> "allocation:run:add";
               case READ, EXPLAIN -> "allocation:run:query";
               case CANCEL -> "allocation:run:cancel";
               case RECONCILE -> "allocation:run:reconcile";
           };
           if (!SecurityUtils.hasPermi(permission)) {
               throw new AllocationException(ErrorCode.FORBIDDEN, "缺少权限 " + permission);
           }
       };
   }
   ```
7. 若依开了多租户（`TENANT_ENABLE=true`），再加一个 Bean，run 就按租户隔离（§5.2）。只有这一行：

   ```java
   @Bean
   TenantProvider allocationTenantProvider() {
       return TenantHelper::getTenantId;
   }
   ```

   不加也能跑：所有 run 落 `tenant_id=''`，谁都能看到——和别的表没开租户时一样。
8. 用若依代码生成器，对 `allocation_run` / `allocation_pool` 生成管理页面
9. 调用 `POST /allocation/preview` 验证一个池
10. 调用 `POST /allocation/runs` 跑全量，轮询 `GET /allocation/runs/{id}`
11. 与旧系统结果 `POST .../reconcile`

**验收标准**：第 9 步在 30 分钟内返回正确明细；第 11 步 `status=MATCH`。

---

## 8. 版本兼容承诺

| 项 | 承诺 |
|---|---|
| Spring Boot | Starter 在 4.2.0 上构建并验证。内核与 Spring 独立。 |
| JDK | 本分支内核和 CLI 为 8。Spring Boot Starter 和 REST 请使用 JDK 21 主线。 |
| MyBatis | 3.5.x；同时提供无持久化模式（纯内存） |
| 数据库 | MySQL 8.0.17+、PostgreSQL 15+、SQLite。CI 另验证 MySQL 8.4 与 PostgreSQL 15、18。 |
| 与 Go 版兼容 | `spec-v1` 语料下 L1 全绿、L2 在单阶段子集全绿 |
