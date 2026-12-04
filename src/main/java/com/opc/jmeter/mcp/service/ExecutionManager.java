package com.opc.jmeter.mcp.service;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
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
 * Manages asynchronous JMeter load test executions either in isolated local child JVM
 * processes ({@code executionTarget="local"}) or dispatched to a remote
 * {@link com.opc.jmeter.mcp.remote.RemoteWorkerServer} ({@code executionTarget="remote"}).
 */
public final class ExecutionManager {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter RUN_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);
    private static final String REMOTE_META_FILE = "remote-meta.json";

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
            Process process,
            Path runDir,
            Path jmxPath,
            Path jtlPath,
            Path statusPath,
            Path logPath,
            Instant startedAt) {
    }

    public Map<String, Object> startTestRun(
            String jmxPath,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb) throws IOException {
        return startTestRun(jmxPath, runName, jmeterProperties, maxHeapMb, null);
    }

    public Map<String, Object> startTestRun(
            String jmxPath,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb,
            String executionTarget) throws IOException {
        Path jmxFile = safetyConfig.resolvePath(jmxPath);
        if (!Files.isRegularFile(jmxFile)) {
            throw new IllegalArgumentException("JMX file not found: " + jmxFile);
        }

        // Enforce safety rules (hosts, max threads, max duration, scripting policy) BEFORE launching
        jmxService.validateJmxFileSafety(jmxFile, true);

        String target = resolveExecutionTarget(executionTarget);
        if ("remote".equals(target)) {
            return startRemoteTestRun(jmxFile, runName, jmeterProperties, maxHeapMb);
        }
        return startLocalTestRun(jmxFile, runName, jmeterProperties, maxHeapMb);
    }

    private Map<String, Object> startLocalTestRun(
            Path jmxFile,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb) throws IOException {
        long aliveCount = activeRuns.values().stream().filter(r -> r.process().isAlive()).count();
        if (aliveCount >= safetyConfig.getMaxConcurrentRuns()) {
            throw new IllegalStateException(
                    "Max concurrent runs (" + safetyConfig.getMaxConcurrentRuns()
                            + ") reached. Stop or wait for an existing run before starting another.");
        }

        Path runsRoot = safetyConfig.ensureRunsDir();
        String safePrefix = sanitizeName(runName != null && !runName.isBlank()
                ? runName
                : stripExt(jmxFile.getFileName().toString()));
        String runId = safePrefix + "-" + RUN_TS.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 6);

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
        } else if (safetyConfig.getExternalJmeterHome() != null) {
            cmd.add("--jmeter-home");
            cmd.add(safetyConfig.getExternalJmeterHome());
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
        ActiveRun active = new ActiveRun(runId, proc, runDir, jmxFile, jtlFile, statusFile, logFile, startedAt);
        activeRuns.put(runId, active);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("runId", runId);
        res.put("executionTarget", "local");
        res.put("state", "STARTING");
        res.put("pid", proc.pid());
        res.put("jmxPath", jmxFile.toString());
        res.put("jtlPath", jtlFile.toString());
        res.put("statusPath", statusFile.toString());
        res.put("logPath", logFile.toString());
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

        Path statusFile = runDir.resolve("status.json");
        Path logFile = runDir.resolve("worker.log");
        Path jtlFile = runDir.resolve("results.jtl");

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("runId", runId);
        status.put("executionTarget", "local");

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
                    proc.destroyForcibly();
                    proc.waitFor(3, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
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
                p.destroy();
            }
        }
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

    private RemoteWorkerClient createRemoteClient(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(
                    "executionTarget='remote' requires JMETER_MCP_REMOTE_WORKER_URL to be configured.");
        }
        return new RemoteWorkerClient(url, safetyConfig.getRemoteWorkerToken());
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
