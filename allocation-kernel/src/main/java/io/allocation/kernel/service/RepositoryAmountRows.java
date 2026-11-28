package io.allocation.kernel.service;

import io.allocation.kernel.reconcile.AmountRows;

/**
 * Streams a published run's results into a comparison, one database page at a time.
 *
 * <p>The alternative — {@code repository.results(runId, 0, Integer.MAX_VALUE)} — reads the entire result
 * set into a list before the comparison starts, which makes a service-side reconciliation of a large run
 * fail for a reason that has nothing to do with reconciliation. Paging keeps the caller's heap flat and
 * gives the database a query it can answer from an index instead of a full sort.
 *
 * <p>The repository owns the paging cursor because a stored sequence can have gaps.
 */
final class RepositoryAmountRows implements AmountRows {

    /** Rows per query. Large enough to amortise the round trip, small enough to stay out of the heap. */
    static final int PAGE_SIZE = 5_000;

    private final RunRepository repository;
    private final String runId;

    RepositoryAmountRows(RunRepository repository, String runId) {
        this.repository = repository;
        this.runId = runId;
    }

    @Override
    public void stream(RowConsumer consumer) {
        repository.scanResults(runId, PAGE_SIZE, line -> consumer.accept(line.coord().key(), line.amount()));
    }

    @Override
    public String label() {
        return "run " + runId;
    }
}
