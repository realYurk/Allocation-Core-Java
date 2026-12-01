package io.allocation.kernel.spec;

import io.allocation.kernel.compat.ImmutableCollections;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One allocation rule inside a stage: which cohort of the pool is split, using which driver weights.
 *
 * <p>All active rules in a stage share the pool by {@code share}, and the shares must sum to exactly
 * 1 (10^6). {@code signedDriverReason} is mandatory for {@link NegativeDriverPolicy#ALLOW_SIGNED}:
 * unsigned-weighted allocation is the normal case, and permitting negative weights is a business
 * exception that must be justified in the rule file itself.
 */
public final class AllocationRule {
    private final String id;
    private final Boolean enabled;
    private final String share;
    private final String driverDataset;
    private final String weightField;
    private final Map<String, FilterSpec> driverFilters;
    private final NegativeDriverPolicy negativePolicy;
    private final String signedDriverReason;

    /**
     * @param id                 stable identifier, used in evidence and row identifiers
     * @param enabled            {@code null} means enabled
     * @param share              proportion of the pool handled by this rule, scaled by 10^6
     * @param driverDataset      key into {@code datasets.drivers}
     * @param weightField        column holding the weight
     * @param driverFilters      optional row filters applied to the driver dataset
     * @param negativePolicy     {@code null} behaves as {@link NegativeDriverPolicy#REJECT}
     * @param signedDriverReason human justification, 8..256 characters, single line
     */
    public AllocationRule(
            String id,
            Boolean enabled,
            String share,
            String driverDataset,
            String weightField,
            Map<String, FilterSpec> driverFilters,
            NegativeDriverPolicy negativePolicy,
            String signedDriverReason) {
        Map<String, FilterSpec> copy = new LinkedHashMap<>();
        if (driverFilters != null) {
            copy.putAll(driverFilters);
        }
        driverFilters = ImmutableCollections.mapCopy(copy);
        this.id = id;
        this.enabled = enabled;
        this.share = share;
        this.driverDataset = driverDataset;
        this.weightField = weightField;
        this.driverFilters = driverFilters;
        this.negativePolicy = negativePolicy;
        this.signedDriverReason = signedDriverReason;
    }

    public String id() {
        return id;
    }

    public Boolean enabled() {
        return enabled;
    }

    public String share() {
        return share;
    }

    public String driverDataset() {
        return driverDataset;
    }

    public String weightField() {
        return weightField;
    }

    public Map<String, FilterSpec> driverFilters() {
        return driverFilters;
    }

    public NegativeDriverPolicy negativePolicy() {
        return negativePolicy;
    }

    public String signedDriverReason() {
        return signedDriverReason;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (object == null || getClass() != object.getClass()) {
            return false;
        }
        AllocationRule other = (AllocationRule) object;
        return Objects.equals(id, other.id)
                && Objects.equals(enabled, other.enabled)
                && Objects.equals(share, other.share)
                && Objects.equals(driverDataset, other.driverDataset)
                && Objects.equals(weightField, other.weightField)
                && Objects.equals(driverFilters, other.driverFilters)
                && Objects.equals(negativePolicy, other.negativePolicy)
                && Objects.equals(signedDriverReason, other.signedDriverReason);
    }

    @Override
    public int hashCode() {
        int hash = Objects.hashCode(id);
        hash = 31 * hash + Objects.hashCode(enabled);
        hash = 31 * hash + Objects.hashCode(share);
        hash = 31 * hash + Objects.hashCode(driverDataset);
        hash = 31 * hash + Objects.hashCode(weightField);
        hash = 31 * hash + Objects.hashCode(driverFilters);
        hash = 31 * hash + Objects.hashCode(negativePolicy);
        hash = 31 * hash + Objects.hashCode(signedDriverReason);
        return hash;
    }

    @Override
    public String toString() {
        return "AllocationRule[id=" + id
                + ", enabled=" + enabled
                + ", share=" + share
                + ", driverDataset=" + driverDataset
                + ", weightField=" + weightField
                + ", driverFilters=" + driverFilters
                + ", negativePolicy=" + negativePolicy
                + ", signedDriverReason=" + signedDriverReason + ']';
    }

    public static AllocationRule simple(String id, String dataset, String weightField) {
        return new AllocationRule(id, null, "1", dataset, weightField, Collections.emptyMap(),
                NegativeDriverPolicy.REJECT, null);
    }

    public boolean isEnabled() {
        return enabled == null || enabled;
    }

    public String effectiveShare() {
        return share == null || share.isEmpty() ? "1" : share;
    }

    public NegativeDriverPolicy policy() {
        return negativePolicy == null ? NegativeDriverPolicy.REJECT : negativePolicy;
    }

    public boolean allowsSigned() {
        return policy() == NegativeDriverPolicy.ALLOW_SIGNED;
    }
}
