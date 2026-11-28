# 行为语义规格 / Allocation Semantics Spec

> **本文件是唯一权威。** 代码与本文冲突时，以本文为准；需要改行为时，先改本文（PR 标题加 `[SEMANTICS]`），再改代码，再跑差分。
>
> 所有条目均从 Go 参考实现逐条提取，标注了源码位置。未经差分测试证实的条目标注为 `[待钉死]`。

版本：`spec-v1`（对应 Go 参考实现 `internal/engine` 于 2026-11-07 的行为）
适用精度：`precision ∈ [0,6]`
金额内部表示：`long`（缩放 10^precision 的最小货币单位），后端不限（long / BigInteger 中间值）

---

## 1. 数值域

### 1.1 文本解析（`ParseScaled`, model.go:108）

| 规则 | 值 |
|---|---|
| 允许精度 | `0..6` |
| 最大文本长度 | 128 字节（**trim 之后按字节计，不是字符**） |
| 前后空格 | 允许并 trim |
| 前导 `+` / `-` | 允许 |
| 尾部小数点 | 允许（`"1."` == 1） |
| 空串 | 拒绝 `empty decimal` |
| 小数位超过 precision | **拒绝**，不静默舍入 |
| 超出 int64 缩放后范围 | **拒绝**，不截断 |

必须逐条转成单元测试。特别地：`"1.230"` 在 precision=2 时**必须报错**，不能返回 1.23。

### 1.2 输出格式化（`Money`, model.go:161）

- 固定 p 位小数，无千分位，无科学计数法。
- `MinInt64` 必须正确格式化（不能先取绝对值再溢出）。
- 负数：`-0.01` 而不是 `0.-1`。

### 1.3 禁止

金额路径上出现 `double` / `float` / `Double` / `Float` 即为缺陷。`BigDecimal` 只允许出现在**边界**（请求解析、DB 映射、JSON 序列化），进入内核前必须转成 `long` 缩放整数。

---

## 2. 分摊算法（`Apportion`, model.go:210）

这是整个系统的语义核心。**必须逐行等价实现，不允许"优化算法"**。

```
输入: total (long), weights[] (long), identities[] (String), allowSigned (boolean)
前置: weights 非空; len(weights) == len(identities)

1. denom = Σ weights              // 无界整数，可能超过 long
2. 若任一 w < 0 且 !allowSigned   → 拒绝 "negative driver without explicit permission"
3. 若 denom <= 0                  → 拒绝 "driver denominator must be positive"
4. 对每个 i:
     num      = total × weights[i]        // 无界整数，禁止裸 long 相乘
     q, rem   = truncDivMod(num, denom)   // 向零截断（Go QuoRem 语义）
     vals[i]  = q
     rems[i]  = rem
     allocated += q                       // 溢出即失败
5. residual = total − allocated
6. 若 |residual| > n → 失败 "unexpected rounding residual"
7. order = indices 排序：
     若 residual > 0：按 rems 降序
     若 residual < 0：按 rems 升序
     相等时按 identities 升序（字节序）
8. 循环 i ∈ [0, |residual|)：
     ix = order[i mod n]
     vals[ix] += (residual > 0 ? +1 : −1)
9. 返回 vals
```

### 2.1 必须遵守的细节

- **截断方向**：向零截断，不是向下取整。负数场景下二者不同，这是移植第一大坑。
- **身份串**：调用方传入的是**目标完整坐标的规范化 JSON 键**（`["2026-01","P0","S0","Cost-A","CUR"]`，按 `dimensions` 声明顺序），不是成员名。因此平局裁决实际上是按维度顺序的字典序。
- **余数循环**：`|residual|` 可能大于 n 吗？不会超过 n（步骤 6 已断言），但循环仍按 `i mod n` 写出。
- **不允许**用 Kahan、不允许用先加后减的补偿法、不允许改变残余归属。历史数据的字节可复现性依赖于这个精确过程。

### 2.2 已实测的验收样例

