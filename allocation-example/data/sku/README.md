# 接入企业 SKU 分摊

用 [sku-overhead.json](sku-overhead.json) 把每家公司每个月的待分摊费用按权重分给 SKU。公司和月份始终保留，并要求权重表也提供这两列。相同 SKU 可以出现在不同公司或月份。

| 输入 | 必填字段 | 说明 |
| --- | --- | --- |
| [costs.csv](costs.csv) | `company,period,amount` | 待分摊金额。推荐提供稳定且唯一的 `row_id`，用于追溯凭证。 |
| [sku-weights.csv](sku-weights.csv) | `company,period,sku,weight` | 每期 SKU 及其权重。可映射销量、销售额、工时或独立系数。重复坐标的权重会相加。 |

金额传十进制字符串，样例精度为两位。每个非零费用池需要可用的正权重。权重缺失或公司、期间不匹配时，运行失败并保留失败状态。

## 用 CSV 跑第一批

在仓库根目录执行。

```bash
mvn -pl allocation-kernel -am package -DskipTests
java -jar allocation-kernel/target/allocation-kernel-java8-1.0.0-SNAPSHOT.jar validate allocation-example/data/sku/sku-overhead.json
java -jar allocation-kernel/target/allocation-kernel-java8-1.0.0-SNAPSHOT.jar run allocation-example/data/sku/sku-overhead.json target/sku-demo
```

查看 `target/sku-demo/results.csv` 和 [独立参考金额](expected.csv)。示例中，ACME 一月 100.00 元以 1:2 分成 33.33 和 66.67，二月的 0.01 元按完整目标坐标分给 SKU-C。NORTH 一月的 12.50 元留在自己的费用池。再次从 CLI 运行时给新的输出目录。

接入自己的数据时复制规则和两张 CSV，替换两张表的数据。仓库已经保有销量或工时字段的系统，只需将其作为 `weight` 输出。若还需按仓库或渠道分组，把该维度加进规则和两张输入表，并在规则中设置 `AS_IS`、`SOURCE` 和 `require_driver`。门店、项目等目标也可用 `DRIVER` 模式。

## 在现有 Java 或 Spring 应用提交

使用 Maven 依赖 `io.allocation:allocation-kernel-java8:1.0.0-SNAPSHOT`。以 `new DirectoryRuleResolver(ruleDir)` 从目录加载规则，并在应用生命周期内复用 `DefaultAllocationTemplate`。已经使用 Spring 的宿主可将这两个对象注册为 Bean，在停机时调用模板的 `close()`。下例假设宿主已将两张业务表映射成上表列名的 `List<Map<String, String>>`。

```java
import io.allocation.kernel.exec.InMemoryInput;
import io.allocation.kernel.service.*;
import io.allocation.kernel.spec.AllocationSpec;
import io.allocation.kernel.spec.SpecCodec;

AllocationSpec spec = SpecCodec.parse(rules.require("sku-overhead").json());
InMemoryInput input = InMemoryInput.builder(spec)
        .amounts("costs", costs)
        .drivers("sku-weights", "weight", skuWeights)
        .build();

Preview preview = allocation.preview(PreviewCommand.builder()
        .ruleCode("sku-overhead").input(input).explain(true).build());
AllocationTemplate.SubmitResult submitted = allocation.submit(RunCommand.builder()
        .ruleCode("sku-overhead").source(new AmountSource.Custom(input))
        .idempotencyKey(batchKey).build());
```

将 `batchKey` 绑定到业务批次与结算版本。相同快照重试返回原运行，修改金额或权重后要使用新的批次版本。正式环境使用 JDBC 仓储，幂等记录和运行历史跨重启保存。大批次优先使用异步提交与流式 `AllocationInput`。参见 [API 指南](../../../docs/API.md)。
