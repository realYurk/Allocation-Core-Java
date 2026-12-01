package io.allocation.kernel.service;

import io.allocation.kernel.AllocationException;
import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.spec.SpecCodec;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;
import java.util.Optional;

/**
 * Supplies rule documents by code.
 *
 * <p>A published rule is a control document: the run records its digest, so the resolver has to hand
 * back exactly the bytes it stored. It also reports the directory the rule's dataset paths are relative
 * to, because a rule that says {@code amounts.csv} means "next to me", not "relative to the process".
 */
public interface RuleResolver {

    /**
     * A resolved rule.
     */
    final class RuleDocument {
        private final String code;
        private final String json;
        private final String sha256;
        private final Path baseDirectory;

        /**
         * @param json          the document text, byte for byte as published
         * @param sha256        digest of {@code json}
         * @param baseDirectory where relative dataset paths resolve
         */
        public RuleDocument(String code, String json, String sha256, Path baseDirectory) {
            if (baseDirectory == null) {
                baseDirectory = Paths.get(".").toAbsolutePath();
            }
            this.code = code;
            this.json = json;
            this.sha256 = sha256;
            this.baseDirectory = baseDirectory;
        }

        public String code() {
            return code;
        }

        public String json() {
            return json;
        }

        public String sha256() {
            return sha256;
        }

        public Path baseDirectory() {
            return baseDirectory;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (object == null || getClass() != object.getClass()) {
                return false;
            }
            RuleDocument other = (RuleDocument) object;
            return Objects.equals(code, other.code)
                    && Objects.equals(json, other.json)
                    && Objects.equals(sha256, other.sha256)
                    && Objects.equals(baseDirectory, other.baseDirectory);
        }

        @Override
        public int hashCode() {
            int hash = Objects.hashCode(code);
            hash = 31 * hash + Objects.hashCode(json);
            hash = 31 * hash + Objects.hashCode(sha256);
            hash = 31 * hash + Objects.hashCode(baseDirectory);
            return hash;
        }

        @Override
        public String toString() {
            return "RuleDocument[code=" + code
                    + ", json=" + json
                    + ", sha256=" + sha256
                    + ", baseDirectory=" + baseDirectory + ']';
        }

        /** Creates a snapshot from JSON supplied by a host, with a digest of the exact text. */
        public static RuleDocument fromJson(String code, String json, Path baseDirectory) {
            return new RuleDocument(code, json, SpecCodec.sha256Hex(json), baseDirectory);
        }

    }

    Optional<RuleDocument> find(String ruleCode);

    /** Resolves a rule or fails with {@code ALLOC_001}, naming the code that was asked for. */
    default RuleDocument require(String ruleCode) {
        return find(ruleCode).orElseThrow(() -> new AllocationException(ErrorCode.RULE_INVALID,
                "unknown rule " + ruleCode));
    }
}
