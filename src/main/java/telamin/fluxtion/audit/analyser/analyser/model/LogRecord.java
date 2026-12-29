package telamin.fluxtion.audit.analyser.analyser.model;

import java.util.List;
import java.util.function.Supplier;

/**
 * A single parsed {@code eventLogRecord}. Scalar fields are parsed eagerly; {@link #nodeLogs()} is
 * parsed lazily on first access (from the record's raw text) and memoised, so browsing/filtering the
 * table never pays for node-log parsing.
 *
 * <p>Times are epoch millis or {@code null} when absent; {@code eventTime == -1} is normalised to
 * {@code null} (non event-driven cycle).
 */
public final class LogRecord {

    private final long fileOffset;
    private final int byteLength;

    private final Long eventTime;
    private final Long logTime;
    private final Long endTime;
    private final String groupingId;
    private final String event;
    /**
     * The fully-qualified event type, or null when the source did not carry one. Binary logs record
     * {@code Class.getName()}; the text record has always written only the simple name. This is the
     * IDENTITY the scorer's G9 guard compares - a simple name is not one when packages differ - kept
     * apart from {@link #event} so nothing that matches the simple name literally changes.
     */
    private final String eventType;
    /** Null means the record makes no failure claim; absence is never inferred success. */
    private final Boolean failed;
    private final String failure;
    /** The grammar this record's text was parsed under - the reader's declaration, carried so consumers can decide applicability. */
    private final telamin.fluxtion.audit.analyser.analyser.spi.AuditLogReader.TextEncoding textEncoding;
    /**
     * True when the record's OWN text selected {@link #textEncoding} ({@code textEncoding: QUOTED_SCALARS}, format-spec
     * §3a) under a reader that declares the legacy grammar - a text log written by a runtime that quotes. Metadata,
     * never a node entry or a header field.
     */
    private final boolean recordDeclaredEncoding;
    private final String eventToString;
    private final String thread;
    private final String logger;
    private final String level;
    private final String headerTime;

    private final EventKind kind;
    private final String callback;         // method name when eventToString is a signature, else null
    private final String declaringType;    // FQN of the declaring class of the callback, else null
    private final String eventDimension;   // callback != null ? callback : event
    private final int nodeLogsCount;       // number of node-log items (cheap, no value parsing)
    private final boolean hasNaN;          // node-logs contain a NaN value (anomaly cue)
    private final boolean hasBreach;       // node-logs contain a "...Breach: true" (anomaly cue)
    /**
     * UPS-1: the 1-based line, within {@link #rawText()}, where this record's own structure breaks — a value written
     * unquoted with a line break in it — or 0 for a whole record. A broken record's node logs are NOT READ, which is
     * not the same as "no node logged": surfaces say which.
     */
    private final int brokenAtLine;

    private final String rawText;
    private final Supplier<NodeLogData> nodeLogDataSupplier;
    private volatile NodeLogData nodeLogData;   // entries and positions memoised together

    private LogRecord(Builder b) {
        this.brokenAtLine = b.brokenAtLine;
        this.fileOffset = b.fileOffset;
        this.byteLength = b.byteLength;
        this.eventTime = b.eventTime;
        this.logTime = b.logTime;
        this.endTime = b.endTime;
        this.groupingId = b.groupingId;
        this.event = b.event;
        this.eventType = b.eventType;
        this.failed = b.failed;
        this.failure = b.failure;
        this.textEncoding = b.textEncoding == null
                ? telamin.fluxtion.audit.analyser.analyser.spi.AuditLogReader.TextEncoding.LEGACY : b.textEncoding;
        this.recordDeclaredEncoding = b.recordDeclaredEncoding;
        this.eventToString = b.eventToString;
        this.thread = b.thread;
        this.logger = b.logger;
        this.level = b.level;
        this.headerTime = b.headerTime;
        this.kind = b.kind;
        this.callback = b.callback;
        this.declaringType = b.declaringType;
        this.eventDimension = b.eventDimension;
        this.nodeLogsCount = b.nodeLogsCount;
        this.hasNaN = b.hasNaN;
        this.hasBreach = b.hasBreach;
        this.rawText = b.rawText;
        Supplier<List<NodeLog>> suppliedNodes = b.nodeLogsSupplier;
        this.nodeLogDataSupplier = b.nodeLogDataSupplier != null ? b.nodeLogDataSupplier : () -> {
            List<NodeLog> nodes = suppliedNodes == null ? List.of() : suppliedNodes.get();
            return new NodeLogData(nodes == null ? List.of() : nodes, List.of());
        };
    }

    /** Lazily parses (once) and returns the node-logs for this record. Never {@code null}. */
    public List<NodeLog> nodeLogs() {
        return nodeLogData().nodes();
    }

    /** No source span means no exact-key claim; hand-built records and multiline items may have none. */
    public NodeLogData.KeySpan keyAt(int rawOffset) {
        for (var span : nodeLogData().keySpans()) {
            if (span.start() <= rawOffset && rawOffset < span.end()) return span;
        }
        return null;
    }

    private NodeLogData nodeLogData() {
        NodeLogData local = nodeLogData;
        if (local == null) {
            synchronized (this) {
                local = nodeLogData;
                if (local == null) {
                    local = nodeLogDataSupplier.get();
                    if (local == null) local = new NodeLogData(List.of(), List.of());
                    nodeLogData = local;
                }
            }
        }
        return local;
    }

