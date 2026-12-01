package io.allocation.kernel.spec;

import java.util.Objects;

/**
 * An incoming edge into a stage.
 */
public final class InputEdge {
    private final String from;
    private final String share;

    /**
     * @param share proportion of each upstream row routed here, scaled by 10^6; {@code null} means 1
     */
    public InputEdge(String from, String share) {
        this.from = from;
        this.share = share;
    }

    public String from() {
        return from;
    }

    public String share() {
        return share;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        InputEdge other = (InputEdge) object;
        return Objects.equals(from, other.from)
                && Objects.equals(share, other.share);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(from);
        hash = 31 * hash + Objects.hashCode(share);
        return hash;
    }

    @Override
    public String toString() {
        return "InputEdge[from=" + from
                + ", share=" + share + ']';
    }

    public static InputEdge of(String from) {
        return new InputEdge(from, null);
    }

    public String effectiveShare() {
        return share == null || share.isEmpty() ? "1" : share;
    }
}
