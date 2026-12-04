package com.opc.jmeter.mcp.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Security guardrails and runtime configuration for the JMeter MCP Server.
 *
 * <p>Per JMeter's Threat Model, JMX plans can execute arbitrary scripts (JSR223/Groovy,
 * BeanShell, OSProcessSampler) and generate high-volume network traffic. This configuration
 * enforces workspace sandboxing, host allow/deny lists, concurrency/duration caps, and
 * optional blocking of arbitrary-code samplers.
 */
public final class SafetyConfig {

    public static final Set<String> DANGEROUS_ELEMENT_CLASSES = Set.of(
            "org.apache.jmeter.protocol.java.sampler.JSR223Sampler",
            "org.apache.jmeter.extractor.JSR223PostProcessor",
            "org.apache.jmeter.modifiers.JSR223PreProcessor",
            "org.apache.jmeter.assertions.JSR223Assertion",
            "org.apache.jmeter.timers.JSR223Timer",
            "org.apache.jmeter.visualizers.JSR223Listener",
            "org.apache.jmeter.protocol.java.sampler.BeanShellSampler",
            "org.apache.jmeter.extractor.BeanShellPostProcessor",
            "org.apache.jmeter.modifiers.BeanShellPreProcessor",
            "org.apache.jmeter.assertions.BeanShellAssertion",
            "org.apache.jmeter.timers.BeanShellTimer",
            "org.apache.jmeter.visualizers.BeanShellListener",
            "org.apache.jmeter.protocol.system.SystemSampler"
    );

    private final Path workspaceRoot;
    private final Path runsDir;
    private final boolean allowAnyPath;
    private final List<String> allowedHosts;
    private final List<String> blockedHosts;
    private final int maxThreads;
    private final int maxDurationSeconds;
    private final boolean allowScripting;
    private final String externalJmeterHome;
    private final String externalJmeterBin;
    private final String embeddedJmeterHome;
    private final String engineMode;
    private final String defaultExecutionMode;
    private final String remoteWorkerUrl;
    private final String remoteWorkerToken;
    private final String serverApiKey;
    private final int maxConcurrentRuns;

    public SafetyConfig(
            Path workspaceRoot,
            Path runsDir,
            boolean allowAnyPath,
            List<String> allowedHosts,
            List<String> blockedHosts,
            int maxThreads,
            int maxDurationSeconds,
            boolean allowScripting,
            String externalJmeterHome,
            String externalJmeterBin) {
        this(workspaceRoot, runsDir, allowAnyPath, allowedHosts, blockedHosts, maxThreads,
                maxDurationSeconds, allowScripting, externalJmeterHome, externalJmeterBin,
                "local", null, null, null, 3, "embedded", null);
    }

    public SafetyConfig(
            Path workspaceRoot,
            Path runsDir,
            boolean allowAnyPath,
            List<String> allowedHosts,
            List<String> blockedHosts,
            int maxThreads,
            int maxDurationSeconds,
            boolean allowScripting,
            String externalJmeterHome,
            String externalJmeterBin,
            String defaultExecutionMode,
            String remoteWorkerUrl,
            String remoteWorkerToken,
            String serverApiKey,
            int maxConcurrentRuns) {
        this(workspaceRoot, runsDir, allowAnyPath, allowedHosts, blockedHosts, maxThreads,
                maxDurationSeconds, allowScripting, externalJmeterHome, externalJmeterBin,
                defaultExecutionMode, remoteWorkerUrl, remoteWorkerToken, serverApiKey,
                maxConcurrentRuns, "embedded", null);
    }

    public SafetyConfig(
            Path workspaceRoot,
            Path runsDir,
            boolean allowAnyPath,
            List<String> allowedHosts,
            List<String> blockedHosts,
            int maxThreads,
            int maxDurationSeconds,
            boolean allowScripting,
            String externalJmeterHome,
            String externalJmeterBin,
            String defaultExecutionMode,
            String remoteWorkerUrl,
            String remoteWorkerToken,
            String serverApiKey,
            int maxConcurrentRuns,
            String engineMode,
            String embeddedJmeterHome) {
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        this.runsDir = runsDir.toAbsolutePath().normalize();
        this.allowAnyPath = allowAnyPath;
        this.allowedHosts = List.copyOf(allowedHosts);
        this.blockedHosts = List.copyOf(blockedHosts);
        this.maxThreads = maxThreads;
        this.maxDurationSeconds = maxDurationSeconds;
        this.allowScripting = allowScripting;
        this.externalJmeterHome = trimOrNull(externalJmeterHome);
        this.externalJmeterBin = trimOrNull(externalJmeterBin);
        this.embeddedJmeterHome = trimOrNull(embeddedJmeterHome);
        String eng = engineMode != null ? engineMode.trim().toLowerCase(Locale.ROOT) : "embedded";
        if (!"embedded".equals(eng) && !"external".equals(eng)) {
            throw new IllegalArgumentException(
                    "Invalid JMETER_MCP_ENGINE: '" + engineMode + "' (expected 'embedded' or 'external')");
        }
        this.engineMode = eng;
        String mode = defaultExecutionMode != null ? defaultExecutionMode.trim().toLowerCase(Locale.ROOT) : "local";
        if (!"local".equals(mode) && !"remote".equals(mode)) {
            throw new IllegalArgumentException(
                    "Invalid JMETER_MCP_EXECUTION_MODE: '" + defaultExecutionMode + "' (expected 'local' or 'remote')");
        }
        this.defaultExecutionMode = mode;
        this.remoteWorkerUrl = trimTrailingSlash(trimOrNull(remoteWorkerUrl));
        this.remoteWorkerToken = trimOrNull(remoteWorkerToken);
        this.serverApiKey = trimOrNull(serverApiKey);
        this.maxConcurrentRuns = Math.max(1, maxConcurrentRuns);
    }