    public long fileOffset()      { return fileOffset; }
    public int  byteLength()      { return byteLength; }
    public Long eventTime()       { return eventTime; }
    public Long logTime()         { return logTime; }
    public Long endTime()         { return endTime; }
    public String groupingId()    { return groupingId; }
    public String event()         { return event; }
    public String eventType()     { return eventType; }
    public Boolean failed()       { return failed; }
    public String failure()       { return failure; }
    public telamin.fluxtion.audit.analyser.analyser.spi.AuditLogReader.TextEncoding textEncoding() { return textEncoding; }
    /** @see #recordDeclaredEncoding */
    public boolean recordDeclaredEncoding() { return recordDeclaredEncoding; }
    /**
     * Whether this record came from a reader that declares the legacy grammar - a TEXT log - whatever grammar the
     * record itself then selected. The text runtime's conventions (invocation tracing's {@code method} run) apply to
     * such a record; a reader that declares the quoted grammar for every record (the binary reader) has none.
     */
    public boolean textReaderRecord() {
        return textEncoding == telamin.fluxtion.audit.analyser.analyser.spi.AuditLogReader.TextEncoding.LEGACY
                || recordDeclaredEncoding;
    }
    public String eventToString() { return eventToString; }
    public String thread()        { return thread; }
    public String logger()        { return logger; }
    public String level()         { return level; }
    public String headerTime()    { return headerTime; }
    public EventKind kind()       { return kind; }
    public String callback()      { return callback; }
    public String declaringType() { return declaringType; }
    public String eventDimension(){ return eventDimension; }
    public int nodeLogsCount()    { return nodeLogsCount; }
    public boolean hasNaN()       { return hasNaN; }
    public boolean hasBreach()    { return hasBreach; }
    public String rawText()       { return rawText; }
    /** 0 for a whole record; otherwise the line where its structure breaks and its node logs were not read (UPS-1). */
    public int brokenAtLine()     { return brokenAtLine; }

    public static Builder builder() { return new Builder(); }

    /** Mutable builder used by the parser (and tests). */
    public static final class Builder {
        private int brokenAtLine;
        private long fileOffset;
        private int byteLength;
        private Long eventTime, logTime, endTime;
        private String groupingId, event, eventType, eventToString, thread, logger, level, headerTime;
        private telamin.fluxtion.audit.analyser.analyser.spi.AuditLogReader.TextEncoding textEncoding;
        private boolean recordDeclaredEncoding;
        private Boolean failed;
        private String failure;
        private EventKind kind = EventKind.OK;
        private String callback, declaringType, eventDimension;
        private int nodeLogsCount;
        private boolean hasNaN, hasBreach;
        private String rawText;
        private Supplier<List<NodeLog>> nodeLogsSupplier;
        private Supplier<NodeLogData> nodeLogDataSupplier;

        public Builder fileOffset(long v) { this.fileOffset = v; return this; }
        public Builder byteLength(int v) { this.byteLength = v; return this; }
        public Builder eventTime(Long v) { this.eventTime = v; return this; }
        public Builder logTime(Long v) { this.logTime = v; return this; }
        public Builder endTime(Long v) { this.endTime = v; return this; }
        public Builder groupingId(String v) { this.groupingId = v; return this; }
        public Builder event(String v) { this.event = v; return this; }
        public Builder eventType(String v) { this.eventType = v; return this; }
        public Builder failed(Boolean v) { this.failed = v; return this; }
        public Builder failure(String v) { this.failure = v; return this; }
        public Builder textEncoding(telamin.fluxtion.audit.analyser.analyser.spi.AuditLogReader.TextEncoding v) { this.textEncoding = v; return this; }
        public Builder recordDeclaredEncoding(boolean v) { this.recordDeclaredEncoding = v; return this; }
        public Builder eventToString(String v) { this.eventToString = v; return this; }
        public Builder thread(String v) { this.thread = v; return this; }
        public Builder logger(String v) { this.logger = v; return this; }
        public Builder level(String v) { this.level = v; return this; }
        public Builder headerTime(String v) { this.headerTime = v; return this; }
        public Builder kind(EventKind v) { this.kind = v; return this; }
        public Builder callback(String v) { this.callback = v; return this; }
        public Builder declaringType(String v) { this.declaringType = v; return this; }
        public Builder eventDimension(String v) { this.eventDimension = v; return this; }
        public Builder nodeLogsCount(int v) { this.nodeLogsCount = v; return this; }
        public Builder hasNaN(boolean v) { this.hasNaN = v; return this; }
        public Builder hasBreach(boolean v) { this.hasBreach = v; return this; }
        public Builder rawText(String v) { this.rawText = v; return this; }
        public Builder brokenAtLine(int v) { this.brokenAtLine = v; return this; }
        public Builder nodeLogsSupplier(Supplier<List<NodeLog>> v) { this.nodeLogsSupplier = v; return this; }
        public Builder nodeLogDataSupplier(Supplier<NodeLogData> v) { this.nodeLogDataSupplier = v; return this; }

        public LogRecord build() { return new LogRecord(this); }
    }
}
