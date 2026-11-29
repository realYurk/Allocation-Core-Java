package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.coord.Coord;
import io.allocation.kernel.exec.AllocationInput;
import io.allocation.kernel.exec.DriverRow;
import io.allocation.kernel.exec.InMemoryInput;
import io.allocation.kernel.exec.PreviewLimits;
import io.allocation.kernel.exec.Row;
import io.allocation.kernel.io.Digests;
import io.allocation.kernel.reconcile.Reconciler;
import io.allocation.kernel.spec.SpecCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the service layer the way a host application would: by rule code, with rows in hand.
 *
 * <p>The rule below is intentionally the smallest one that still allocates (one pool, two targets,
 * equal weights), so an assertion failure points at the service rather than at the planner.
 */
class DefaultAllocationTemplateTest {

    private static final String RULE = """
            {
              "schema": "allocation-ir/2.0",
              "rounding_policy": "LARGEST_REMAINDER_IDENTITY",
              "name": "service test",
              "precision": 2,
              "dimensions": ["plant", "account"],
              "immutable_dimensions": [],
              "hierarchies": {},
              "datasets": {
                "amounts": {"amounts": "amounts.csv"},
                "drivers": {"drivers": "drivers.csv"}
              },
              "stages": [
                {
                  "id": "st1",
                  "inputs": [{"from": "amounts", "share": "1"}],
                  "source": {"grouping": {"plant": "AS_IS", "account": "TOTAL"}, "filters": {}},
                  "target": {"plant": {"mode": "SOURCE"}, "account": {"mode": "INCLUDE", "include": ["A1", "A2"]}},
                  "conservation_keys": ["plant"],
                  "allocations": [
                    {"id": "r1", "share": "1", "driver_dataset": "drivers", "weight_field": "weight"}
                  ]
                }
              ]
            }
            """;

    @TempDir
    Path directory;

    private InMemoryRunRepository repository;
    private DefaultAllocationTemplate template;

