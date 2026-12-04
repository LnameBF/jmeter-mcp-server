package com.opc.jmeter.mcp.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.apache.jmeter.report.dashboard.ReportGenerator;
import org.apache.jmeter.util.JMeterUtils;

import com.opc.jmeter.mcp.config.SafetyConfig;
import com.opc.jmeter.mcp.runtime.JMeterBootstrap;

/**
 * Parses JMeter CSV JTL result files, computes comprehensive performance KPIs, detects
 * bottlenecks/regressions, and invokes JMeter's native {@link ReportGenerator} for HTML dashboards.
 */
public final class JtlAnalyzer {

    private final SafetyConfig safetyConfig;

    public JtlAnalyzer(SafetyConfig safetyConfig) {
        this.safetyConfig = safetyConfig;
    }

    public Map<String, Object> analyzeJtl(
            String jtlPath,
            Double p95ThresholdMs,
            Double errorRateThresholdPercent) throws IOException {
        Path file = safetyConfig.resolvePath(jtlPath);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("JTL file not found: " + file);
        }

        double p95Limit = p95ThresholdMs != null && p95ThresholdMs > 0 ? p95ThresholdMs : 1000.0;
        double errLimit = errorRateThresholdPercent != null && errorRateThresholdPercent >= 0 ? errorRateThresholdPercent : 1.0;

        ParsedJtl parsed = parseCsvJtl(file);
        Map<String, Object> overall = buildStats(parsed.allSamples);

        List<Map<String, Object>> byLabel = new ArrayList<>();
        for (Map.Entry<String, List<SampleRow>> entry : parsed.byLabel.entrySet()) {
            Map<String, Object> s = buildStats(entry.getValue());
            s.put("label", entry.getKey());
            byLabel.add(s);
        }
        byLabel.sort(Comparator.comparingDouble((Map<String, Object> m) -> ((Number) m.get("p95Ms")).doubleValue()).reversed());

