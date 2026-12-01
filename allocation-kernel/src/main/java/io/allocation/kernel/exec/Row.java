package io.allocation.kernel.exec;

import io.allocation.kernel.coord.Coord;

import java.util.Objects;

/**
 * One amount row moving through the DAG.
 *
 * <p>The {@code ids} array is captured defensively on construction and handed out without copying on
 * read. Rows are immutable after construction — {@link #withIds} and {@link #withAmount} return new
 * instances — so the array is never mutated in place. Copying it on every read would allocate once per
 * row per routing step, which for a million rows is millions of short-lived arrays for no safety gain.
 */
public final class Row {
    private final Coord coord;
    private final long amount;
    private final String[] ids;

    /**
     * @param coord  full business coordinate
     * @param amount scaled amount
     * @param ids    lineage identifiers
     */
    public Row(Coord coord, long amount, String[] ids) {
        ids = ids.clone();
        this.coord = coord;
        this.amount = amount;
        this.ids = ids;
    }

    public Coord coord() {
        return coord;
    }

    public long amount() {
        return amount;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        Row other = (Row) object;
        return Objects.equals(coord, other.coord)
                && amount == other.amount
                && Objects.equals(ids, other.ids);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(coord);
        hash = 31 * hash + Long.hashCode(amount);
        hash = 31 * hash + Objects.hashCode(ids);
        return hash;
    }

    @Override
    public String toString() {
        return "Row[coord=" + coord
                + ", amount=" + amount
                + ", ids=" + ids + ']';
    }

    /** Lineage identifiers. Callers must treat the returned array as read-only. */
    public String[] ids() {
        return ids;
    }

    public String firstId() {
        return ids.length == 0 ? "" : ids[0];
    }

    public Row withIds(String[] newIds) {
        return new Row(coord, amount, newIds);
    }

    public Row withAmount(long newAmount) {
        return new Row(coord, newAmount, ids);
    }
}
