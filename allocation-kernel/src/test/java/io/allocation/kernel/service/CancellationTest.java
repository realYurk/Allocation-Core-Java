package io.allocation.kernel.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stopping a run, and the two things a stop must not do.
 *
 * <p>It must not publish, because a half-computed result set is indistinguishable from a complete one to
 * whoever reads it next. And it must not pretend to succeed when it cannot: a run this process does not
 * own returns {@code false} rather than a cheerful {@code true} followed by nothing happening.
 *
 * <p>The run is stopped at a known point rather than by racing it — see {@link BlockingRepository}. The
 * stop order lands inside pool 1 of 2, so the boundary that has to honour it is the next one.
 */
class CancellationTest {

    private static final String RULE = TwoPoolRule.JSON;

    @TempDir
    Path directory;

    @BeforeEach
    void setUp() throws IOException {
        Files.writeString(directory.resolve("rule.json"), RULE, StandardCharsets.UTF_8);
        // Two pools, so there is a boundary after the one that gets blocked.
        Files.writeString(directory.resolve("amounts.csv"),
                "plant,account,amount\nP1,SRC,100.00\nP2,SRC,200.00\n", StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("drivers.csv"),
                "plant,account,weight\nP1,A1,1\nP1,A2,1\nP2,A1,1\nP2,A2,1\n", StandardCharsets.UTF_8);
    }

    @Test
    void cancelStopsTheRunAndPublishesNothing() {
        BlockingRepository repository = BlockingRepository.blockOnPool(1);
        DefaultAllocationTemplate template = new DefaultAllocationTemplate(repository,
                new DirectoryRuleResolver(directory), directory.resolve("work"));
        try {
            AllocationTemplate.SubmitResult submitted = template.submit(RunCommand.builder()
                    .ruleCode("rule")
                    .source(new AmountSource.Csv(directory))
                    .options(new RunCommand.Options(1, true, false))
                    .build());

            assertTrue(repository.awaitReached(), "the run never reached its evidence writer");
            assertTrue(template.cancel(submitted.runId()), "a running run must accept a stop order");
            repository.release();

            RunRepository.RunRecord record = waitForTerminal(repository, submitted.runId());
            assertEquals(RunRepository.Status.CANCELLED, record.status());
            assertNull(record.failureCode(), "a cancellation is not a failure");
            assertEquals(0, repository.resultCount(submitted.runId()), "a cancelled run must publish nothing");
        } finally {
            template.close();
        }
    }

    @Test
    void cancellingAFinishedRunIsRefused() {
        InMemoryRunRepository repository = new InMemoryRunRepository();
        DefaultAllocationTemplate template = new DefaultAllocationTemplate(repository,
                new DirectoryRuleResolver(directory), directory.resolve("work"));
        try {
            AllocationTemplate.SubmitResult submitted = template.submit(RunCommand.builder()
                    .ruleCode("rule")
                    .source(new AmountSource.Csv(directory))
                    .build());
            template.await(submitted.runId(), Duration.ofSeconds(10));

            assertFalse(template.cancel(submitted.runId()));
            assertEquals(RunRepository.Status.PUBLISHED,
                    repository.find(submitted.runId()).orElseThrow().status());
        } finally {
            template.close();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void cancellationInTheLastPoolPreventsPublication(int workers) {
        var repository = BlockingRepository.blockOnPool(2);
        try (var template = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(directory),
                directory.resolve("work"))) {
            String runId = submit(template, workers);
            try {
                assertTrue(repository.awaitReached(), "the last pool did not reach the writer");
                assertTrue(template.cancel(runId));
                assertFalse(template.cancel(runId), "the same cancellation is accepted only once");
            } finally {
                repository.release();
            }
            assertEquals(RunRepository.Status.CANCELLED, waitForTerminal(repository, runId).status());
            assertTrue(repository.pools(runId).isEmpty());
            assertTrue(repository.lines(runId).isEmpty());
            assertEquals(0, repository.resultCount(runId));
        }
    }

    @Test
    void cancellationIsRefusedOnceEvidenceCommitBegins() {
        var repository = BlockingRepository.blockOnCommit();
        try (var template = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(directory),
                directory.resolve("work"))) {
            String runId = submit(template, 1);
            try {
                assertTrue(repository.awaitReached(), "the evidence commit did not begin");
                assertEquals(RunRepository.Status.RUNNING, template.status(runId).status());
                assertFalse(template.cancel(runId));
            } finally {
                repository.release();
            }
            assertEquals(RunRepository.Status.PUBLISHED, template.await(runId, Duration.ofSeconds(10)).status());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherTenantCannotCancelAnActiveRun(boolean jdbc) throws IOException, SQLException {
        var tenant = new AtomicReference<>("owner");
        RunRepository storage = jdbc
                ? new JdbcRunRepository(SchemaFixture.freshDatabase(directory), tenant::get)
                : new InMemoryRunRepository(tenant::get);
        var repository = BlockingRepository.blockOnPool(1, storage);
        try (var template = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(directory),
                directory.resolve("work"))) {
            String runId = submit(template, 1);
            try {
                assertTrue(repository.awaitReached(), "the worker did not reach the first pool");
                tenant.set("other-tenant");
                assertFalse(template.cancel(runId));
                tenant.set("owner");
                assertTrue(template.cancel(runId));
            } finally {
                repository.release();
            }
            assertEquals(RunRepository.Status.CANCELLED, waitForTerminal(repository, runId).status());
        }
    }

    @Test
    void cancellationAcceptedBeforeShutdownSurvivesDispatchRejection() {
        var repository = new InMemoryRunRepository();
        var engine = new AtomicReference<DefaultAllocationTemplate>();
        var accepted = new AtomicBoolean();
        AllocationListener listener = event -> {
            if (event instanceof AllocationListener.Submitted submitted) {
                accepted.set(engine.get().cancel(submitted.runId()));
                engine.get().close();
            }
        };
        try (var template = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(directory),
                directory.resolve("work"), 1, listener)) {
            engine.set(template);
            var receipt = template.submit(new RunCommand("rule", new AmountSource.Csv(directory), null,
                    RunCommand.Options.defaults()));
            assertTrue(accepted.get());
            assertEquals(RunRepository.Status.CANCELLED, receipt.status());
            assertEquals(RunRepository.Status.CANCELLED, template.status(receipt.runId()).status());
            assertEquals(0, repository.resultCount(receipt.runId()));
        }
    }

    @Test
    void cancellingAnUnknownRunIsRefused() {
        DefaultAllocationTemplate template = new DefaultAllocationTemplate(new InMemoryRunRepository(),
                new DirectoryRuleResolver(directory), directory.resolve("work"));
        try {
            assertFalse(template.cancel("01NOTARUN"));
        } finally {
            template.close();
        }
    }

    private String submit(DefaultAllocationTemplate template, int workers) {
        return template.submit(new RunCommand("rule", new AmountSource.Csv(directory), null,
                new RunCommand.Options(workers, true, false))).runId();
    }

    private static RunRepository.RunRecord waitForTerminal(RunRepository repository, String runId) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            RunRepository.RunRecord record = repository.find(runId).orElseThrow();
            if (record.status().terminal()) {
                return record;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("run " + runId + " did not finish");
    }
}
