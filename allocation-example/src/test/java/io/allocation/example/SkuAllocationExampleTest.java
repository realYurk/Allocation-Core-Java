package io.allocation.example;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.exec.InMemoryInput;
import io.allocation.kernel.service.AmountSource;
import io.allocation.kernel.service.DefaultAllocationTemplate;
import io.allocation.kernel.service.DirectoryRuleResolver;
import io.allocation.kernel.service.InMemoryRunRepository;
import io.allocation.kernel.service.PreviewCommand;
import io.allocation.kernel.service.ReconcileCommand;
import io.allocation.kernel.service.RunCommand;
import io.allocation.kernel.spec.SpecCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkuAllocationExampleTest {

    private static final Path SAMPLE = Path.of("data", "sku");
    private static final String RULE = "sku-overhead";

    @Test
    void csvSampleMatchesTheIndependentCompanyAndPeriodResults(@TempDir Path work) {
        var resolver = new DirectoryRuleResolver(SAMPLE);
        try (var engine = new DefaultAllocationTemplate(new InMemoryRunRepository(), resolver, work)) {
            var command = RunCommand.builder().ruleCode(RULE).source(new AmountSource.Csv(SAMPLE))
                    .idempotencyKey("overhead-close:2026-01-and-02").build();
            var first = engine.submit(command);
            var result = engine.await(first.runId(), Duration.ofSeconds(10));
            assertTrue(result.conservation().balanced());
            assertEquals("112.51", result.conservation().output().format());
            var summary = engine.reconcile(
                    new ReconcileCommand(first.runId(), SAMPLE.resolve("expected.csv"), null, null)).summary();
            assertEquals("MATCH", summary.status());
            assertEquals(4, summary.matched());

            var step = engine.explain(first.runId(),
                    Map.of("company", "ACME", "period", "2026-02", "sku", "SKU-C")).steps().getFirst();
            assertEquals(0, step.remainderRank());
            assertTrue(step.gotResidual());
            assertEquals("0.01", step.allocatedAmount().format());

            var retry = engine.submit(command);
            assertEquals(first.runId(), retry.runId());
            assertTrue(retry.idempotentReplay());
        }
    }

    @Test
    void javaHostCanOnboardNewSkuWithoutEditingTheRule(@TempDir Path work) {
        var resolver = new DirectoryRuleResolver(SAMPLE);
        var spec = SpecCodec.parse(resolver.require(RULE).json());
        var costs = List.of(Map.of("company", "ACME", "period", "2026-02",
                "amount", "0.01", "row_id", "bill-17"));
        var weights = List.of(driver("SKU-NEW"), driver("SKU-Z"));
        var input = InMemoryInput.builder(spec).amounts("costs", costs)
                .drivers("sku-weights", "weight", weights).build();
        try (var engine = new DefaultAllocationTemplate(new InMemoryRunRepository(), resolver, work)) {
            var preview = engine.preview(PreviewCommand.builder().ruleCode(RULE).input(input).explain(true).build());
            var line = preview.lines().getFirst();
            assertEquals(1, preview.lines().size());
            assertEquals("SKU-NEW", line.coord().get("sku"));
            assertEquals("0.01", line.amount().format());
            assertTrue(line.trace().gotResidual());
            assertEquals(0, line.trace().remainderRank());
            assertEquals(2_000_000L, line.trace().denominator());

            var command = RunCommand.builder().ruleCode(RULE).source(new AmountSource.Custom(input))
                    .idempotencyKey("bill-17:allocation-v1").build();
            var submitted = engine.submit(command);
            assertFalse(submitted.idempotentReplay());
            assertEquals(preview.lines(), engine.await(submitted.runId(), Duration.ofSeconds(10)).lines());

            var missingCompany = InMemoryInput.builder(spec).amounts("costs", costs)
                    .drivers("sku-weights", "weight", List.of(
                            Map.of("period", "2026-02", "sku", "SKU-NEW", "weight", "1")))
                    .build();
            var error = assertThrows(AllocationException.class, () -> engine.preview(
                    PreviewCommand.builder().ruleCode(RULE).input(missingCompany).build()));
            assertEquals(ErrorCode.RULE_INVALID, error.code());
            assertTrue(error.getMessage().contains("company"));
        }
    }

    private static Map<String, String> driver(String sku) {
        return Map.of("company", "ACME", "period", "2026-02", "sku", sku, "weight", "1");
    }
}