    @BeforeEach
    void setUp() throws IOException {
        Files.writeString(directory.resolve("rule.json"), RULE, StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("weighted.json"), RULE
                .replace("\"name\": \"service test\"", "\"name\": \"weighted test\"")
                .replace("\"drivers.csv\"", "\"drivers2.csv\""), StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("amounts.csv"), "plant,account,amount\nP1,SRC,100.00\n",
                StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("drivers.csv"), "plant,account,weight\nP1,A1,1\nP1,A2,1\n",
                StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("drivers2.csv"), "plant,account,weight\nP1,A1,1\nP1,A2,2\n",
                StandardCharsets.UTF_8);
        repository = new InMemoryRunRepository();
        template = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(directory),
                directory.resolve("work"));
    }

    @AfterEach
    void tearDown() {
        template.close();
    }

    private static AmountRow row(String plant, String account, String amount) {
        return new AmountRow(Map.of("plant", plant, "account", account), Money.parse(amount, 2));
    }

    private Preview preview(String amount) {
        return template.preview(PreviewCommand.builder()
                .ruleCode("rule")
                .rows(List.of(row("P1", "SRC", amount)))
                .explain(true)
                .build());
    }

    @Test
    void previewSplitsEvenlyAndConserves() {
        Preview preview = preview("100.00");

        assertEquals(2, preview.lines().size());
        assertEquals(List.of("50.00", "50.00"),
                preview.lines().stream().map(line -> line.amount().format()).toList());
        assertTrue(preview.conservation().balanced());
        assertEquals("100.00", preview.conservation().input().format());
        assertEquals("100.00", preview.conservation().output().format());
        assertEquals(List.of("A1", "A2"),
                preview.lines().stream().map(line -> line.coord().get("account")).toList());
    }

    @Test
    void previewExplainsWeightDenominatorAndRank() {
        Preview preview = preview("100.00");

        Preview.ShareTrace trace = preview.lines().get(0).trace();
        assertNotNull(trace);
        assertEquals("100.00", trace.poolAmount().format());
        assertEquals(1_000_000L, trace.weight());
        assertEquals(2_000_000L, trace.denominator());
        assertEquals(0, trace.remainderRank());
        assertFalse(trace.gotResidual());
        assertEquals(1, preview.lines().get(1).trace().remainderRank());
    }

    @Test
    void previewMarksTheResidualRecipient() {
        // Weighted 1:2 over 100.00 gives 33.333... and 66.666..., so one cent is settled by largest
        // remainder and lands on the second target.
        Preview preview = template.preview(PreviewCommand.builder()
                .ruleCode("weighted")
                .rows(List.of(row("P1", "SRC", "100.00")))
                .explain(true)
                .build());

        assertEquals(List.of("33.33", "66.67"),
                preview.lines().stream().map(line -> line.amount().format()).toList());
        assertFalse(preview.lines().get(0).trace().gotResidual());
        assertTrue(preview.lines().get(1).trace().gotResidual());
        assertEquals(0, preview.lines().get(1).trace().remainderRank());
    }

    @Test
    void previewWithoutExplainOmitsTheTrace() {
        Preview preview = template.preview(PreviewCommand.builder()
                .ruleCode("rule")
                .rows(List.of(row("P1", "SRC", "100.00")))
                .build());

        assertNull(preview.lines().get(0).trace());
    }

    @Test
    void previewRejectsAnUnknownDimensionInARow() {
        AllocationException e = assertThrows(AllocationException.class, () -> template.preview(
                PreviewCommand.builder().ruleCode("rule")
                        .rows(List.of(new AmountRow(Map.of("plant", "P1"), Money.parse("1.00", 2))))
                        .build()));

        assertEquals(ErrorCode.RULE_INVALID, e.code());
        assertTrue(e.getMessage().contains("account"), e.getMessage());
    }

    @Test
    void previewRejectsTooManyRows() {
        List<AmountRow> rows = new java.util.ArrayList<>();
        for (int i = 0; i <= PreviewCommand.MAX_ROWS; i++) {
            rows.add(row("P1", "SRC", "1.00"));
        }

        AllocationException e = assertThrows(AllocationException.class, () -> template.preview(
                PreviewCommand.builder().ruleCode("rule").rows(rows).build()));

        assertEquals(ErrorCode.REQUEST_TOO_LARGE, e.code());
    }

    @Test
    void previewStopsStreamingDriversAtTheLimit() throws IOException {
        // The invalid third row would fail CSV parsing if the driver file were loaded as a list.
        Files.writeString(directory.resolve("drivers.csv"), "plant,account,weight\nP1,A1,1\nP1,A2,1\nP1,A3,bad\n");
        try (var limited = limitedTemplate(new DirectoryRuleResolver(directory), new PreviewLimits(10, 1, 10, 20, 1))) {
            var error = assertThrows(AllocationException.class, () -> limited.preview(previewOf("100.00", true)));
            assertEquals(ErrorCode.REQUEST_TOO_LARGE, error.code());
            assertTrue(error.detail().contains("driver rows"));
        }
    }

    @Test
    void previewLimitsBothDriverIndexingAndPoolCandidateScans() {
        try (var limited = limitedTemplate(new DirectoryRuleResolver(directory), new PreviewLimits(10, 2, 10, 3, 1))) {
            var error = assertThrows(AllocationException.class, () -> limited.preview(previewOf("0.01", false)));
            assertEquals(ErrorCode.REQUEST_TOO_LARGE, error.code());
            assertTrue(error.detail().contains("driver evaluations"));
        }
    }

    @Test
    void previewFanoutBudgetDoesNotLimitThePublishedRun() {
        try (var limited = limitedTemplate(new DirectoryRuleResolver(directory), new PreviewLimits(10, 2, 1, 20, 1))) {
            for (boolean explain : List.of(false, true)) {
                var error = assertThrows(AllocationException.class,
                        () -> limited.preview(previewOf("100.00", explain)));
                assertEquals(ErrorCode.REQUEST_TOO_LARGE, error.code());
                assertTrue(error.detail().contains("stage output rows"));
            }
            var run = limited.submit(RunCommand.builder().ruleCode("rule")
                    .source(new AmountSource.Csv(directory)).idempotencyKey("preview-limit-batch").build());
            var published = limited.await(run.runId(), Duration.ofSeconds(10));
            assertEquals(2, published.total());
            assertEquals("100.00", published.conservation().output().format());
            var smaller = limited.preview(previewOf("0.01", true));
            assertEquals(1, smaller.lines().size());
            assertEquals("0.01", smaller.conservation().output().format());
            assertTrue(smaller.lines().getFirst().trace().gotResidual());
        }
    }

    @Test
    void previewBoundsRoutedRowsBeforeAStageCanCoalesceThem() {
        try (var limited = limitedTemplate(new DirectoryRuleResolver(directory), new PreviewLimits(10, 2, 1, 20, 1))) {
            var command = PreviewCommand.builder().ruleCode("rule")
                    .rows(List.of(row("P1", "SRC", "0.01"), row("P1", "SRC", "0.01"))).build();
            var error = assertThrows(AllocationException.class, () -> limited.preview(command));
            assertEquals(ErrorCode.REQUEST_TOO_LARGE, error.code());
            assertTrue(error.detail().contains("routed rows"));
        }
    }

    @Test
    void previewRejectsConcurrentWorkAndReleasesItsPermit() throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        RuleResolver resolver = code -> {
            entered.countDown();
            try {
                assertTrue(resume.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return Optional.of(RuleResolver.RuleDocument.fromJson(code, RULE, directory));
        };
        try (var limited = limitedTemplate(resolver, new PreviewLimits(10, 2, 10, 20, 1));
             var caller = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = caller.submit(() -> limited.preview(previewOf("100.00", false)));
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                var error = assertThrows(AllocationException.class, () -> limited.preview(previewOf("100.00", false)));
                assertEquals(ErrorCode.REQUEST_TOO_LARGE, error.code());
                assertTrue(error.detail().contains("concurrency"));
            } finally {
                resume.countDown();
            }
            assertEquals(2, first.get(10, TimeUnit.SECONDS).lines().size());
            assertEquals(2, limited.preview(previewOf("100.00", false)).lines().size());
        }
    }

    private DefaultAllocationTemplate limitedTemplate(RuleResolver resolver, PreviewLimits limits) {
        return new DefaultAllocationTemplate(repository, resolver, directory.resolve("work"), 4,
                AllocationListener.noop(), limits);
    }

    private static PreviewCommand previewOf(String amount, boolean explain) {
        return PreviewCommand.builder().ruleCode("rule").rows(List.of(row("P1", "SRC", amount)))
                .explain(explain).build();
    }

    @Test
    void customPreviewAndIdempotentRunUseTheSameInMemoryWeights() {
        var rule = RuleResolver.RuleDocument.fromJson("embedded", RULE, directory);
        try (var embedded = new DefaultAllocationTemplate(new InMemoryRunRepository(),
                code -> "embedded".equals(code) ? Optional.of(rule) : Optional.empty(), directory.resolve("work"))) {
            InMemoryInput input = weightedInput("2");
            Preview preview = embedded.preview(PreviewCommand.builder().ruleCode("embedded")
                    .input(input).explain(true).build());
            assertEquals(List.of("33.33", "66.67"),
                    preview.lines().stream().map(line -> line.amount().format()).toList());

            var first = embedded.submit(embeddedRun(input));
            embedded.await(first.runId(), Duration.ofSeconds(5));
            RunResult published = embedded.result(first.runId(), 1, 10);
            assertEquals(RunRepository.Status.PUBLISHED, published.status());
            assertEquals(preview.conservation(), published.conservation());
            assertEquals(preview.lines(), published.lines());

            var replay = embedded.submit(embeddedRun(weightedInput("2")));
            assertTrue(replay.idempotentReplay());
            assertEquals(first.runId(), replay.runId());
            assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT,
                    assertThrows(AllocationException.class, () -> embedded.submit(embeddedRun(weightedInput("3"))))
                            .code());
        }
    }

    private static InMemoryInput weightedInput(String secondWeight) {
        return InMemoryInput.builder(SpecCodec.parse(RULE))
                .amounts("amounts", List.of(Map.of("plant", "P1", "account", "SRC", "amount", "100.00")))
                .drivers("drivers", "weight", List.of(
                        Map.of("plant", "P1", "account", "A1", "weight", "1"),
                        Map.of("plant", "P1", "account", "A2", "weight", secondWeight)))
                .build();
    }

    private static RunCommand embeddedRun(InMemoryInput input) {
        return RunCommand.builder().ruleCode("embedded").source(new AmountSource.Custom(input))
                .idempotencyKey("overhead-batch").build();
    }

    @Test
    void customPreviewCountsRowsAcrossDatasetsAndReportsPassTotals() throws IOException {
        Files.writeString(directory.resolve("pass.json"), """
                {
                  "schema": "allocation-ir/2.0",
                  "name": "two sources",
                  "precision": 2,
                  "dimensions": ["plant"],
                  "datasets": {"amounts": {"a": "a.csv", "b": "b.csv"}},
                  "stages": [{
                    "id": "out", "operation": "PASS", "inputs": [{"from": "a"}, {"from": "b"}],
                    "source": {"grouping": {"plant": "AS_IS"}}, "target": {"plant": {"mode": "SOURCE"}}
                  }]
                }
                """);

        class StreamingAmounts implements AllocationInput {
            int rowsPerDataset = 1;

            @Override public List<Row> readAmounts(String dataset) { throw new AssertionError("must stream"); }
            @Override public List<DriverRow> readDrivers(String dataset, String field) { throw new AssertionError(); }
            @Override public String fingerprint(String dataset, String field) { return null; }

            @Override
            public void forEachAmount(String dataset, Consumer<Row> consumer) {
                Row row = new Row(new Coord(new String[]{dataset}), 100, new String[]{"1"});
                for (int i = 0; i < rowsPerDataset; i++) {
                    consumer.accept(row);
                }
            }
        }

        var input = new StreamingAmounts();
        var command = PreviewCommand.builder().ruleCode("pass").input(input).build();
        Preview preview = template.preview(command);
        assertEquals(2, preview.lines().size());
        assertEquals(new Preview.Conservation(Money.parse("2.00", 2), Money.parse("2.00", 2), true),
                preview.conservation());

        input.rowsPerDataset = PreviewCommand.MAX_ROWS / 2 + 1;
        assertEquals(ErrorCode.REQUEST_TOO_LARGE,
                assertThrows(AllocationException.class, () -> template.preview(command)).code());
    }

    @Test
    void inMemoryInputFreezesSourceRowsAndTheirFingerprint() {
        String[] members = {"P1", "SRC"};
        Row row = new Row(new Coord(members), 100, new String[]{"original"});
        List<Row> original = new ArrayList<>(List.of(row));
        InMemoryInput input = InMemoryInput.builder(SpecCodec.parse(RULE)).amounts("amounts", () -> original).build();
        String fingerprint = input.fingerprint("amounts", null);
        assertNotNull(fingerprint);

        members[0] = "P2";
        row.ids()[0] = "changed";
        original.clear();
        input.forEachAmount("amounts", read -> read.ids()[0] = "changed during iteration");
        assertEquals(fingerprint, input.fingerprint("amounts", null));
        Row frozen = input.readAmounts("amounts").getFirst();
        assertEquals("P1", frozen.coord().member(0));
        assertEquals("original", frozen.firstId());
    }

    @Test
    void submitRunsToCompletionAndPublishes() {
        AllocationTemplate.SubmitResult submitted = template.submit(RunCommand.builder()
                .ruleCode("rule")
                .source(new AmountSource.Csv(directory))
                .idempotencyKey("2026-01")
                .build());

        assertFalse(submitted.idempotentReplay());
        assertEquals(RunRepository.Status.PENDING, submitted.status());

        RunResult result = template.await(submitted.runId(), Duration.ofSeconds(10));
        assertEquals(RunRepository.Status.PUBLISHED, result.status());
        assertEquals(2, result.total());
        assertTrue(result.conservation().balanced());
        assertEquals("100.00", result.conservation().input().format());
        assertEquals(1, template.status(submitted.runId()).progress().pools());
    }

    @Test
    void repeatingAnIdempotencyKeyReturnsTheOriginalRun() {
        RunCommand command = RunCommand.builder()
                .ruleCode("rule")
                .source(new AmountSource.Csv(directory))
                .idempotencyKey("2026-02")
                .build();

        AllocationTemplate.SubmitResult first = template.submit(command);
        template.await(first.runId(), Duration.ofSeconds(10));
        AllocationTemplate.SubmitResult second = template.submit(command);

        assertEquals(first.runId(), second.runId());
        assertTrue(second.idempotentReplay());
        assertEquals(RunRepository.Status.PUBLISHED, second.status());
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, true"})
    void changingResultPolicyConflictsWithAnExistingKey(boolean retainLines, boolean failOnMissingTarget) {
        var changed = new RunCommand.Options(1, retainLines, failOnMissingTarget);
        var original = template.submit(csvRun("original-policy", RunCommand.Options.defaults()));
        template.await(original.runId(), Duration.ofSeconds(5));

        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, assertThrows(AllocationException.class,
                () -> template.submit(csvRun("original-policy", changed))).code());

        var submitted = template.submit(csvRun("changed-policy", changed));
        var replay = template.submit(csvRun("changed-policy", new RunCommand.Options(2, retainLines,
                failOnMissingTarget, 1)));
        assertTrue(replay.idempotentReplay());
        assertEquals(submitted.runId(), replay.runId());
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, assertThrows(AllocationException.class,
                () -> template.submit(csvRun("changed-policy", RunCommand.Options.defaults()))).code());
        waitForTerminal(submitted.runId());
    }

    private RunCommand csvRun(String key, RunCommand.Options options) {
        return new RunCommand("rule", new AmountSource.Csv(directory), key, options);
    }

    @Test
    void rejectsNewRunsAfterCloseWithoutPersistingThem() {
        template.close();

        AllocationException refused = assertThrows(AllocationException.class,
                () -> template.submit(csvRun("closed", RunCommand.Options.defaults())));
        assertEquals("ALLOC_017", refused.code().code());
        assertTrue(repository.findByIdempotencyKey("closed").isEmpty());
    }

    @Test
    void closingDuringDispatchRecordsAFailedRunInsteadOfStrandingIt() {
        var engine = new AtomicReference<DefaultAllocationTemplate>();
        AllocationListener listener = event -> {
            if (event instanceof AllocationListener.Submitted) {
                engine.get().close();
            }
        };
        try (var closing = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(directory),
                directory.resolve("work"), 1, listener)) {
            engine.set(closing);
            RunCommand command = csvRun("closing", RunCommand.Options.defaults());
            var receipt = closing.submit(command);

            assertEquals(RunRepository.Status.FAILED, receipt.status());
            assertEquals("ALLOC_017", closing.status(receipt.runId()).failureCode());
            var replay = closing.submit(command);
            assertEquals(receipt.runId(), replay.runId());
            assertTrue(replay.idempotentReplay());
        }
    }

    @Test
    void closingAllowsADispatchedRunToFinish() {
        var blocked = BlockingRepository.blockOnPool(1);
        try (var draining = new DefaultAllocationTemplate(blocked, new DirectoryRuleResolver(directory),
                directory.resolve("work"), 1)) {
            var receipt = draining.submit(csvRun("draining", RunCommand.Options.defaults()));
            try {
                assertTrue(blocked.awaitReached(), "worker did not reach the first pool");
                draining.close();
            } finally {
                blocked.release();
            }
            assertEquals(RunRepository.Status.PUBLISHED,
                    draining.await(receipt.runId(), Duration.ofSeconds(10)).status());
        }
    }

    @Test
    void defaultPolicyReplaysAStoredLegacyDigest() throws IOException {
        Path rule = directory.resolve("rule.json");
        String ruleHash = Digests.sha256Hex(rule);
        String legacyDigest = SpecCodec.sha256Hex("rule:" + ruleHash
                + "\namounts:amounts=" + Digests.sha256Hex(directory.resolve("amounts.csv"))
                + "\ndrivers:drivers.weight=" + Digests.sha256Hex(directory.resolve("drivers.csv")));
        repository.insert(new RunRepository.RunRecord("legacy", "rule", ruleHash, RULE, "legacy-key", legacyDigest,
                2, RunRepository.Status.PENDING, 0L, 0L, 0, 0L, null, null, 0L, null));

        var replay = template.submit(csvRun("legacy-key", RunCommand.Options.defaults()));
        assertTrue(replay.idempotentReplay());
        assertEquals("legacy", replay.runId());
    }

    @ParameterizedTest
    @CsvSource({"amounts.csv, 100.00, 300.00", "drivers.csv, 'A2,1', 'A2,3'"})
    void csvReplacedAfterSubmissionCannotPublish(String filename, String before, String after) {
        Path csv = directory.resolve(filename);
        AllocationListener replaceCsv = event -> {
            if (event instanceof AllocationListener.Submitted submitted && !submitted.idempotentReplay()) {
                try {
                    Files.writeString(csv, Files.readString(csv).replace(before, after));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
        try (var changing = new DefaultAllocationTemplate(repository, new DirectoryRuleResolver(directory),
                directory.resolve("work"), 16, replaceCsv)) {
            var submitted = changing.submit(RunCommand.builder().ruleCode("rule")
                    .source(new AmountSource.Csv(directory)).idempotencyKey("mutable-file").build());

            RunRepository.RunRecord failed = waitForTerminal(submitted.runId());
            assertEquals(RunRepository.Status.FAILED, failed.status());
            assertEquals("ALLOC_016", failed.failureCode());
            assertTrue(failed.failureMessage().contains(filename));
            assertTrue(repository.pools(submitted.runId()).isEmpty());
            assertTrue(repository.lines(submitted.runId()).isEmpty());
            assertEquals(0, repository.resultCount(submitted.runId()));
        }
    }

    @Test
    void keyedSubmissionRejectsUnreadableCsvBeforeCreatingARun() throws IOException {
        Files.delete(directory.resolve("drivers.csv"));

        AllocationException failure = assertThrows(AllocationException.class, () -> template.submit(
                RunCommand.builder().ruleCode("rule").source(new AmountSource.Csv(directory))
                        .idempotencyKey("missing-file").build()));
        assertEquals(ErrorCode.IDEMPOTENCY_UNVERIFIABLE, failure.code());
        assertTrue(repository.findByIdempotencyKey("missing-file").isEmpty());
    }

    @Test
    void reusingAKeyForDifferentInputIsAConflict() {
        template.submit(RunCommand.builder()
                .ruleCode("rule")
                .source(new AmountSource.InMemory(List.of(row("P1", "SRC", "100.00"))))
                .idempotencyKey("2026-03")
                .build());

        AllocationException e = assertThrows(AllocationException.class, () -> template.submit(
                RunCommand.builder()
                        .ruleCode("rule")
                        .source(new AmountSource.InMemory(List.of(row("P1", "SRC", "200.00"))))
                        .idempotencyKey("2026-03")
                        .build()));

        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, e.code());
    }

    @Test
    void aCoordinateCannotEncodeAnotherAmountRowInAnIdempotencyKey() {
        var twoRows = new AmountSource.InMemory(List.of(
                row("P1", "SRC", "100.00"), row("P1", "SRC", "200.00")));
        var oneRow = new AmountSource.InMemory(List.of(
                row("P1", "SRC,plant=P1,=100.00\naccount=SRC", "200.00")));
        var options = RunCommand.Options.defaults();
        var first = template.submit(new RunCommand("rule", twoRows, "same-key", options));
        assertEquals("300.00", template.await(first.runId(), Duration.ofSeconds(5)).conservation().input().format());

        var equivalentRows = new AmountSource.InMemory(List.of(
                new AmountRow(Map.of("account", "SRC", "plant", "P1"), Money.parse("100", 0)),
                row("P1", "SRC", "200.00")));
        var replay = template.submit(new RunCommand("rule", equivalentRows,
                "same-key", new RunCommand.Options(4, true, false, 1)));
        assertTrue(replay.idempotentReplay());
        assertEquals(first.runId(), replay.runId());
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, assertThrows(AllocationException.class,
                () -> template.submit(new RunCommand("rule", oneRow, "same-key", options))).code());

        var second = template.submit(new RunCommand("rule", oneRow, "new-key", options));
        assertEquals("200.00", template.await(second.runId(), Duration.ofSeconds(5)).conservation().input().format());
    }

    @Test
    void distinctDriverFieldsCannotShareOneCachedDriverTable() throws IOException {
        String rule = RULE
                .replace("\"drivers\": {\"drivers\": \"drivers.csv\"}",
                        """
                        "drivers": {"drivers\\u0000sub": "first.csv", "drivers": "second.csv"}
                        """)
                .replace("""
                        {"id": "r1", "share": "1", "driver_dataset": "drivers", "weight_field": "weight"}
                        """.strip(), """
                        {"id": "r1", "share": "0.5", "driver_dataset": "drivers\\u0000sub", "weight_field": "weight"},
                        {"id": "r2", "share": "0.5", "driver_dataset": "drivers", "weight_field": "sub\\u0000weight"}
                        """.strip());
        Files.writeString(directory.resolve("two-drivers.json"), rule);
        String nul = String.valueOf((char) 0);
        String secondWeight = "sub" + nul + "weight";
        InMemoryInput input = InMemoryInput.builder(SpecCodec.parse(rule))
                .amounts("amounts", List.of(Map.of("plant", "P1", "account", "SRC", "amount", "100.00")))
                .drivers("drivers" + nul + "sub", "weight", List.of(
                        Map.of("plant", "P1", "account", "A1", "weight", "1"),
                        Map.of("plant", "P1", "account", "A2", "weight", "1")))
                .drivers("drivers", secondWeight, List.of(
                        Map.of("plant", "P1", "account", "A1", secondWeight, "1"),
                        Map.of("plant", "P1", "account", "A2", secondWeight, "3")))
                .build();

        var submitted = template.submit(new RunCommand("two-drivers", new AmountSource.Custom(input),
                "distinct-driver-fields", RunCommand.Options.defaults()));
        template.await(submitted.runId(), Duration.ofSeconds(5));
        assertEquals(List.of("12.50", "25.00", "25.00", "37.50"), template.result(submitted.runId(), 1, 10)
                .lines().stream().map(line -> line.amount().format()).sorted().toList());
    }

    @Test
    void resultsAreOnlyVisibleOncePublished() {
        repository.insert(new RunRepository.RunRecord("run-pending", "rule", "sha", null, null, "req", 2,
                RunRepository.Status.PENDING, 0L, 0L, 0, 0L, null, null, System.currentTimeMillis(), null));

        AllocationException e = assertThrows(AllocationException.class, () -> template.result("run-pending", 1, 10));

        assertEquals(ErrorCode.RESULT_NOT_PUBLISHED, e.code());
    }

    @Test
    void explainReturnsTheDecisionForOneCoordinate() {
        AllocationTemplate.SubmitResult submitted = template.submit(RunCommand.builder()
                .ruleCode("rule")
                .source(new AmountSource.Csv(directory))
                .build());
        template.await(submitted.runId(), Duration.ofSeconds(10));

        Explain explain = template.explain(submitted.runId(), Map.of("plant", "P1", "account", "A1"));

        assertEquals(1, explain.steps().size());
        Explain.Step step = explain.steps().get(0);
        assertEquals("st1", step.stageId());
        assertEquals("r1", step.ruleId());
        assertEquals("100.00", step.poolAmount().format());
        assertEquals("100.00", step.shareAmount().format());
        assertEquals(1_000_000L, step.weight());
        assertEquals(2_000_000L, step.denominator());
        assertEquals(0, step.remainderRank());
        assertEquals("50.00", step.allocatedAmount().format());
        assertEquals(64, explain.ruleSha256().length());
    }

    @Test
    void reconcileAgainstAReferenceFile() throws IOException {
        AllocationTemplate.SubmitResult submitted = template.submit(RunCommand.builder()
                .ruleCode("rule")
                .source(new AmountSource.Csv(directory))
                .build());
        template.await(submitted.runId(), Duration.ofSeconds(10));
        Path reference = directory.resolve("reference.csv");
        Files.writeString(reference, "plant,account,amount\nP1,A1,50.00\nP1,A2,50.00\n", StandardCharsets.UTF_8);

        AllocationTemplate.ReconcileOutcome outcome = template.reconcile(ReconcileCommand.builder()
                .runId(submitted.runId()).reference(reference).build());

        assertEquals("MATCH", outcome.summary().status());
        assertEquals(2, outcome.summary().matched());
        assertTrue(Files.exists(Path.of(outcome.differencesPath())));

        Files.writeString(reference, "plant,account,amount\nP1,A1,50.00\nP1,A2,49.99\n", StandardCharsets.UTF_8);
        AllocationTemplate.ReconcileOutcome differed = template.reconcile(ReconcileCommand.builder()
                .runId(submitted.runId()).reference(reference).tolerance("0").build());

        assertEquals("DIFFERENCES", differed.summary().status());
        assertEquals(1, differed.summary().differed());
        assertEquals("0.01", differed.summary().top().get(0).delta());
    }

    @Test
    void reconcileHonoursTolerance() throws IOException {
        AllocationTemplate.SubmitResult submitted = template.submit(RunCommand.builder()
                .ruleCode("rule")
                .source(new AmountSource.Csv(directory))
                .build());
        template.await(submitted.runId(), Duration.ofSeconds(10));
        Path reference = directory.resolve("reference.csv");
        Files.writeString(reference, "plant,account,amount\nP1,A1,50.00\nP1,A2,49.99\n", StandardCharsets.UTF_8);

        var strict = new ReconcileCommand(submitted.runId(), reference, "0", Reconciler.DuplicatePolicy.AGGREGATE);
        var tolerant = new ReconcileCommand(submitted.runId(), reference, "0.01", Reconciler.DuplicatePolicy.AGGREGATE);
        var distinct = new ReconcileCommand(submitted.runId(), reference, "0.01", Reconciler.DuplicatePolicy.REJECT);
        var strictReport = template.reconcile(strict);
        var tolerantReport = template.reconcile(tolerant);
        var distinctReport = template.reconcile(distinct);

        assertEquals("DIFFERENCES", strictReport.summary().status());
        assertEquals("MATCH", tolerantReport.summary().status());
        assertEquals(2, Files.readAllLines(Path.of(strictReport.differencesPath())).size());
        assertEquals(1, Files.readAllLines(Path.of(tolerantReport.differencesPath())).size());
        assertNotEquals(strictReport.differencesPath(), tolerantReport.differencesPath());
        assertNotEquals(distinctReport.differencesPath(), tolerantReport.differencesPath());
        assertEquals(tolerantReport.differencesPath(), template.reconcile(tolerant).differencesPath());
    }

    @Test
    void concurrentComparisonsPublishTheSameCompleteReport() throws Exception {
        var submitted = template.submit(RunCommand.builder().ruleCode("rule")
                .source(new AmountSource.Csv(directory)).build());
        template.await(submitted.runId(), Duration.ofSeconds(10));
        Path reference = directory.resolve("reference.csv");
        Files.writeString(reference, "plant,account,amount\nP1,A1,50.00\nP1,A2,49.99\n");
        var command = new ReconcileCommand(submitted.runId(), reference, null, null);

        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<AllocationTemplate.ReconcileOutcome> compare = () -> {
                gate.await();
                return template.reconcile(command);
            };
            var first = executor.submit(compare);
            var second = executor.submit(compare);
            gate.countDown();
            var a = first.get();
            var b = second.get();
            assertEquals(a.differencesPath(), b.differencesPath());
            assertEquals(a.summary().summaryFile(), b.summary().summaryFile());
            assertEquals(a.summary().referenceSha256(), b.summary().referenceSha256());
            assertEquals(1, a.summary().differed());
            assertEquals(1, b.summary().differed());
            assertEquals(2, Files.readAllLines(Path.of(a.differencesPath())).size());
            byte[] manifest = Files.readAllBytes(a.summary().summaryFile());
            assertEquals(a.differencesPath(), template.reconcile(command).differencesPath());
            assertArrayEquals(manifest, Files.readAllBytes(a.summary().summaryFile()));
        }
    }

    @Test
    void newArchivesDoNotReplaceOldVersionedReports() throws IOException {
        var submitted = template.submit(RunCommand.builder().ruleCode("rule")
                .source(new AmountSource.Csv(directory)).build());
        template.await(submitted.runId(), Duration.ofSeconds(10));
        Path reference = directory.resolve("reference.csv");
        Files.writeString(reference, "plant,account,amount\nP1,A1,50.00\nP1,A2,50.00\n");
        Path oldReport = directory.resolve("work/reconcile").resolve(submitted.runId())
                .resolve("v2-" + Digests.sha256Hex(reference) + "-t0-AGGREGATE");
        Files.createDirectories(oldReport);
        Path legacyDifferenceFile = oldReport.resolve("differences.csv");
        Files.writeString(legacyDifferenceFile, "old report\n");

        var outcome = template.reconcile(new ReconcileCommand(submitted.runId(), reference, null, null));
        assertTrue(outcome.summary().summaryFile().getParent().getFileName().toString().startsWith("v4-"));
        assertTrue(Files.isRegularFile(outcome.summary().summaryFile()));
        assertEquals("old report\n", Files.readString(legacyDifferenceFile));
    }

    @Test
    void aFailedRunIsRecordedAsFailed() throws IOException {
        Files.delete(directory.resolve("drivers.csv"));

        AllocationTemplate.SubmitResult submitted = template.submit(RunCommand.builder()
                .ruleCode("rule")
                .source(new AmountSource.Csv(directory))
                .build());
        RunRepository.RunRecord record = waitForTerminal(submitted.runId());

        assertEquals(RunRepository.Status.FAILED, record.status());
        assertNotNull(record.failureCode());
        assertTrue(record.failureCode().startsWith("ALLOC_"), record.failureCode());
    }

    private RunRepository.RunRecord waitForTerminal(String runId) {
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