| total | weights | 期望 |
|---|---|---|
| 100 (1.00) | 1,1,1 | 34,33,33（身份 A<B<C） |
| -100 | 1,1,1 | -34,-33,-33 |
| 1 (0.01) | 1,1,1 | 1,0,0 |
| 100 | 3,-1（allowSigned） | 150,-50 |
| MinInt64 | 1 | MinInt64 |
| 101 | 1,1,1 | 34,34,33 |

---

## 3. 池（pool）与分组

- 池 = 按 `stage.source.grouping` 聚合后的键。每个维度取值：
  - `AS_IS` → 保留原值
  - `TOTAL` → 折叠为单一成员（内部标记 `__POOL__`）
- 池内金额 = 该池所有输入行金额之和（**必须是精确整数累加，带溢出检查**）。
- 池的总和进入 `Apportion` 的第一个参数。

---

## 4. 阶段与路由

### 4.1 阶段类型（`Stage.Operation`）

| 值 | 语义 |
|---|---|
| `ALLOCATE`（默认） | 按 allocations 分摊 |
| `MERGE` | 按完整坐标合并；目标行 id 取**首条来源行**；写 lineage `MERGE` 边 |
| `PASS` | 原样透传 |
| `enabled=false` | 等价 PASS，但仍写成员证据 |

### 4.2 多输入路由

- `stage.inputs[]` 中每条边有 `share`（缩放 10^6）。
- 多个上游按 `share` 再分：同一条上游行会被 `Apportion` 按 share 切给多个下游。
- **优化不可改变语义**：单一 `share == 1`（1_000_000）且无非零行时可直接传递切片，但结果必须完全相同。

---

## 5. 候选目标与权重（`candidates`, run.go:471）

这一段最容易被"简化"掉，但它决定了财务结果。

```
对每个池:
  遍历该池的 driver 行:
    target = {}
    for d in dimensions:
      mode = stage.target[d].mode
      SOURCE:         若 driver 行提供了 d 且 != 池的 d → 该行丢弃
                      target[d] = 池的 d
      ELEMENT:        target[d] = 常量 value
      INCLUDE / INCLUDE_EXCLUDE: target[d] = driver 行的 d
    若 w < 0 且 policy != ALLOW_SIGNED → 失败
    按 target 的规范化键分组，权重累加（checkedAdd）
  候选键升序排序
  返回 (targets[], weights[], keys[])   // keys 同时作为 Apportion 的 identities
```

### 5.1 三个必须知道的行为

1. **重复 driver 行按目标坐标求和**，不是取最后一条，也不是取第一条。
   实测：权重 `1` 与 `2` 两行 → 分母 3，结果 60%/60%/... 而非 1/2 或 1/4。
2. **声明的目标缺 driver 权重 → 静默消失**，不报错。
   实测：规则 INCLUDE `S0,S1,S2`，driver 只有 `S0,S1` → 运行 PASS，金额 50/50 分给 S0/S1，S2 无行。
   这是**已知的财务风险**，Java 版必须额外提供 `targetCompleteness` 检查（见 §8.3），且默认开启告警。
3. **一个候选都没有** → 失败 `no eligible drivers`，整个运行 fail-closed。

---

### 5.2 从驱动数据确定目标成员

Java 规则支持 `"mode": "DRIVER"`。目标维度直接使用驱动行给出的非空成员，适合从当期 SKU、门店或成本中心数据自动确定目标。需要筛选时使用该分摊项的 `driver_filters`。同一坐标的驱动权重仍按既有规则累加，尾差平局仍按完整坐标裁决。

若金额数据集的每个直接消费阶段都是启用的分摊，且该维度都以 `TOTAL` 分组、由 `DRIVER` 生成且没有来源筛选，则金额 CSV 可省略该维度。例如分摊前还没有 SKU 的费用明细只需提供公司、期间和金额。

用于隔离业务池的维度使用 `AS_IS` 和 `SOURCE`。在 `SOURCE` 上设置 `"require_driver": true`，便要求每条参与规则的驱动都提供该维度并与来源池匹配。SKU 示例启用了公司和期间的严格匹配。

## 6. 来源未命中（source filter）

- 阶段 `source.filters` 不匹配的行**原样透传到下一阶段**（进入 emit 路径），不参与分摊。
- 也就是说：**钱不会丢，会带着原坐标继续往下走**。
- 必须在实现中断言：透传行的金额不做任何修改。

