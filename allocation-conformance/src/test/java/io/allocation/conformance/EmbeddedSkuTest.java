package io.allocation.conformance;

import io.allocation.kernel.exec.RunSink;
import io.allocation.kernel.service.AllocationListener;
import io.allocation.kernel.service.AllocationTemplate;
import io.allocation.kernel.service.AmountSource;
import io.allocation.kernel.service.DefaultAllocationTemplate;
import io.allocation.kernel.service.DirectoryRuleResolver;
import io.allocation.kernel.service.InMemoryRunRepository;
import io.allocation.kernel.service.JdbcRunRepository;
import io.allocation.kernel.service.RunCommand;
import io.allocation.kernel.service.RunRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmbeddedSkuTest {

    @Test
    void consecutiveRunsInheritTheirOwnHostThreadContext(@TempDir Path work) throws Exception {
        Path data = Paths.get("..", "allocation-example", "data", "sku");
        InheritableThreadLocal<String> caller = new InheritableThreadLocal<>();
        AtomicReference<String> observed = new AtomicReference<>();
        AtomicReference<Thread> runThread = new AtomicReference<>();
        AllocationListener listener = event -> {
            if (event instanceof AllocationListener.Started) {
                observed.set(caller.get());
                runThread.set(Thread.currentThread());
            }
        };
        RunCommand command = RunCommand.builder().ruleCode("sku-overhead").source(new AmountSource.Csv(data)).build();
        try (DefaultAllocationTemplate allocation = new DefaultAllocationTemplate(
                new InMemoryRunRepository(), new DirectoryRuleResolver(data), work, 1, listener)) {
            for (String tenant : Arrays.asList("acme", "north")) {
                caller.set(tenant);
                AllocationTemplate.SubmitResult run = allocation.submit(command);
                assertEquals(RunRepository.Status.PUBLISHED, allocation.await(run.runId(), Duration.ofSeconds(15)).status());
                Thread worker = runThread.get();
                worker.join(5_000);
                assertFalse(worker.isAlive());
                assertEquals(tenant, observed.get());
            }
        } finally {
            caller.remove();
        }
    }

    @Test
    void allocatesSkuAndReplaysTheSamePublishedJdbcEvidenceAfterRestart(@TempDir Path work) throws Exception {
        SQLiteDataSource database = new SQLiteDataSource();
        database.setUrl("jdbc:sqlite:" + work.resolve("allocation.db"));
        Path schema = Paths.get("..", "ddl", "allocation-sqlite.sql");
        try (Connection connection = database.getConnection(); Statement statement = connection.createStatement()) {
            String sql = Files.readAllLines(schema, StandardCharsets.UTF_8).stream()
                    .filter(line -> !line.trim().startsWith("--")).collect(Collectors.joining("\n"));
            for (String command : sql.split(";")) {
                if (!command.trim().isEmpty()) {
                    statement.execute(command);
                }
            }
        }

        Path data = Paths.get("..", "allocation-example", "data", "sku");
        DirectoryRuleResolver rules = new DirectoryRuleResolver(data);
        RunCommand command = RunCommand.builder().ruleCode("sku-overhead")
                .source(new AmountSource.Csv(data)).idempotencyKey("sku-settlement-1").build();
        JdbcRunRepository repository = new JdbcRunRepository(database, () -> "sku-tenant", true);
        String runId;
        try (DefaultAllocationTemplate allocation = new DefaultAllocationTemplate(repository, rules, work)) {
            AllocationTemplate.SubmitResult submitted = allocation.submit(command);
            assertFalse(submitted.idempotentReplay());
            runId = submitted.runId();
            assertEquals(RunRepository.Status.PUBLISHED, allocation.await(runId, Duration.ofSeconds(15)).status());
        }

        JdbcRunRepository reopened = new JdbcRunRepository(database, () -> "sku-tenant");
        try (DefaultAllocationTemplate allocation = new DefaultAllocationTemplate(reopened, rules, work)) {
            AllocationTemplate.SubmitResult replay = allocation.submit(command);
            assertTrue(replay.idempotentReplay());
            assertEquals(runId, replay.runId());
            List<RunSink.ResultLine> rows = reopened.results(runId, 0, 8);
            assertEquals(Arrays.asList(1L, 1_250L, 3_333L, 6_667L), rows.stream()
                    .map(RunSink.ResultLine::amount).sorted().collect(Collectors.toList()));
            assertEquals(JdbcRunRepository.ProvenanceCaptureStatus.CAPTURED, reopened.provenanceCaptureStatus(runId));
            RunSink.ResultLine first = rows.get(0);
            RunSink.LedgerLine decision = reopened.ledgerForTargetRow(runId, first.rowId(), 0, 1).rows().get(0);
            assertEquals(first.amount(), decision.allocatedAmount());
            assertFalse(reopened.membershipsForPool(runId, decision.stage(), decision.pool(), 0, 1).rows().isEmpty());
        }
    }
}
