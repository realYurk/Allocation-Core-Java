package io.allocation.kernel.service;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.List;
import java.util.Objects;

/**
 * One page of a published run's results.
 */
public final class RunResult {
    private final String runId;
    private final RunRepository.Status status;
    private final List<Preview.AllocatedLine> lines;
    private final Preview.Conservation conservation;
    private final int page;
    private final int size;
    private final int total;

    /**
     * @param conservation whole-run balance, so a caller sees the total even when paging lines
     */
    public RunResult(
            String runId,
            RunRepository.Status status,
            List<Preview.AllocatedLine> lines,
            Preview.Conservation conservation,
            int page,
            int size,
            int total) {
        lines = ImmutableCollections.listCopy(lines);
        this.runId = runId;
        this.status = status;
        this.lines = lines;
        this.conservation = conservation;
        this.page = page;
        this.size = size;
        this.total = total;
    }

    public String runId() {
        return runId;
    }

    public RunRepository.Status status() {
        return status;
    }

    public List<Preview.AllocatedLine> lines() {
        return lines;
    }

    public Preview.Conservation conservation() {
        return conservation;
    }

    public int page() {
        return page;
    }

    public int size() {
        return size;
    }

    public int total() {
        return total;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        RunResult other = (RunResult) object;
        return Objects.equals(runId, other.runId)
                && Objects.equals(status, other.status)
                && Objects.equals(lines, other.lines)
                && Objects.equals(conservation, other.conservation)
                && page == other.page
                && size == other.size
                && total == other.total;
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(runId);
        hash = 31 * hash + Objects.hashCode(status);
        hash = 31 * hash + Objects.hashCode(lines);
        hash = 31 * hash + Objects.hashCode(conservation);
        hash = 31 * hash + Integer.hashCode(page);
        hash = 31 * hash + Integer.hashCode(size);
        hash = 31 * hash + Integer.hashCode(total);
        return hash;
    }

    @Override
    public String toString() {
        return "RunResult[runId=" + runId
                + ", status=" + status
                + ", lines=" + lines
                + ", conservation=" + conservation
                + ", page=" + page
                + ", size=" + size
                + ", total=" + total + ']';
    }

}