---

## 7. 守恒

每个池分摊结束必须满足：

```
stage.output == pool.total
```

否则整个运行失败（不是警告）。另外：

- `immutable_dimensions` 中的维度在分摊前后必须**逐成员相等**，否则失败。
- `conservation_keys` 同理。
- 全局：`grandTotal == 输入总额`，失败则 `status = FAILED`，**不发布任何结果**。

零值行：`amount == 0` 的目标行**不输出**（results.csv 中不存在该坐标）。

---

### 7.1 Java 服务试算

试算的输入金额取执行器累计的源金额，输出金额取最终阶段输出的合计。中间阶段的池对账仍逐池校验。
同一笔金额经过多个阶段时，试算总额只计一次。只经过 `PASS` 或 `MERGE` 的运行同样返回实际总额。

Java 调用者可以把同一个 `AllocationInput` 用于试算和提交。试算同步读取参与计算的金额数据集，
合计最多接受 `PreviewCommand.MAX_ROWS` 条原始金额记录。驱动数据经过相同的规则匹配与分摊执行路径。

### 7.2 CSV 输入与审计摘要

CSV 金额或驱动数据集一旦取得内容指纹，执行器使用同一条流解析并校验实际读到的字节。
已解析的 CSV 内容与原指纹不符时，运行以 `ALLOC_016` 失败，丢弃暂存证据，不发布结果。
取得指纹失败的文件不能在本次运行中补读另一份文件。带幂等键的提交如果无法取得所需 CSV 指纹，
在创建运行前返回 `ALLOC_013`。需要恢复时，用稳定的源文件和新的幂等键提交。

### 7.3 幂等与执行选项

同一幂等键要求相同的规则和输入，并要求 `retainResultLines` 与 `failOnMissingTarget` 一致。
前者决定明细是否保留，后者决定缺失目标的处理方式。改变任一项会返回 `ALLOC_005`。
`workers` 与 `maxRowsInMemory` 只改变运行资源，仍可重放同一运行。
历史请求摘要延续默认选项的重放契约。旧记录没有保存实际选项，详见接入指南的兼容说明。

Java 内存输入和自定义输入的请求摘要使用带长度的字段编码。坐标中的换行、逗号或等号是业务数据，
不会被当成另一条金额记录，驱动数据集与权重字段也分别识别。CSV 的历史摘要仍可重放。
升级前使用旧编码的 Java 内存或自定义输入记录可通过原 runId 查询。用历史幂等键提交时返回 `ALLOC_005`，
因为旧摘要无法证明请求内容相同。以新键提交可以生成采用新编码的运行。

### 7.4 正式运行的终态与发布

内置 JDBC 仓储分批暂存证据。最后一批证据和 `PUBLISHED` 状态通过同一 JDBC 连接提交。
发布失败时回滚最后一批，并清理先前暂存的批次。清理必须保留已经发布的运行。
提交回执丢失时，如果能够确认仓储中的终态与本次拟发布的记录一致，则按发布成功处理。
内置内存仓储也只允许未结束的运行发布。已经到达终态的记录不接受覆盖。

已接收的任务在启动、打开证据或执行时遇到异常，仓储可写时记为 `FAILED`。关闭服务后拒绝新的任务。
关闭与派发重叠、且运行已经登记时，保留该运行标识并记录 `FAILED`（`ALLOC_017`）。此前已受理取消的运行
记录为 `CANCELLED`。已经派发的任务继续执行。
若仓储不可写，异常写入日志，遗留的非终态记录由单实例恢复流程处理。

### 7.5 取消与发布的先后顺序

同一运行只接受一次取消。请求必须来自有权查看该运行的调用方，并且由接收请求的进程执行。
取消与进入终态处理互斥。若取消先被受理，已计算的池也不能发布，包括最后一个池或最后一批结束的情况。
若运行先进入发布或失败处理，取消返回 `false`。已受理的取消在仓储可写时记录为 `CANCELLED`。

### 7.6 已发布结果与对账

