package io.allocation.spring;

import java.nio.file.Path;
import java.util.Optional;

/** Resolves a logical HTTP dataset ID to a server-owned CSV location. */
@FunctionalInterface
public interface AllocationDatasetResolver {

    enum Kind {
        /** Directory containing the amount and driver files named by the rule. */
        SOURCE,
        /** The CSV file used as the expected result in a reconciliation. */
        REFERENCE
    }

    /**
     * Resolves an ID for the current caller. Multi-tenant hosts must enforce dataset ownership here
     * and return empty for missing or inaccessible IDs.
     */
    Optional<Path> resolve(Kind kind, String id);
}
