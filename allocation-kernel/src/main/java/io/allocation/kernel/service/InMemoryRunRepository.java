package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.compat.ImmutableCollections;
import io.allocation.kernel.exec.RunSink;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * In-memory persistence, for previews, tests, and a single-node deployment that does not want a
 * database.
 *
 * <p>Thread-safe but not durable: restarting loses every run. That is an acceptable default for a
 * library and an unacceptable one for an audit trail, which is why the choice is the host's and not a
 * hidden fallback.
 *
 * <p>Tenancy is implemented here too, rather than left to the JDBC implementation as "not our problem":
 * a host develops against this one and deploys against that one, and a filter that exists in only one of
 * them is a leak that passes every test written before deployment. {@link TenantIsolationContract} runs
 * the same assertions against both.
 */
public final class InMemoryRunRepository implements RunRepository {

    private final Map<String, RunRecord> runs = new ConcurrentHashMap<>();
    /** Run to tenant, empty string when there is no tenant context. */
    private final Map<String, String> tenantOf = new ConcurrentHashMap<>();
    private final Map<TenantKey, String> byIdempotencyKey = new ConcurrentHashMap<>();
    private final Map<String, List<PoolRecord>> pools = new ConcurrentHashMap<>();
    private final Map<String, List<RunSink.LedgerLine>> lines = new ConcurrentHashMap<>();
    private final Map<String, List<RunSink.ResultLine>> results = new ConcurrentHashMap<>();
    private final TenantProvider tenants;

    public InMemoryRunRepository() {
        this(TenantProvider.none());
    }

    public InMemoryRunRepository(TenantProvider tenants) {
        this.tenants = tenants == null ? TenantProvider.none() : tenants;
    }

    private String tenant() {
        String tenant = tenants.currentTenant();
        return tenant == null || tenant.isEmpty() ? null : tenant;
    }

    private static final class TenantKey {
        private final String tenant;
        private final String idempotencyKey;

        private TenantKey(String tenant, String idempotencyKey) {
            this.tenant = tenant;
            this.idempotencyKey = idempotencyKey;
        }

        public String tenant() {
            return tenant;
        }

        public String idempotencyKey() {
            return idempotencyKey;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            TenantKey other = (TenantKey) object;
            return Objects.equals(tenant, other.tenant)
                    && Objects.equals(idempotencyKey, other.idempotencyKey);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(tenant);
            hash = 31 * hash + Objects.hashCode(idempotencyKey);
            return hash;
        }

        @Override
        public String toString() {
            return "TenantKey[tenant=" + tenant
                    + ", idempotencyKey=" + idempotencyKey + ']';
        }

    }

    @Override
    public EvidenceWriter openEvidence(String runId) {
        return new EvidenceWriter() {
            private final List<PoolRecord> poolRows = new ArrayList<>();
            private final List<RunSink.LedgerLine> lineRows = new ArrayList<>();
            private final List<RunSink.ResultLine> resultRows = new ArrayList<>();
            private boolean committed;

            @Override
            public void pool(PoolRecord record) {
                poolRows.add(record);
            }

            @Override
            public void line(RunSink.LedgerLine line) {
                lineRows.add(line);
            }

            @Override
            public void result(RunSink.ResultLine line) {
                resultRows.add(line);
            }

            @Override
            public void commit() {
                if (committed) {
                    // Publishing twice would let a second run overwrite a published one's evidence.
                    throw new AllocationException(ErrorCode.INTERNAL,
                            "evidence for " + runId + " was committed twice");
                }
                committed = true;
                pools.put(runId, ImmutableCollections.listCopy(poolRows));
                lines.put(runId, ImmutableCollections.listCopy(lineRows));
                results.put(runId, ImmutableCollections.listCopy(resultRows));
            }

            @Override
            public void close() {
                // Nothing was stored before commit, so there is nothing to discard: an uncommitted
                // writer's rows become garbage along with it.
            }
        };
    }

    @Override
    public RunRecord writeAndPublish(String runId, Function<EvidenceWriter, RunRecord> write) {
        requireUnfinished(runId);
        try (EvidenceWriter writer = openEvidence(runId)) {
            RunRecord published = write.apply(writer);
            published.requirePublicationOf(runId);
            synchronized (this) {
                RunRecord next = transition(published);
                writer.commit();
                runs.put(runId, next);
                return next;
            }
        }
    }