公开结果页按该运行实际保存的结果行编号，从第 1 页开始。证据存储序号可能不连续，结果全量扫描必须使用真实游标或按行偏移。超出最后一页返回空列表，页码乘页长使用 `long`。

对账报告以运行、完整参考内容摘要、以最小单位表示的容差、重复行处理策略及报告格式版本识别。计算报告所用的数据与摘要来自同一次读取。同一口径的并发报告共享完整结果文件，不同口径的报告独立发布。

### 7.7 尾差解释

试算和正式运行在结算时记录非零输出所对应的排名与尾差归属。排名以该次分配的全部有效候选为准，包括最终金额为零的候选。历史账本缺少完整候选或排名时，返回 `remainderRank=-1`，由实际分配金额与精确截断商之差判断是否收到了尾差。CSV 字段、分摊金额及输出顺序不变。

### 7.8 Spring 仓储选择

`AUTO` 在无数据源时使用内存，存在数据源时需要能够唯一选中一个。若要求 JDBC，则缺少数据源或选择模糊时启动失败。宿主可按 Bean 名指定数据源，或显式启用内存仓储。自定义仓储继续优先生效。

## 8. 错误契约

### 8.1 错误必须携带上下文

最小集合：`stage.id`、`allocation.id`、`poolKey`、原始错误。缺任何一项都算实现不完整。

### 8.2 失败必须 fail-closed

任何错误 → 不产生 `results.csv`、不产生 evidence、运行状态 `FAILED`。禁止"部分成功"。

### 8.3 Java 版必须新增的检查（Go 版没有）

| 检查 | 理由 | 默认 |
|---|---|---|
| `targetCompleteness` | 声明目标缺权重被静默丢弃（§5.1.2） | 开启，`WARN`；可配 `BLOCK` |
| `driverCoverage` | 某池完全没有候选 | 已有（`no eligible drivers`） |
| `duplicateDriverRows` | 重复行被求和，通常是导出 bug | 开启，计数上报 |
| `residualAudit` | 每池残余绝对值分布 | 开启，指标上报 |

这些是**纯增量**检查，不改变任何金额；必须可关闭以保持与 Go 结果一致。

---

## 9. 输出契约（用于差分）

| 文件 | 说明 |
|---|---|
| `results.csv` | **带 UTF-8 BOM**；列 = `terminal_stage, row_id, <dimensions...>, amount`；amount 固定 p 位小数 |
| `ledger.csv` | 每池每目标：stage, rule, pool, target, target_row_id, pool_amount, share_amount, driver_weight, driver_denominator, allocated_amount |
| `source_to_pool.csv` | 来源行 → 池的映射与金额 |
| `lineage_links.csv` | 父子行关系 |
| `reconciliation.csv` | 池级守恒证据 |
| `run_summary.json` | 输入/输出总额、池数、行数、status、输入 SHA-256、规则 SHA-256 |

### 9.1 行序

`results.csv` 的行序**不是全局排序**，而是"输入顺序 + 池排序 + 阶段推进"的自然结果 `[待钉死]`。
因此差分测试分两级：

- **L1 语义级**：两侧按完整坐标排序后比对（含金额、行数）。这是财务正确性的门槛。
- **L2 字节级**：仅对单阶段、无重复坐标的语料要求逐字节一致（含 BOM、引号、行序）。

Java 版不追求复刻 Go 的行序；追求的是 L1 全绿 + L2 在子集上成立。

---

## 10. 待钉死清单（差分测试负责）

| 编号 | 待确认 | 由谁钉死 |
|---|---|---|
| T1 | `results.csv` 行序规则 | 单阶段语料 L2 |
| T2 | CSV 引号/转义规则是否等同 RFC4180 | 含逗号/引号维度值的语料 |
| T3 | `MERGE` 后同一坐标多行 id 的取值 | 多输入 MERGE 语料 |
| T4 | 多阶段下 terminal_stage 的赋值 | 三阶段语料 |
| T5 | 空字符串维度成员的处理 | 含空成员语料 |
| T6 | 极多维度（30 个）时的键序 | 宽表语料 |

**规则：T1–T6 未全部转成自动化测试之前，不允许合并任何金额相关代码。**
