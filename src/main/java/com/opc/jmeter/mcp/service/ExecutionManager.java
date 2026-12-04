package com.opc.jmeter.mcp.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.opc.jmeter.mcp.config.SafetyConfig;
import com.opc.jmeter.mcp.remote.RemoteWorkerClient;
import com.opc.jmeter.mcp.runtime.JMeterBootstrap;
import com.opc.jmeter.mcp.worker.JMeterWorkerMain;

/**
 * Manages asynchronous JMeter load test executions:
 * <ul>
 *   <li>{@code executionTarget="local"} + {@code engineMode="embedded"}: isolated local child JVM using bundled JMeter 5.6.3</li>
 *   <li>{@code executionTarget="local"} + {@code engineMode="external"}: user's local installed JMeter CLI (supports custom plugins in {@code lib/ext})</li>
 *   <li>{@code executionTarget="remote"}: dispatched to a remote {@link com.opc.jmeter.mcp.remote.RemoteWorkerServer} with automatic JTL sync</li>
 * </ul>
 */
public final class ExecutionManager {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter RUN_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);
    private static final String REMOTE_META_FILE = "remote-meta.json";
    private static final String EXTERNAL_META_FILE = "external-meta.json";

    private final SafetyConfig safetyConfig;
    private final JmxService jmxService;
    private final Map<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();

    public ExecutionManager(SafetyConfig safetyConfig, JmxService jmxService) {
        this.safetyConfig = safetyConfig;
        this.jmxService = jmxService;

        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdownAllWorkers, "mcp-worker-cleanup"));
    }

    private record ActiveRun(
            String runId,
            String engineMode,
            Process process,
            Path runDir,
            Path jmxPath,
            Path jtlPath,
            Path statusPath,
            Path logPath,
            int udpShutdownPort,
            Instant startedAt) {
    }

    public Map<String, Object> startTestRun(
            String jmxPath,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb) throws IOException {
        return startTestRun(jmxPath, runName, jmeterProperties, maxHeapMb, null, null);
    }

    public Map<String, Object> startTestRun(
            String jmxPath,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb,
            String executionTarget) throws IOException {
        return startTestRun(jmxPath, runName, jmeterProperties, maxHeapMb, executionTarget, null);
    }

    public Map<String, Object> startTestRun(
            String jmxPath,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb,
            String executionTarget,
            String engineMode) throws IOException {
        Path jmxFile = safetyConfig.resolvePath(jmxPath);
        if (!Files.isRegularFile(jmxFile)) {
            throw new IllegalArgumentException("JMX file not found: " + jmxFile);
        }

        String target = resolveExecutionTarget(executionTarget);
        String engine = resolveEngineMode(engineMode);

        // Enforce safety rules BEFORE launching; allow XML safety fallback for third-party plugins in external mode
        jmxService.validateJmxFileSafety(jmxFile, true, "external".equals(engine));

        if ("remote".equals(target)) {
            return startRemoteTestRun(jmxFile, runName, jmeterProperties, maxHeapMb);
        }
        if ("external".equals(engine)) {
            return startLocalExternalCliTestRun(jmxFile, runName, jmeterProperties, maxHeapMb);
        }
        return startLocalEmbeddedTestRun(jmxFile, runName, jmeterProperties, maxHeapMb);
    }

    private Map<String, Object> startLocalEmbeddedTestRun(
            Path jmxFile,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb) throws IOException {
        enforceConcurrencyLimit();

        Path runsRoot = safetyConfig.ensureRunsDir();
        String runId = allocateRunId(runName, jmxFile);
        Path runDir = runsRoot.resolve(runId);
        Files.createDirectories(runDir);

        Path jtlFile = runDir.resolve("results.jtl");
        Path statusFile = runDir.resolve("status.json");
        Path logFile = runDir.resolve("worker.log");

        int heapMb = maxHeapMb != null && maxHeapMb >= 128 ? Math.min(maxHeapMb, 4096) : 512;
        String javaExe = resolveJavaExecutable();
        String classpath = System.getProperty("java.class.path");

        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe);
        cmd.add("-Xmx" + heapMb + "m");
        cmd.add("-Djava.awt.headless=true");
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(JMeterWorkerMain.class.getName());
        cmd.add("--jmx");
        cmd.add(jmxFile.toString());
        cmd.add("--jtl");
        cmd.add(jtlFile.toString());
        cmd.add("--status");
        cmd.add(statusFile.toString());

        Path resolvedHome = JMeterBootstrap.getResolvedJmeterHome();
        if (resolvedHome != null) {
            cmd.add("--jmeter-home");
            cmd.add(resolvedHome.toString());
        } else if (safetyConfig.getEmbeddedJmeterHome() != null) {
            cmd.add("--jmeter-home");
            cmd.add(safetyConfig.getEmbeddedJmeterHome());
        }

        if (jmeterProperties != null) {
            for (Map.Entry<String, String> entry : jmeterProperties.entrySet()) {
                cmd.add("-J");
                cmd.add(entry.getKey() + "=" + entry.getValue());
            }
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(safetyConfig.getWorkspaceRoot().toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));

        Instant startedAt = Instant.now();
        Process proc = pb.start();
        ActiveRun active = new ActiveRun(runId, "embedded", proc, runDir, jmxFile, jtlFile, statusFile, logFile, -1, startedAt);
        activeRuns.put(runId, active);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("runId", runId);
        res.put("executionTarget", "local");
        res.put("engineMode", "embedded");
        res.put("state", "STARTING");
        res.put("pid", proc.pid());
        res.put("jmxPath", jmxFile.toString());
        res.put("jtlPath", jtlFile.toString());
        res.put("statusPath", statusFile.toString());
        res.put("logPath", logFile.toString());
        res.put("startedAt", startedAt.toString());
        return res;
    }

    private Map<String, Object> startLocalExternalCliTestRun(
            Path jmxFile,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb) throws IOException {
        enforceConcurrencyLimit();

        Path jmeterBin = safetyConfig.resolveExternalJmeterBin();
        if (jmeterBin == null) {
            throw new IllegalStateException(
                    "External JMeter executable not found. Configure JMETER_BIN or JMETER_HOME (or add jmeter to PATH), "
                            + "or switch engineMode to 'embedded'.");
        }

        Path runsRoot = safetyConfig.ensureRunsDir();
        String runId = allocateRunId(runName, jmxFile);
        Path runDir = runsRoot.resolve(runId);
        Files.createDirectories(runDir);

        Path jtlFile = runDir.resolve("results.jtl");
        Path jmeterLogFile = runDir.resolve("jmeter.log");
        Path consoleLogFile = runDir.resolve("worker.log");
        int udpPort = findFreeUdpPort();

        List<String> cmd = new ArrayList<>();
        String binStr = jmeterBin.toString();
        String lower = binStr.toLowerCase(Locale.ROOT);
        boolean isWinBatch = lower.endsWith(".bat") || lower.endsWith(".cmd");
        if (isWinBatch) {
            cmd.add("cmd.exe");
            cmd.add("/c");
        }
        cmd.add(binStr);
        cmd.add("-n");
        cmd.add("-t");
        cmd.add(jmxFile.toString());
        cmd.add("-l");
        cmd.add(jtlFile.toString());
        cmd.add("-j");
        cmd.add(jmeterLogFile.toString());
        cmd.add("-Jjmeterengine.nongui.port=" + udpPort);
        cmd.add("-Jjmeter.save.saveservice.output_format=csv");
        cmd.add("-Jjmeter.save.saveservice.print_field_names=true");
        cmd.add("-Jsummariser.out=false");

        if (jmeterProperties != null) {
            for (Map.Entry<String, String> entry : jmeterProperties.entrySet()) {
                cmd.add("-J" + entry.getKey() + "=" + entry.getValue());
            }
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(safetyConfig.getWorkspaceRoot().toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.to(consoleLogFile.toFile()));

        Map<String, String> env = pb.environment();
        if (safetyConfig.getExternalJmeterHome() != null) {
            env.put("JMETER_HOME", safetyConfig.getExternalJmeterHome());
        }
        if (maxHeapMb != null && maxHeapMb >= 128) {
            int boundedHeap = Math.min(maxHeapMb, 4096);
            env.put("HEAP", "-Xms128m -Xmx" + boundedHeap + "m");
        }

        Instant startedAt = Instant.now();
        Process proc = pb.start();
        ActiveRun active = new ActiveRun(runId, "external", proc, runDir, jmxFile, jtlFile, null, consoleLogFile, udpPort, startedAt);
        activeRuns.put(runId, active);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("executionTarget", "local");
        meta.put("engineMode", "external");
        meta.put("jmeterBin", binStr);
        meta.put("udpShutdownPort", udpPort);
        meta.put("pid", proc.pid());
        meta.put("jmxPath", jmxFile.toString());
        meta.put("jtlPath", jtlFile.toString());
        meta.put("jmeterLogPath", jmeterLogFile.toString());
        meta.put("logPath", consoleLogFile.toString());
        meta.put("startedAt", startedAt.toString());
        meta.put("stopRequested", false);
        MAPPER.writeValue(runDir.resolve(EXTERNAL_META_FILE).toFile(), meta);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("runId", runId);
        res.put("executionTarget", "local");
        res.put("engineMode", "external");
        res.put("jmeterBin", binStr);
        res.put("state", "RUNNING");
        res.put("pid", proc.pid());
        res.put("jmxPath", jmxFile.toString());
        res.put("jtlPath", jtlFile.toString());
        res.put("logPath", consoleLogFile.toString());
        res.put("startedAt", startedAt.toString());
        return res;
    }

    private Map<String, Object> startRemoteTestRun(
            Path jmxFile,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb) throws IOException {
        RemoteWorkerClient client = createRemoteClient(safetyConfig.getRemoteWorkerUrl());
        Map<String, Object> remoteStarted = client.startRemoteRun(jmxFile, runName, jmeterProperties, maxHeapMb);
        String remoteRunId = String.valueOf(remoteStarted.get("runId"));

        Path runsRoot = safetyConfig.ensureRunsDir();
        Path localRunDir = runsRoot.resolve(sanitizeRunId(remoteRunId));
        Files.createDirectories(localRunDir);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("executionTarget", "remote");
        meta.put("remoteRunId", remoteRunId);
        meta.put("remoteWorkerUrl", client.getBaseUrl());
        meta.put("localJmxPath", jmxFile.toString());
        meta.put("startedAt", Instant.now().toString());
        MAPPER.writeValue(localRunDir.resolve(REMOTE_META_FILE).toFile(), meta);

        Map<String, Object> res = new LinkedHashMap<>(remoteStarted);
        res.put("runId", remoteRunId);
        res.put("executionTarget", "remote");
        res.put("remoteWorkerUrl", client.getBaseUrl());
        res.put("jmxPath", jmxFile.toString());
        res.put("jtlPath", localRunDir.resolve("results.jtl").toString());
        res.put("jtlSynced", false);
        return res;
    }

    public Map<String, Object> getTestStatus(String runId) throws IOException {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
        ActiveRun active = activeRuns.get(runId);
        Path runDir = active != null ? active.runDir() : safetyConfig.getRunsDir().resolve(sanitizeRunId(runId));
        if (!Files.isDirectory(runDir)) {
            throw new IllegalArgumentException("Test run not found: " + runId);
        }

        Path remoteMetaFile = runDir.resolve(REMOTE_META_FILE);
        if (Files.isRegularFile(remoteMetaFile)) {
            return getRemoteRunStatus(runId, runDir, remoteMetaFile);
        }

        Path externalMetaFile = runDir.resolve(EXTERNAL_META_FILE);
        if (Files.isRegularFile(externalMetaFile)) {
            return getExternalCliRunStatus(runId, runDir, externalMetaFile, active);
        }

        Path statusFile = runDir.resolve("status.json");
        Path logFile = runDir.resolve("worker.log");
        Path jtlFile = runDir.resolve("results.jtl");

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("runId", runId);
        status.put("executionTarget", "local");
        status.put("engineMode", "embedded");

        if (Files.isRegularFile(statusFile)) {
            Map<String, Object> fileStatus = MAPPER.readValue(statusFile.toFile(), new TypeReference<>() {
            });
            status.putAll(fileStatus);
        } else {
            status.put("state", active != null && active.process().isAlive() ? "STARTING" : "UNKNOWN");
            status.put("jtlPath", jtlFile.toString());
        }

        if (active != null) {
            boolean alive = active.process().isAlive();
            status.put("processAlive", alive);
            if (!alive) {
                int exitCode = active.process().exitValue();
                status.put("exitCode", exitCode);
                if ("RUNNING".equals(status.get("state")) || "STARTING".equals(status.get("state"))) {
                    status.put("state", exitCode == 0 ? "COMPLETED" : "FAILED");
                }
            }
        } else {
            status.put("processAlive", false);
        }

        status.put("jtlExists", Files.isRegularFile(jtlFile));
        if (Files.isRegularFile(jtlFile)) {
            status.put("jtlSizeBytes", Files.size(jtlFile));
        }
        status.put("logPath", logFile.toString());

        if ("FAILED".equals(status.get("state")) && Files.isRegularFile(logFile)) {
            status.put("logTail", readTail(logFile, 40));
        }
        return status;
    }

    private Map<String, Object> getExternalCliRunStatus(
            String runId,
            Path runDir,
            Path externalMetaFile,
            ActiveRun active) throws IOException {
        Map<String, Object> meta = MAPPER.readValue(externalMetaFile.toFile(), new TypeReference<>() {
        });
        Path jtlFile = runDir.resolve("results.jtl");
        Path logFile = runDir.resolve("worker.log");
        boolean stopRequested = Boolean.TRUE.equals(meta.get("stopRequested"));

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("runId", runId);
        status.put("executionTarget", "local");
        status.put("engineMode", "external");
        status.put("jmeterBin", meta.get("jmeterBin"));
        status.put("jmxPath", meta.get("jmxPath"));
        status.put("jtlPath", jtlFile.toString());
        status.put("startedAt", meta.get("startedAt"));

        String state;
        boolean alive = active != null && active.process().isAlive();
        status.put("processAlive", alive);
        if (alive) {
            state = "RUNNING";
        } else if (active != null) {
            int exitCode = active.process().exitValue();
            status.put("exitCode", exitCode);
            if (stopRequested) {
                state = "STOPPED";
            } else {
                state = exitCode == 0 ? "COMPLETED" : "FAILED";
            }
        } else {
            state = stopRequested ? "STOPPED" : (Files.isRegularFile(jtlFile) ? "COMPLETED" : "UNKNOWN");
        }
        status.put("state", state);

        Instant startedAt = meta.get("startedAt") != null ? Instant.parse(meta.get("startedAt").toString()) : Instant.now();
        double elapsedSec = Math.max(0.1, Duration.between(startedAt, Instant.now()).toMillis() / 1000.0);
        status.put("elapsedSeconds", Math.round(elapsedSec * 10.0) / 10.0);

        boolean jtlExists = Files.isRegularFile(jtlFile);
        status.put("jtlExists", jtlExists);
        if (jtlExists) {
            status.put("jtlSizeBytes", Files.size(jtlFile));
            status.putAll(summarizeJtlQuick(jtlFile, elapsedSec));
        }
        status.put("logPath", logFile.toString());
        if ("FAILED".equals(state) && Files.isRegularFile(logFile)) {
            status.put("logTail", readTail(logFile, 40));
        }
        return status;
    }

    private Map<String, Object> getRemoteRunStatus(String runId, Path runDir, Path remoteMetaFile) throws IOException {
        Map<String, Object> meta = MAPPER.readValue(remoteMetaFile.toFile(), new TypeReference<>() {
        });
        String remoteRunId = String.valueOf(meta.get("remoteRunId"));
        String remoteUrl = String.valueOf(meta.get("remoteWorkerUrl"));
        RemoteWorkerClient client = createRemoteClient(remoteUrl);

        Map<String, Object> remoteStatus = client.getRemoteStatus(remoteRunId);
        Path localJtl = runDir.resolve("results.jtl");

        String state = String.valueOf(remoteStatus.get("state"));
        boolean terminal = "COMPLETED".equals(state) || "STOPPED".equals(state) || "FAILED".equals(state);
        boolean jtlSynced = Files.isRegularFile(localJtl) && Files.size(localJtl) > 0;
        if (terminal && !jtlSynced) {
            jtlSynced = client.downloadRemoteJtl(remoteRunId, localJtl);
        }

        Map<String, Object> merged = new LinkedHashMap<>(remoteStatus);
        merged.put("runId", runId);
        merged.put("executionTarget", "remote");
        merged.put("remoteWorkerUrl", remoteUrl);
        merged.put("jtlPath", localJtl.toString());
        merged.put("jtlExists", Files.isRegularFile(localJtl));
        merged.put("jtlSynced", jtlSynced);
        if (Files.isRegularFile(localJtl)) {
            merged.put("jtlSizeBytes", Files.size(localJtl));
        }
        return merged;
    }

    public Map<String, Object> listTestRuns(int limit) throws IOException {
        int max = limit > 0 ? Math.min(limit, 100) : 20;
        Path runsRoot = safetyConfig.getRunsDir();
        List<Map<String, Object>> runs = new ArrayList<>();
        if (Files.isDirectory(runsRoot)) {
            List<Path> dirs;
            try (Stream<Path> s = Files.list(runsRoot)) {
                dirs = s.filter(Files::isDirectory)
                        .filter(p -> !p.getFileName().toString().startsWith("_"))
                        .sorted(Comparator.comparing((Path p) -> p.toFile().lastModified()).reversed())
                        .limit(max)
                        .toList();
            }
            for (Path dir : dirs) {
                String id = dir.getFileName().toString();
                try {
                    runs.add(getTestStatus(id));
                } catch (Exception e) {
                    Map<String, Object> fallback = new LinkedHashMap<>();
                    fallback.put("runId", id);
                    fallback.put("state", "ERROR_READING_STATUS");
                    fallback.put("error", e.getMessage());
                    runs.add(fallback);
                }
            }
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("runsDir", runsRoot.toString());
        res.put("defaultExecutionMode", safetyConfig.getDefaultExecutionMode());
        res.put("engineMode", safetyConfig.getEngineMode());
        res.put("remoteWorkerConfigured", safetyConfig.getRemoteWorkerUrl() != null);
        res.put("count", runs.size());
        res.put("runs", runs);
        return res;
    }

    public Map<String, Object> stopTestRun(String runId, boolean force) throws IOException {
        Path runDir = safetyConfig.getRunsDir().resolve(sanitizeRunId(runId));
        Path remoteMetaFile = runDir.resolve(REMOTE_META_FILE);
        if (Files.isRegularFile(remoteMetaFile)) {
            Map<String, Object> meta = MAPPER.readValue(remoteMetaFile.toFile(), new TypeReference<>() {
            });
            String remoteRunId = String.valueOf(meta.get("remoteRunId"));
            String remoteUrl = String.valueOf(meta.get("remoteWorkerUrl"));
            RemoteWorkerClient client = createRemoteClient(remoteUrl);
            client.stopRemoteRun(remoteRunId, force);
            return getRemoteRunStatus(runId, runDir, remoteMetaFile);
        }

        ActiveRun active = activeRuns.get(runId);
        if (active == null) {
            throw new IllegalArgumentException("No active in-session run found for runId: " + runId);
        }
        Process proc = active.process();
        boolean wasAlive = proc.isAlive();
        if (wasAlive) {
            if ("external".equals(active.engineMode())) {
                Path externalMetaFile = runDir.resolve(EXTERNAL_META_FILE);
                if (Files.isRegularFile(externalMetaFile)) {
                    Map<String, Object> meta = MAPPER.readValue(externalMetaFile.toFile(), new TypeReference<>() {
                    });
                    meta.put("stopRequested", true);
                    MAPPER.writeValue(externalMetaFile.toFile(), meta);
                }
                if (active.udpShutdownPort() > 0) {
                    sendJmeterUdpCommand(active.udpShutdownPort(), force ? "StopTestNow" : "Shutdown");
                }
                try {
                    boolean exited = proc.waitFor(force ? 3 : 8, TimeUnit.SECONDS);
                    if (!exited) {
                        killProcessTree(proc, force);
                        proc.waitFor(3, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                try {
                    OutputStreamWriter writer = new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8);
                    writer.write(force ? "STOP_NOW\n" : "STOP\n");
                    writer.flush();
                } catch (IOException ignored) {
                    // Process stdin already closed
                }
                try {
                    boolean exited = proc.waitFor(force ? 3 : 8, TimeUnit.SECONDS);
                    if (!exited && force) {
                        killProcessTree(proc, true);
                        proc.waitFor(3, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        Map<String, Object> status = getTestStatus(runId);
        status.put("stopCommandSent", wasAlive);
        status.put("force", force);
        return status;
    }

    public Map<String, Object> getExecutionConfig() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("defaultExecutionMode", safetyConfig.getDefaultExecutionMode());
        cfg.put("engineMode", safetyConfig.getEngineMode());
        Path resolvedExternalBin = safetyConfig.resolveExternalJmeterBin();
        cfg.put("externalJmeterAvailable", resolvedExternalBin != null);
        if (resolvedExternalBin != null) {
            cfg.put("externalJmeterBin", resolvedExternalBin.toString());
        }
        if (safetyConfig.getExternalJmeterHome() != null) {
            cfg.put("externalJmeterHome", safetyConfig.getExternalJmeterHome());
        }
        cfg.put("workspaceRoot", safetyConfig.getWorkspaceRoot().toString());
        cfg.put("runsDir", safetyConfig.getRunsDir().toString());
        cfg.put("maxThreads", safetyConfig.getMaxThreads());
        cfg.put("maxDurationSeconds", safetyConfig.getMaxDurationSeconds());
        cfg.put("maxConcurrentRuns", safetyConfig.getMaxConcurrentRuns());
        cfg.put("allowScripting", safetyConfig.isAllowScripting());
        cfg.put("allowedHosts", safetyConfig.getAllowedHosts());
        cfg.put("blockedHosts", safetyConfig.getBlockedHosts());

        String remoteUrl = safetyConfig.getRemoteWorkerUrl();
        cfg.put("remoteWorkerConfigured", remoteUrl != null);
        if (remoteUrl != null) {
            cfg.put("remoteWorkerUrl", remoteUrl);
            try {
                cfg.put("remoteWorkerHealth", createRemoteClient(remoteUrl).checkHealth());
            } catch (Exception e) {
                cfg.put("remoteWorkerHealth", Map.of("status", "unreachable", "error", e.getMessage()));
            }
        }
        return cfg;
    }

    public Path resolveLocalJtlFile(String runId) {
        return safetyConfig.getRunsDir().resolve(sanitizeRunId(runId)).resolve("results.jtl");
    }

    public void shutdownAllWorkers() {
        for (ActiveRun run : activeRuns.values()) {
            Process p = run.process();
            if (p.isAlive()) {
                killProcessTree(p, false);
            }
        }
    }

    private void enforceConcurrencyLimit() {
        long aliveCount = activeRuns.values().stream().filter(r -> r.process().isAlive()).count();
        if (aliveCount >= safetyConfig.getMaxConcurrentRuns()) {
            throw new IllegalStateException(
                    "Max concurrent runs (" + safetyConfig.getMaxConcurrentRuns()
                            + ") reached. Stop or wait for an existing run before starting another.");
        }
    }

    private String allocateRunId(String runName, Path jmxFile) {
        String safePrefix = sanitizeName(runName != null && !runName.isBlank()
                ? runName
                : stripExt(jmxFile.getFileName().toString()));
        return safePrefix + "-" + RUN_TS.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    private String resolveExecutionTarget(String requested) {
        String target = (requested == null || requested.isBlank())
                ? safetyConfig.getDefaultExecutionMode()
                : requested.trim().toLowerCase(Locale.ROOT);
        if (!"local".equals(target) && !"remote".equals(target)) {
            throw new IllegalArgumentException(
                    "Invalid executionTarget: '" + requested + "' (expected 'local' or 'remote')");
        }
        return target;
    }

    private String resolveEngineMode(String requested) {
        String mode = (requested == null || requested.isBlank())
                ? safetyConfig.getEngineMode()
                : requested.trim().toLowerCase(Locale.ROOT);
        if (!"embedded".equals(mode) && !"external".equals(mode)) {
            throw new IllegalArgumentException(
                    "Invalid engineMode: '" + requested + "' (expected 'embedded' or 'external')");
        }
        return mode;
    }

    private RemoteWorkerClient createRemoteClient(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(
                    "executionTarget='remote' requires JMETER_MCP_REMOTE_WORKER_URL to be configured.");
        }
        return new RemoteWorkerClient(url, safetyConfig.getRemoteWorkerToken());
    }

    private static int findFreeUdpPort() {
        try (DatagramSocket ds = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            return ds.getLocalPort();
        } catch (IOException e) {
            return 4445;
        }
    }

    private static void sendJmeterUdpCommand(int port, String command) {
        try (DatagramSocket socket = new DatagramSocket()) {
            byte[] buf = command.getBytes(StandardCharsets.UTF_8);
            DatagramPacket packet = new DatagramPacket(buf, buf.length, InetAddress.getLoopbackAddress(), port);
            socket.send(packet);
        } catch (IOException ignored) {
            // Best-effort UDP notification
        }
    }

    private static void killProcessTree(Process proc, boolean force) {
        try {
            proc.toHandle().descendants().forEach(h -> {
                if (force) {
                    h.destroyForcibly();
                } else {
                    h.destroy();
                }
            });
        } catch (Exception ignored) {
            // best effort
        }
        if (force) {
            proc.destroyForcibly();
        } else {
            proc.destroy();
        }
    }

    private static Map<String, Object> summarizeJtlQuick(Path jtlFile, double fallbackElapsedSec) {
        Map<String, Object> out = new LinkedHashMap<>();
        long total = 0;
        long errors = 0;
        long sumElapsed = 0;
        long minMs = Long.MAX_VALUE;
        long maxMs = 0;
        long minTs = Long.MAX_VALUE;
        long maxEndTs = Long.MIN_VALUE;

        try (BufferedReader br = Files.newBufferedReader(jtlFile, StandardCharsets.UTF_8)) {
            String header = br.readLine();
            if (header == null || header.isBlank()) {
                return out;
            }
            String[] cols = header.split(",");
            Map<String, Integer> idx = new HashMap<>();
            boolean hasHeader = false;
            for (int i = 0; i < cols.length; i++) {
                String c = cols[i].trim();
                idx.put(c, i);
                if ("timeStamp".equals(c) || "elapsed".equals(c)) {
                    hasHeader = true;
                }
            }
            if (!hasHeader) {
                idx.put("timeStamp", 0);
                idx.put("elapsed", 1);
                idx.put("success", 7);
            }
            int tsIdx = idx.getOrDefault("timeStamp", 0);
            int elIdx = idx.getOrDefault("elapsed", 1);
            int okIdx = idx.getOrDefault("success", 7);

            String line = hasHeader ? br.readLine() : header;
            while (line != null) {
                if (!line.isBlank()) {
                    String[] parts = line.split(",", -1);
                    if (parts.length > Math.max(elIdx, okIdx)) {
                        try {
                            long ts = Long.parseLong(parts[tsIdx].trim());
                            long el = Long.parseLong(parts[elIdx].trim());
                            boolean ok = Boolean.parseBoolean(parts[okIdx].trim());
                            total++;
                            sumElapsed += el;
                            minMs = Math.min(minMs, el);
                            maxMs = Math.max(maxMs, el);
                            minTs = Math.min(minTs, ts);
                            maxEndTs = Math.max(maxEndTs, ts + el);
                            if (!ok) {
                                errors++;
                            }
                        } catch (NumberFormatException ignored) {
                            // skip partial/malformed line while JMeter is still flushing
                        }
                    }
                }
                line = br.readLine();
            }
        } catch (IOException ignored) {
            return out;
        }

        double spanSec = total > 0 && maxEndTs > minTs ? (maxEndTs - minTs) / 1000.0 : fallbackElapsedSec;
        spanSec = Math.max(0.001, spanSec);
        out.put("totalSamples", total);
        out.put("errorSamples", errors);
        out.put("errorRatePercent", total > 0 ? Math.round((errors * 10000.0) / total) / 100.0 : 0.0);
        out.put("avgResponseTimeMs", total > 0 ? Math.round(((double) sumElapsed / total) * 100.0) / 100.0 : 0.0);
        out.put("minResponseTimeMs", total > 0 ? minMs : 0);
        out.put("maxResponseTimeMs", total > 0 ? maxMs : 0);
        out.put("throughputTps", Math.round((total / spanSec) * 100.0) / 100.0);
        return out;
    }

    private static String resolveJavaExecutable() {
        return ProcessHandle.current().info().command()
                .filter(c -> c.toLowerCase().contains("java"))
                .orElseGet(() -> {
                    String bin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
                    return System.getProperty("os.name").toLowerCase().contains("win") ? bin + ".exe" : bin;
                });
    }

    private static String sanitizeName(String name) {
        String cleaned = name.replaceAll("[^a-zA-Z0-9_-]", "_");
        if (cleaned.length() > 32) {
            cleaned = cleaned.substring(0, 32);
        }
        return cleaned.isEmpty() ? "run" : cleaned;
    }

    private static String sanitizeRunId(String runId) {
        if (runId == null || runId.isBlank() || runId.contains("..") || runId.contains("/") || runId.contains("\\")) {
            throw new SecurityException("Invalid runId: " + runId);
        }
        return runId;
    }

    private static String stripExt(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static String readTail(Path file, int maxLines) {
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int start = Math.max(0, lines.size() - maxLines);
            return String.join("\n", lines.subList(start, lines.size()));
        } catch (IOException e) {
            return "(unable to read log: " + e.getMessage() + ")";
        }
    }
}
