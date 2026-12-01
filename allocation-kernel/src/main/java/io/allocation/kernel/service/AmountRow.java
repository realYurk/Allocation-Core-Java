package io.allocation.kernel.service;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.Map;
import java.util.Objects;

/**
 * One amount row, as a caller supplies it.
 */
public final class AmountRow {
    private final Map<String, String> coord;
    private final Money amount;

    /**
     * @param coord  dimension name to member; names not in the rule are ignored
     * @param amount scaled amount
     */
    public AmountRow(Map<String, String> coord, Money amount) {
        coord = ImmutableCollections.mapCopy(coord);
        this.coord = coord;
        this.amount = amount;
    }

    public Map<String, String> coord() {
        return coord;
    }

    public Money amount() {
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
        AmountRow other = (AmountRow) object;
        return Objects.equals(coord, other.coord)
                && Objects.equals(amount, other.amount);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(coord);
        hash = 31 * hash + Objects.hashCode(amount);
        return hash;
    }

    @Override
    public String toString() {
        return "AmountRow[coord=" + coord
                + ", amount=" + amount + ']';
    }

}
