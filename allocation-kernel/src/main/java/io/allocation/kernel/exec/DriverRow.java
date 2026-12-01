package io.allocation.kernel.exec;

import io.allocation.kernel.coord.Coord;

import java.util.Objects;

/**
 * One driver (weight) row.
 *
 * <p>{@code coord} may omit dimensions that the driver file does not carry; an omitted dimension is
 * distinct from one that is present but empty. The distinction decides whether a {@code SOURCE} target
 * discards the row, so it is modelled explicitly rather than collapsed to an empty string.
 */
public final class DriverRow {
    private final Coord coord;
    private final long weight;

    /**
     * @param weight the value of the configured weight column, scaled by 10^6
     */
    public DriverRow(Coord coord, long weight) {
        this.coord = coord;
        this.weight = weight;
    }

    public Coord coord() {
        return coord;
    }

    public long weight() {
        return weight;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        DriverRow other = (DriverRow) object;
        return Objects.equals(coord, other.coord)
                && weight == other.weight;
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(coord);
        hash = 31 * hash + Long.hashCode(weight);
        return hash;
    }

    @Override
    public String toString() {
        return "DriverRow[coord=" + coord
                + ", weight=" + weight + ']';
    }

}