    public static SafetyConfig fromEnv() {
        return fromMap(System.getenv());
    }

    public static SafetyConfig fromMap(Map<String, String> env) {
        String ws = trimOrNull(env.get("JMETER_MCP_WORKSPACE"));
        Path workspace = ws != null ? Path.of(ws) : Path.of(System.getProperty("user.dir"));
        workspace = workspace.toAbsolutePath().normalize();

        String runs = trimOrNull(env.get("JMETER_MCP_RUNS_DIR"));
        Path runsDir = runs != null ? Path.of(runs) : workspace.resolve(".jmeter-mcp-runs");

        boolean allowAnyPath = parseBool(env.get("JMETER_MCP_ALLOW_ANY_PATH"), false);
        List<String> allowedHosts = parseCsv(env.get("JMETER_MCP_ALLOWED_HOSTS"));
        List<String> blockedHosts = parseCsv(env.get("JMETER_MCP_BLOCKED_HOSTS"));
        int maxThreads = parseInt(env.get("JMETER_MCP_MAX_THREADS"), 200);
        int maxDurationSec = parseInt(env.get("JMETER_MCP_MAX_DURATION_SEC"), 600);
        boolean allowScripting = parseBool(env.get("JMETER_MCP_ALLOW_SCRIPTING"), false);

        String jmeterHome = trimOrNull(env.get("JMETER_HOME"));
        String jmeterBin = trimOrNull(env.get("JMETER_BIN"));
        String embeddedHome = trimOrNull(env.get("JMETER_MCP_JMETER_HOME"));
        String engineEnv = trimOrNull(env.get("JMETER_MCP_ENGINE"));
        boolean useLocalShortcut = parseBool(env.get("JMETER_MCP_USE_LOCAL_JMETER"), false);
        String resolvedEngine = engineEnv != null ? engineEnv : (useLocalShortcut ? "external" : "embedded");

        String execMode = trimOrNull(env.get("JMETER_MCP_EXECUTION_MODE"));
        String remoteUrl = trimOrNull(env.get("JMETER_MCP_REMOTE_WORKER_URL"));
        String remoteToken = trimOrNull(env.get("JMETER_MCP_REMOTE_WORKER_TOKEN"));
        String apiKey = trimOrNull(env.get("JMETER_MCP_API_KEY"));
        int maxConcurrent = parseInt(env.get("JMETER_MCP_MAX_CONCURRENT_RUNS"), 3);

        return new SafetyConfig(
                workspace,
                runsDir,
                allowAnyPath,
                allowedHosts,
                blockedHosts,
                maxThreads,
                maxDurationSec,
                allowScripting,
                jmeterHome,
                jmeterBin,
                execMode != null ? execMode : "local",
                remoteUrl,
                remoteToken,
                apiKey,
                maxConcurrent,
                resolvedEngine,
                embeddedHome
        );
    }

