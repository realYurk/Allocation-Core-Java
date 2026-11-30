package io.allocation.spring;

import io.allocation.kernel.exec.Executor;
import io.allocation.kernel.exec.PreviewLimits;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * Everything a host may configure, under the {@code allocation} prefix.
 *
 * <p>Deliberately small. A starter that exposes thirty knobs is a starter whose defaults nobody has
 * tested; these are the five decisions that genuinely differ between deployments, and every one of them
 * has a default that works out of the box.
 */
@ConfigurationProperties(prefix = "allocation")
public class AllocationProperties {

    public enum Storage {
        AUTO, JDBC, MEMORY
    }

    private Storage storage = Storage.AUTO;

    /** Retain source-to-pool and row lineage evidence for new JDBC runs that retain result details. */
    private boolean retainProvenance;

    /** Optional bean name when the host has multiple data sources. */
    private String dataSourceBeanName;

    /**
     * Where runs write their evidence (difference reports, exported files).
     *
     * <p>Required to be a directory the process can create and delete: every run publishes through a
     * staging directory and an atomic rename, which means a network share without atomic rename will
     * fall back to a plain move rather than fail.
     */
    private Path workingDirectory = Path.of("allocation-data");

    /** Directory holding {@code <ruleCode>.json} rule documents. */
    private Path rulesDirectory = Path.of("allocation-rules");

    /**
     * Default pool-level parallelism for runs that do not specify their own.
     *
     * <p>Never changes the output — only the wall clock.
     */
    private int workers = 1;

    /**
     * Rows a stage buffer may hold in memory before it spills to a temp file.
     *
     * <p>The one setting that decides whether a very large run finishes: peak heap tracks this number,
     * not the input size. Lower it in a small container; raise it to avoid disk I/O in a batch job.
     */
    private long maxRowsInMemory = Executor.Options.DEFAULT_MAX_ROWS_IN_MEMORY;

    /**
     * How many runs may be queued before submissions are refused with {@code ALLOC_007}.
     *
     * <p>A bound is not a throttle: it is the difference between "busy" and an out-of-memory outage
     * caused by a thousand queued runs each holding an input.
     */
    private int queueCapacity = 16;

    /**
     * Whether to mark runs left unfinished by a previous process as {@code FAILED} at startup.
     *
     * <p>Off by default, because it is only correct when one process owns the database: the sweep treats
     * "started before this process booted" as proof that nobody is working on the run, which in a
     * multi-instance deployment would terminate another instance's live run on paper. Turn it on for the
     * ordinary single-instance deployment, where the alternative is a record that says {@code RUNNING}
     * for ever.
     */
    private boolean recoverInterruptedRuns = false;

    /** Metrics settings, under {@code allocation.metrics}. */
    private final Metrics metrics = new Metrics();

    private final Web web = new Web();
    private final Preview preview = new Preview();

    public Storage getStorage() {
        return storage;
    }

    public void setStorage(Storage storage) {
        this.storage = storage;
    }

    public boolean isRetainProvenance() {
        return retainProvenance;
    }

    public void setRetainProvenance(boolean retainProvenance) {
        this.retainProvenance = retainProvenance;
    }

    public String getDataSourceBeanName() {
        return dataSourceBeanName;
    }

    public void setDataSourceBeanName(String dataSourceBeanName) {
        this.dataSourceBeanName = dataSourceBeanName;
    }

    public Path getWorkingDirectory() {
        return workingDirectory;
    }

    public void setWorkingDirectory(Path workingDirectory) {
        this.workingDirectory = workingDirectory;
    }

    public Path getRulesDirectory() {
        return rulesDirectory;
    }

    public void setRulesDirectory(Path rulesDirectory) {
        this.rulesDirectory = rulesDirectory;
    }

    public int getWorkers() {
        return workers;
    }

    public void setWorkers(int workers) {
        this.workers = workers;
    }

    public long getMaxRowsInMemory() {
        return maxRowsInMemory;
    }