        List<Map<String, Object>> topErrors = buildTopErrors(parsed.allSamples, 15);
        List<Map<String, Object>> bottlenecks = detectBottlenecks(parsed, byLabel, p95Limit, errLimit);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jtlPath", file.toString());
        result.put("overall", overall);
        result.put("endpoints", byLabel);
        result.put("topErrors", topErrors);
        result.put("bottlenecks", bottlenecks);
        result.put("thresholds", Map.of(
                "p95ThresholdMs", p95Limit,
                "errorRateThresholdPercent", errLimit));
        return result;
    }

    public Map<String, Object> compareRuns(String baselineJtlPath, String candidateJtlPath) throws IOException {
        Path baseFile = safetyConfig.resolvePath(baselineJtlPath);
        Path candFile = safetyConfig.resolvePath(candidateJtlPath);
        if (!Files.isRegularFile(baseFile)) {
            throw new IllegalArgumentException("Baseline JTL not found: " + baseFile);
        }
        if (!Files.isRegularFile(candFile)) {
            throw new IllegalArgumentException("Candidate JTL not found: " + candFile);
        }

        ParsedJtl base = parseCsvJtl(baseFile);
        ParsedJtl cand = parseCsvJtl(candFile);

        Map<String, Object> baseOverall = buildStats(base.allSamples);
        Map<String, Object> candOverall = buildStats(cand.allSamples);

        List<String> regressions = new ArrayList<>();
        Map<String, Object> overallDiff = diffStats("OVERALL", baseOverall, candOverall, regressions);

        Set<String> allLabels = new LinkedHashSet<>();
        allLabels.addAll(base.byLabel.keySet());
        allLabels.addAll(cand.byLabel.keySet());

        List<Map<String, Object>> endpointDiffs = new ArrayList<>();
        for (String label : allLabels) {
            List<SampleRow> bRows = base.byLabel.getOrDefault(label, List.of());
            List<SampleRow> cRows = cand.byLabel.getOrDefault(label, List.of());
            Map<String, Object> diff = diffStats(label, buildStats(bRows), buildStats(cRows), regressions);
            endpointDiffs.add(diff);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("baselineJtl", baseFile.toString());
        result.put("candidateJtl", candFile.toString());
        result.put("overallComparison", overallDiff);
        result.put("endpointComparisons", endpointDiffs);
        result.put("hasRegressions", !regressions.isEmpty());
        result.put("regressions", regressions);
        return result;
    }

    public Map<String, Object> generateHtmlReport(String jtlPath, String outputDir) throws IOException {
        JMeterBootstrap.ensureInitialized(safetyConfig.getEmbeddedJmeterHome());
        Path jtlFile = safetyConfig.resolvePath(jtlPath);
        if (!Files.isRegularFile(jtlFile)) {
            throw new IllegalArgumentException("JTL file not found: " + jtlFile);
        }
        Path targetDir;
        if (outputDir != null && !outputDir.isBlank()) {
            targetDir = safetyConfig.resolvePath(outputDir);
        } else {
            targetDir = jtlFile.getParent().resolve("html-report");
        }

        // ReportGenerator requires output directory to be empty or non-existent
        if (Files.exists(targetDir)) {
            try (Stream<Path> walk = Files.walk(targetDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // best effort
                    }
                });
            }
        }
        Files.createDirectories(targetDir);

        synchronized (JtlAnalyzer.class) {
            String outDirStr = targetDir.toAbsolutePath().toString();
            JMeterUtils.setProperty("jmeter.reportgenerator.exporter.html.property.output_dir", outDirStr);
            JMeterUtils.setProperty("jmeter.reportgenerator.exporter.json.property.output_dir", outDirStr);
            try {
                ReportGenerator generator = new ReportGenerator(jtlFile.toAbsolutePath().toString(), null);
                generator.generate();
            } catch (Exception e) {
                throw new IOException("Failed to generate JMeter HTML report: " + e.getMessage(), e);
            }
        }

        Path indexHtml = targetDir.resolve("index.html");
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("jtlPath", jtlFile.toString());
        res.put("reportDir", targetDir.toString());
        res.put("indexHtml", indexHtml.toString());
        res.put("generated", Files.isRegularFile(indexHtml));
        return res;
    }

    private Map<String, Object> diffStats(
            String label,
            Map<String, Object> base,
            Map<String, Object> cand,
            List<String> regressions) {
        double baseAvg = num(base, "avgMs");
        double candAvg = num(cand, "avgMs");
        double baseP95 = num(base, "p95Ms");
        double candP95 = num(cand, "p95Ms");
        double baseP99 = num(base, "p99Ms");
        double candP99 = num(cand, "p99Ms");
        double baseTps = num(base, "throughputTps");
        double candTps = num(cand, "throughputTps");
        double baseErr = num(base, "errorRatePercent");
        double candErr = num(cand, "errorRatePercent");

        double p95PctChange = pctChange(baseP95, candP95);
        double avgPctChange = pctChange(baseAvg, candAvg);
        double tpsPctChange = pctChange(baseTps, candTps);
        double errDelta = round2(candErr - baseErr);

        if (baseP95 > 0 && p95PctChange > 15.0) {
            regressions.add(label + ": P95 latency regressed by +" + p95PctChange + "% (" + baseP95 + "ms -> " + candP95 + "ms)");
        }
        if (baseTps > 0 && tpsPctChange < -10.0) {
            regressions.add(label + ": Throughput dropped by " + tpsPctChange + "% (" + baseTps + " -> " + candTps + " TPS)");
        }
        if (errDelta > 0.5) {
            regressions.add(label + ": Error rate increased by +" + errDelta + "% (" + baseErr + "% -> " + candErr + "%)");
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("baselineSamples", base.get("totalSamples"));
        m.put("candidateSamples", cand.get("totalSamples"));
        m.put("avgMs", Map.of("baseline", baseAvg, "candidate", candAvg, "changePercent", avgPctChange));
        m.put("p95Ms", Map.of("baseline", baseP95, "candidate", candP95, "changePercent", p95PctChange));
        m.put("p99Ms", Map.of("baseline", baseP99, "candidate", candP99, "changePercent", pctChange(baseP99, candP99)));
        m.put("throughputTps", Map.of("baseline", baseTps, "candidate", candTps, "changePercent", tpsPctChange));
        m.put("errorRatePercent", Map.of("baseline", baseErr, "candidate", candErr, "deltaPercent", errDelta));
        return m;
    }

    private List<Map<String, Object>> detectBottlenecks(
            ParsedJtl parsed,
            List<Map<String, Object>> endpoints,
            double p95Limit,
            double errLimit) {
        List<Map<String, Object>> findings = new ArrayList<>();
        for (Map<String, Object> ep : endpoints) {
            String label = String.valueOf(ep.get("label"));
            double errRate = num(ep, "errorRatePercent");
            double p95 = num(ep, "p95Ms");
            double p99 = num(ep, "p99Ms");
            double p50 = num(ep, "p50Ms");
            double avgMs = num(ep, "avgMs");
            double avgConnect = num(ep, "avgConnectMs");

            if (errRate > errLimit) {
                findings.add(finding("HIGH", "HIGH_ERROR_RATE", label,
                        "Error rate is " + errRate + "% (threshold " + errLimit + "%)",
                        "Inspect topErrors and run dry_run_jmx to inspect failing status codes and response bodies."));
            }
            if (p95 > p95Limit) {
                findings.add(finding("HIGH", "HIGH_P95_LATENCY", label,
                        "P95 latency is " + p95 + "ms (threshold " + p95Limit + "ms)",
                        "Profile slow backend queries, downstream calls, or thread pool saturation on this endpoint."));
            }
            if (p50 >= 5.0 && p99 / p50 >= 5.0) {
                findings.add(finding("MEDIUM", "TAIL_LATENCY_SKEW", label,
                        "Severe tail latency skew: P99=" + p99 + "ms vs P50=" + p50 + "ms (ratio " + round2(p99 / p50) + "x)",
                        "Check GC pauses, DB lock contention, cold caches, or sporadic downstream timeouts."));
            }
            if (avgMs >= 10.0 && avgConnect / avgMs >= 0.3) {
                findings.add(finding("MEDIUM", "HIGH_CONNECT_OVERHEAD", label,
                        "Average connect time (" + avgConnect + "ms) accounts for " + round2((avgConnect / avgMs) * 100.0)
                                + "% of total response time",
                        "Verify HTTP Keep-Alive, TLS session reuse, DNS caching, or load balancer connection limits."));
            }
        }

        // Check temporal degradation (first half vs second half avg response time)
        if (parsed.allSamples.size() >= 20) {
            List<SampleRow> chronological = new ArrayList<>(parsed.allSamples);
            chronological.sort(Comparator.comparingLong(r -> r.timestamp));
            int mid = chronological.size() / 2;
            double firstHalfAvg = chronological.subList(0, mid).stream().mapToLong(r -> r.elapsed).average().orElse(0);
            double secondHalfAvg = chronological.subList(mid, chronological.size()).stream().mapToLong(r -> r.elapsed).average().orElse(0);
            if (firstHalfAvg >= 5.0 && secondHalfAvg > firstHalfAvg * 1.4) {
                findings.add(finding("MEDIUM", "LATENCY_DEGRADATION_OVER_TIME", "OVERALL",
                        "Latency increased from " + round2(firstHalfAvg) + "ms (first half) to "
                                + round2(secondHalfAvg) + "ms (second half)",
                        "Possible resource exhaustion, queue buildup, connection leak, or memory pressure under sustained load."));
            }
        }
        return findings;
    }

    private Map<String, Object> finding(String severity, String code, String target, String detail, String recommendation) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("severity", severity);
        m.put("code", code);
        m.put("target", target);
        m.put("detail", detail);
        m.put("recommendation", recommendation);
        return m;
    }

    private List<Map<String, Object>> buildTopErrors(List<SampleRow> rows, int limit) {
        Map<String, Long> counts = new HashMap<>();
        long totalErrors = 0;
        for (SampleRow r : rows) {
            if (!r.success) {
                totalErrors++;
                String reason = r.failureMessage != null && !r.failureMessage.isBlank()
                        ? r.failureMessage
                        : r.responseMessage;
                String key = r.label + " | HTTP " + r.responseCode + " | " + (reason != null ? reason : "");
                counts.merge(key, 1L, Long::sum);
            }
        }
        final long errDenom = Math.max(1L, totalErrors);
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(limit)
                .map(e -> {
                    String[] parts = e.getKey().split(" \\| ", 3);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("label", parts.length > 0 ? parts[0] : "");
                    m.put("responseCode", parts.length > 1 ? parts[1].replace("HTTP ", "") : "");
                    m.put("message", parts.length > 2 ? parts[2] : "");
                    m.put("count", e.getValue());
                    m.put("shareOfErrorsPercent", round2((e.getValue() * 100.0) / errDenom));
                    return m;
                })
                .toList();
    }

    private Map<String, Object> buildStats(List<SampleRow> rows) {
        Map<String, Object> m = new LinkedHashMap<>();
        int n = rows.size();
        if (n == 0) {
            m.put("totalSamples", 0);
            m.put("successSamples", 0);
            m.put("errorSamples", 0);
            m.put("errorRatePercent", 0.0);
            m.put("durationSeconds", 0.0);
            m.put("throughputTps", 0.0);
            m.put("avgMs", 0.0);
            m.put("minMs", 0);
            m.put("p50Ms", 0.0);
            m.put("p90Ms", 0.0);
            m.put("p95Ms", 0.0);
            m.put("p99Ms", 0.0);
            m.put("maxMs", 0);
            m.put("avgLatencyMs", 0.0);
            m.put("avgConnectMs", 0.0);
            m.put("totalBytes", 0L);
            m.put("peakActiveThreads", 0);
            return m;
        }

        long[] elapsed = new long[n];
        long sumElapsed = 0;
        long sumLatency = 0;
        long sumConnect = 0;
        long totalBytes = 0;
        long success = 0;
        long minTs = Long.MAX_VALUE;
        long maxEndTs = Long.MIN_VALUE;
        int peakThreads = 0;

        for (int i = 0; i < n; i++) {
            SampleRow r = rows.get(i);
            elapsed[i] = r.elapsed;
            sumElapsed += r.elapsed;
            sumLatency += r.latency;
            sumConnect += r.connect;
            totalBytes += r.bytes;
            if (r.success) {
                success++;
            }
            minTs = Math.min(minTs, r.timestamp);
            maxEndTs = Math.max(maxEndTs, r.timestamp + r.elapsed);
            peakThreads = Math.max(peakThreads, r.allThreads);
        }

        Arrays.sort(elapsed);
        long errors = n - success;
        double durationSec = Math.max(0.001, (maxEndTs - minTs) / 1000.0);
        double tps = n / durationSec;
        double kbPerSec = (totalBytes / 1024.0) / durationSec;

        m.put("totalSamples", n);
        m.put("successSamples", success);
        m.put("errorSamples", errors);
        m.put("errorRatePercent", round2((errors * 100.0) / n));
        m.put("durationSeconds", round2(durationSec));
        m.put("throughputTps", round2(tps));
        m.put("avgMs", round2((double) sumElapsed / n));
        m.put("minMs", elapsed[0]);
        m.put("p50Ms", round2(percentile(elapsed, 50)));
        m.put("p90Ms", round2(percentile(elapsed, 90)));
        m.put("p95Ms", round2(percentile(elapsed, 95)));
        m.put("p99Ms", round2(percentile(elapsed, 99)));
        m.put("maxMs", elapsed[n - 1]);
        m.put("avgLatencyMs", round2((double) sumLatency / n));
        m.put("avgConnectMs", round2((double) sumConnect / n));
        m.put("totalBytes", totalBytes);
        m.put("receivedKBPerSec", round2(kbPerSec));
        m.put("peakActiveThreads", peakThreads);
        return m;
    }

    private ParsedJtl parseCsvJtl(Path file) throws IOException {
        List<SampleRow> all = new ArrayList<>();
        Map<String, List<SampleRow>> byLabel = new LinkedHashMap<>();

        try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String headerLine = br.readLine();
            if (headerLine == null || headerLine.isBlank()) {
                return new ParsedJtl(all, byLabel);
            }
            List<String> headers = parseCsvLine(headerLine);
            Map<String, Integer> col = new HashMap<>();
            boolean hasHeader = headers.contains("timeStamp") || headers.contains("elapsed") || headers.contains("label");
            if (hasHeader) {
                for (int i = 0; i < headers.size(); i++) {
                    col.put(headers.get(i).trim(), i);
                }
            } else {
                // Default JMeter CSV column order if no header row
                String[] defaults = {"timeStamp", "elapsed", "label", "responseCode", "responseMessage",
                        "threadName", "dataType", "success", "failureMessage", "bytes", "sentBytes",
                        "grpThreads", "allThreads", "URL", "Latency", "IdleTime", "Connect"};
                for (int i = 0; i < defaults.length; i++) {
                    col.put(defaults[i], i);
                }
                addParsedRow(headers, col, all, byLabel);
            }

            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> fields = parseCsvLine(line);
                addParsedRow(fields, col, all, byLabel);
            }
        }
        return new ParsedJtl(all, byLabel);
    }

    private void addParsedRow(
            List<String> fields,
            Map<String, Integer> col,
            List<SampleRow> all,
            Map<String, List<SampleRow>> byLabel) {
        long ts = parseLong(getField(fields, col, "timeStamp"), 0L);
        long elapsed = parseLong(getField(fields, col, "elapsed"), 0L);
        String label = getField(fields, col, "label");
        if (label == null || label.isEmpty()) {
            label = "<unnamed>";
        }
        String responseCode = nonNull(getField(fields, col, "responseCode"));
        String responseMessage = nonNull(getField(fields, col, "responseMessage"));
        boolean success = Boolean.parseBoolean(nonNull(getField(fields, col, "success")));
        String failureMessage = nonNull(getField(fields, col, "failureMessage"));
        long bytes = parseLong(getField(fields, col, "bytes"), 0L);
        long latency = parseLong(getField(fields, col, "Latency"), 0L);
        long connect = parseLong(getField(fields, col, "Connect"), 0L);
        int allThreads = (int) parseLong(getField(fields, col, "allThreads"), 1L);

        SampleRow row = new SampleRow(ts, elapsed, label, responseCode, responseMessage,
                success, failureMessage, bytes, latency, connect, allThreads);
        all.add(row);
        byLabel.computeIfAbsent(label, k -> new ArrayList<>()).add(row);
    }

    private static List<String> parseCsvLine(String line) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    current.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    result.add(current.toString());
                    current.setLength(0);
                } else {
                    current.append(c);
                }
            }
        }
        result.add(current.toString());
        return result;
    }

    private static String getField(List<String> fields, Map<String, Integer> col, String name) {
        Integer idx = col.get(name);
        if (idx == null || idx < 0 || idx >= fields.size()) {
            return null;
        }
        return fields.get(idx);
    }

    private static long parseLong(String s, long defaultVal) {
        if (s == null || s.isBlank()) {
            return defaultVal;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static double percentile(long[] sorted, double p) {
        if (sorted.length == 0) {
            return 0.0;
        }
        if (sorted.length == 1) {
            return sorted[0];
        }
        double rank = (p / 100.0) * (sorted.length - 1);
        int lo = (int) Math.floor(rank);
        int hi = (int) Math.ceil(rank);
        if (lo == hi) {
            return sorted[lo];
        }
        double frac = rank - lo;
        return sorted[lo] + frac * (sorted[hi] - sorted[lo]);
    }

    private static double num(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static double pctChange(double base, double cand) {
        if (base == 0.0) {
            return cand == 0.0 ? 0.0 : 100.0;
        }
        return round2(((cand - base) / base) * 100.0);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private record ParsedJtl(List<SampleRow> allSamples, Map<String, List<SampleRow>> byLabel) {
    }

    private record SampleRow(
            long timestamp,
            long elapsed,
            String label,
            String responseCode,
            String responseMessage,
            boolean success,
            String failureMessage,
            long bytes,
            long latency,
            long connect,
            int allThreads) {
    }
}