    public Path resolvePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }
        Path p = Path.of(rawPath);
        Path resolved = p.isAbsolute() ? p.normalize() : workspaceRoot.resolve(p).normalize();
        if (!allowAnyPath && !resolved.startsWith(workspaceRoot) && !resolved.startsWith(runsDir)) {
            throw new SecurityException(
                    "Access denied: path '" + resolved + "' is outside workspace '" + workspaceRoot
                            + "'. Set JMETER_MCP_ALLOW_ANY_PATH=true or adjust JMETER_MCP_WORKSPACE to allow it.");
        }
        return resolved;
    }

    public void validateTargetHost(String host) {
        if (host == null || host.isBlank()) {
            return;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        // Allow JMeter variable placeholders like ${host}
        if (normalized.startsWith("${") && normalized.endsWith("}")) {
            return;
        }
        for (String blocked : blockedHosts) {
            if (hostMatches(normalized, blocked)) {
                throw new SecurityException(
                        "Target host '" + host + "' is blocked by JMETER_MCP_BLOCKED_HOSTS rule: " + blocked);
            }
        }
        if (!allowedHosts.isEmpty()) {
            boolean matched = allowedHosts.stream().anyMatch(rule -> hostMatches(normalized, rule));
            if (!matched) {
                throw new SecurityException(
                        "Target host '" + host + "' is not in JMETER_MCP_ALLOWED_HOSTS: " + allowedHosts);
            }
        }
    }

    public void validateLoadLimits(int threads, int durationSeconds) {
        if (threads < 1) {
            throw new IllegalArgumentException("threads must be >= 1, got: " + threads);
        }
        if (threads > maxThreads) {
            throw new SecurityException(
                    "Requested threads (" + threads + ") exceeds JMETER_MCP_MAX_THREADS (" + maxThreads + ")");
        }
        if (durationSeconds < 0) {
            throw new IllegalArgumentException("durationSeconds must be >= 0, got: " + durationSeconds);
        }
        if (durationSeconds > maxDurationSeconds) {
            throw new SecurityException(
                    "Requested duration (" + durationSeconds + "s) exceeds JMETER_MCP_MAX_DURATION_SEC ("
                            + maxDurationSeconds + "s)");
        }
    }

    public void validateElementClassAllowed(String className) {
        if (!allowScripting && DANGEROUS_ELEMENT_CLASSES.contains(className)) {
            throw new SecurityException(
                    "Scripting/OS element '" + className
                            + "' is blocked by default for safety. Set JMETER_MCP_ALLOW_SCRIPTING=true to allow.");
        }
    }

    public Path ensureRunsDir() throws IOException {
        Files.createDirectories(runsDir);
        return runsDir;
    }

    public Path getWorkspaceRoot() {
        return workspaceRoot;
    }

    public Path getRunsDir() {
        return runsDir;
    }

    public boolean isAllowAnyPath() {
        return allowAnyPath;
    }

    public List<String> getAllowedHosts() {
        return allowedHosts;
    }

    public List<String> getBlockedHosts() {
        return blockedHosts;
    }

    public int getMaxThreads() {
        return maxThreads;
    }

    public int getMaxDurationSeconds() {
        return maxDurationSeconds;
    }

    public boolean isAllowScripting() {
        return allowScripting;
    }

    public String getExternalJmeterHome() {
        return externalJmeterHome;
    }

    public String getExternalJmeterBin() {
        return externalJmeterBin;
    }

    public String getEmbeddedJmeterHome() {
        return embeddedJmeterHome;
    }

    public String getEngineMode() {
        return engineMode;
    }

    /**
     * Resolves the local external JMeter CLI executable from {@code JMETER_BIN},
     * {@code JMETER_HOME/bin/jmeter[.bat]}, or {@code PATH}. Returns {@code null} if not found.
     */
    public Path resolveExternalJmeterBin() {
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (externalJmeterBin != null) {
            Path p = Path.of(externalJmeterBin).toAbsolutePath().normalize();
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        if (externalJmeterHome != null) {
            Path binDir = Path.of(externalJmeterHome).toAbsolutePath().normalize().resolve("bin");
            Path candidate = binDir.resolve(isWin ? "jmeter.bat" : "jmeter");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            Path alt = binDir.resolve(isWin ? "jmeter.cmd" : "jmeter.sh");
            if (Files.isRegularFile(alt)) {
                return alt;
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            String sep = System.getProperty("path.separator", isWin ? ";" : ":");
            String[] names = isWin ? new String[]{"jmeter.bat", "jmeter.cmd", "jmeter.exe"} : new String[]{"jmeter"};
            for (String dir : pathEnv.split(java.util.regex.Pattern.quote(sep))) {
                if (dir == null || dir.isBlank()) {
                    continue;
                }
                for (String name : names) {
                    try {
                        Path candidate = Path.of(dir.trim()).resolve(name);
                        if (Files.isRegularFile(candidate)) {
                            return candidate.toAbsolutePath().normalize();
                        }
                    } catch (Exception ignored) {
                        // skip invalid PATH segment
                    }
                }
            }
        }
        return null;
    }

    public String getDefaultExecutionMode() {
        return defaultExecutionMode;
    }

    public String getRemoteWorkerUrl() {
        return remoteWorkerUrl;
    }

    public String getRemoteWorkerToken() {
        return remoteWorkerToken;
    }

    public String getServerApiKey() {
        return serverApiKey;
    }

    public int getMaxConcurrentRuns() {
        return maxConcurrentRuns;
    }

    private static String trimTrailingSlash(String url) {
        if (url == null) {
            return null;
        }
        String u = url;
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    private static boolean hostMatches(String host, String pattern) {
        String p = pattern.trim().toLowerCase(Locale.ROOT);
        if (p.equals("*")) {
            return true;
        }
        if (p.startsWith("*.")) {
            String suffix = p.substring(1); // ".example.com"
            return host.endsWith(suffix) || host.equals(p.substring(2));
        }
        return host.equals(p);
    }

    private static List<String> parseCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptyList();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    private static boolean parseBool(String raw, boolean defaultVal) {
        if (raw == null || raw.isBlank()) {
            return defaultVal;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    private static int parseInt(String raw, int defaultVal) {
        if (raw == null || raw.isBlank()) {
            return defaultVal;
        }
        return Integer.parseInt(raw.trim());
    }

    private static String trimOrNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