    public void setMaxRowsInMemory(long maxRowsInMemory) {
        this.maxRowsInMemory = maxRowsInMemory;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public boolean isRecoverInterruptedRuns() {
        return recoverInterruptedRuns;
    }

    public void setRecoverInterruptedRuns(boolean recoverInterruptedRuns) {
        this.recoverInterruptedRuns = recoverInterruptedRuns;
    }

    public Metrics getMetrics() {
        return metrics;
    }

    public Web getWeb() {
        return web;
    }

    public Preview getPreview() {
        return preview;
    }

    /** Capacity limits shared by Java and HTTP callers of the starter's engine. */
    public static class Preview {
        private int maxAmountRows = PreviewLimits.defaults().maxAmountRows();
        private int maxDriverRows = PreviewLimits.defaults().maxDriverRows();
        private int maxGeneratedRows = PreviewLimits.defaults().maxGeneratedRows();
        private int maxDriverEvaluations = PreviewLimits.defaults().maxDriverEvaluations();
        private int maxConcurrent = PreviewLimits.defaults().maxConcurrent();

        public int getMaxAmountRows() {
            return maxAmountRows;
        }

        public void setMaxAmountRows(int maxAmountRows) {
            this.maxAmountRows = maxAmountRows;
        }

        public int getMaxDriverRows() {
            return maxDriverRows;
        }

        public void setMaxDriverRows(int maxDriverRows) {
            this.maxDriverRows = maxDriverRows;
        }

        public int getMaxGeneratedRows() {
            return maxGeneratedRows;
        }

        public void setMaxGeneratedRows(int maxGeneratedRows) {
            this.maxGeneratedRows = maxGeneratedRows;
        }

        public int getMaxDriverEvaluations() {
            return maxDriverEvaluations;
        }

        public void setMaxDriverEvaluations(int maxDriverEvaluations) {
            this.maxDriverEvaluations = maxDriverEvaluations;
        }

        public int getMaxConcurrent() {
            return maxConcurrent;
        }

        public void setMaxConcurrent(int maxConcurrent) {
            this.maxConcurrent = maxConcurrent;
        }

        PreviewLimits limits() {
            return new PreviewLimits(maxAmountRows, maxDriverRows, maxGeneratedRows, maxDriverEvaluations, maxConcurrent);
        }
    }

    /** Settings for the optional HTTP binding. */
    public static class Web {

        private boolean enabled;
        private boolean allowUnauthenticated;
        private Map<String, Path> csvSources = Map.of();
        private Map<String, Path> csvReferences = Map.of();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isAllowUnauthenticated() {
            return allowUnauthenticated;
        }

        public void setAllowUnauthenticated(boolean allowUnauthenticated) {
            this.allowUnauthenticated = allowUnauthenticated;
        }

        public Map<String, Path> getCsvSources() {
            return csvSources;
        }

        public void setCsvSources(Map<String, Path> csvSources) {
            this.csvSources = Map.copyOf(csvSources);
        }

        public Map<String, Path> getCsvReferences() {
            return csvReferences;
        }

        public void setCsvReferences(Map<String, Path> csvReferences) {
            this.csvReferences = Map.copyOf(csvReferences);
        }

        public AllocationDatasetResolver registeredDatasets() {
            Map<String, Path> sources = csvSources;
            Map<String, Path> references = csvReferences;
            return (kind, id) -> Optional.ofNullable(
                    (kind == AllocationDatasetResolver.Kind.SOURCE ? sources : references).get(id));
        }
    }

    /**
     * Whether to publish run lifecycle metrics to the {@code MeterRegistry} the application already has.
     *
     * <p>On by default, because the meters are a handful of counters and two timers updated once per run,
     * not once per row — the cost is invisible next to the run itself. Off is for the deployment that
     * counts nothing else and does not want a series with no reader.
     *
     * <p>Nothing happens without a {@code MeterRegistry} bean, so this only matters to an application
     * that has actuator (or micrometer directly) on the classpath.
     */
    public static class Metrics {

        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }
}