    @Override
    public Optional<RunRecord> find(String runId) {
        RunRecord record = runs.get(runId);
        if (record == null) {
            return Optional.empty();
        }
        String tenant = tenant();
        if (tenant == null) {
            return Optional.of(record);
        }
        // A run belonging to another tenant is indistinguishable from one that does not exist, which is
        // the answer the caller gets from the database-backed repository as well.
        return tenant.equals(tenantOf.getOrDefault(runId, "")) ? Optional.of(record) : Optional.empty();
    }

    @Override
    public Optional<RunRecord> findByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null) {
            return Optional.empty();
        }
        // Scoped the same way the database repository scopes it: a key is unique within a tenant, and
        // "no context" is the empty tenant. See JdbcRunRepository#findByIdempotencyKey.
        String runId = byIdempotencyKey.get(new TenantKey(tenant(), idempotencyKey));
        return runId == null ? Optional.empty() : Optional.ofNullable(runs.get(runId));
    }

    @Override
    public List<RunRecord> byStatus(Status status, int limit) {
        return runs.values().stream()
                .filter(run -> run.status() == status)
                .sorted(java.util.Comparator.comparingLong(RunRecord::startedAtEpochMs))
                .limit(limit)
                .collect(ImmutableCollections.toImmutableList());
    }

    @Override
    public synchronized void insert(RunRecord run) {
        if (runs.containsKey(run.runId())) {
            throw new AllocationException(ErrorCode.IDEMPOTENCY_CONFLICT, "run " + run.runId() + " already exists");
        }
        String tenant = tenant();
        TenantKey key = null;
        if (run.idempotencyKey() != null) {
            key = new TenantKey(tenant, run.idempotencyKey());
            String existing = byIdempotencyKey.get(key);
            if (existing != null) {
                throw new AllocationException(ErrorCode.IDEMPOTENCY_CONFLICT,
                        "idempotency key " + run.idempotencyKey() + " already used by run " + existing);
            }
        }
        tenantOf.put(run.runId(), tenant == null ? "" : tenant);
        runs.put(run.runId(), run);
        if (key != null) {
            byIdempotencyKey.put(key, run.runId());
        }
    }

    @Override
    public synchronized void update(RunRecord run) {
        RunRecord next = transition(run);
        if (next.isAbandoned()) {
            pools.remove(next.runId());
            lines.remove(next.runId());
            results.remove(next.runId());
        }
        runs.put(next.runId(), next);
    }

    private RunRecord transition(RunRecord run) {
        RunRecord current = requireUnfinished(run.runId());
        return new RunRecord(current.runId(), current.ruleCode(), current.ruleSha256(), current.ruleJson(),
                current.idempotencyKey(), current.requestSha256(), current.precision(), run.status(), run.inputAmount(),
                run.outputAmount(), run.poolCount(), run.rowCount(), run.failureCode(), run.failureMessage(),
                current.startedAtEpochMs(), run.finishedAtEpochMs());
    }

    private RunRecord requireUnfinished(String runId) {
        RunRecord current = runs.get(runId);
        if (current == null || current.status().terminal()) {
            throw new AllocationException(ErrorCode.IDEMPOTENCY_CONFLICT,
                    "run " + runId + " is missing or already finished");
        }
        return current;
    }

    @Override
    public void savePools(String runId, List<PoolRecord> records) {
        pools.put(runId, ImmutableCollections.listCopy(records));
    }

    @Override
    public void saveLines(String runId, List<RunSink.LedgerLine> records) {
        lines.put(runId, ImmutableCollections.listCopy(records));
    }

    @Override
    public void saveResults(String runId, List<RunSink.ResultLine> records) {
        results.put(runId, ImmutableCollections.listCopy(records));
    }

    @Override
    public List<PoolRecord> pools(String runId) {
        return pools.getOrDefault(runId, Collections.emptyList());
    }

    @Override
    public List<RunSink.LedgerLine> lines(String runId) {
        return lines.getOrDefault(runId, Collections.emptyList());
    }

    @Override
    public List<RunSink.ResultLine> results(String runId, long afterSeq, int limit) {
        List<RunSink.ResultLine> all = results.getOrDefault(runId, Collections.emptyList());
        long start = Math.max(0L, afterSeq);
        if (start >= all.size()) {
            return Collections.emptyList();
        }
        return new ArrayList<>(all.subList((int) start, (int) Math.min(all.size(), start + limit)));
    }

    @Override
    public int resultCount(String runId) {
        return results.getOrDefault(runId, Collections.emptyList()).size();
    }
}
