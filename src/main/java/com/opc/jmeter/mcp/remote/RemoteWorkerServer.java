package com.opc.jmeter.mcp.remote;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.opc.jmeter.mcp.config.SafetyConfig;
import com.opc.jmeter.mcp.service.ExecutionManager;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Lightweight HTTP execution worker server (powered by JDK's built-in {@link HttpServer})
 * intended for cloud / Docker deployment.
 *
 * <p>Accepts JMX test plans from local {@code jmeter-mcp-server} instances when
 * {@code executionTarget="remote"} is selected, enforces server-side {@link SafetyConfig}
 * guardrails, runs each test in an isolated child JVM, and serves live status & JTL files.
 */
public final class RemoteWorkerServer {

    private static final Logger log = LoggerFactory.getLogger(RemoteWorkerServer.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final int MAX_REQUEST_BODY_BYTES = 10 * 1024 * 1024; // 10 MiB

    private final String bindHost;
    private final int port;
    private final SafetyConfig safetyConfig;
    private final ExecutionManager executionManager;
    private final boolean allowUnauthenticated;

    private HttpServer server;
    private ExecutorService executor;

    public RemoteWorkerServer(
            String bindHost,
            int port,
            SafetyConfig safetyConfig,
            ExecutionManager executionManager,
            boolean allowUnauthenticated) {
        this.bindHost = bindHost != null && !bindHost.isBlank() ? bindHost.trim() : "0.0.0.0";
        this.port = port;
        this.safetyConfig = safetyConfig;
        this.executionManager = executionManager;
        this.allowUnauthenticated = allowUnauthenticated;
    }

    public InetSocketAddress start() throws IOException {
        boolean isLoopback = "127.0.0.1".equals(bindHost) || "localhost".equalsIgnoreCase(bindHost) || "::1".equals(bindHost);
        if (!isLoopback && !allowUnauthenticated && safetyConfig.getServerApiKey() == null) {
            throw new IllegalStateException(
                    "Refusing to bind RemoteWorkerServer on non-loopback address '" + bindHost
                            + "' without JMETER_MCP_API_KEY configured. Set JMETER_MCP_API_KEY (recommended) or "
                            + "JMETER_MCP_ALLOW_UNAUTHENTICATED_WORKER=true for trusted private networks.");
        }

        server = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
        executor = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "remote-worker-http");
            t.setDaemon(false);
            return t;
        });
        server.setExecutor(executor);

        server.createContext("/healthz", this::handleHealth);
        server.createContext("/api/v1/runs", this::handleRuns);

        server.start();
        InetSocketAddress bound = server.getAddress();
        log.info("RemoteWorkerServer listening on {}:{} (authEnabled={}, maxThreads={}, maxDurationSec={}, maxConcurrentRuns={})",
                bound.getHostString(),
                bound.getPort(),
                safetyConfig.getServerApiKey() != null,
                safetyConfig.getMaxThreads(),
                safetyConfig.getMaxDurationSeconds(),
                safetyConfig.getMaxConcurrentRuns());
        return bound;
    }

    public void stop() {
        if (server != null) {
            server.stop(2);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
        executionManager.shutdownAllWorkers();
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("status", "ok");
        health.put("mode", "worker-server");
        health.put("maxThreads", safetyConfig.getMaxThreads());
        health.put("maxDurationSeconds", safetyConfig.getMaxDurationSeconds());
        health.put("maxConcurrentRuns", safetyConfig.getMaxConcurrentRuns());
        health.put("allowScripting", safetyConfig.isAllowScripting());
        sendJson(ex, 200, health);
    }

    private void handleRuns(HttpExchange ex) throws IOException {
        if (!authenticate(ex)) {
            sendJson(ex, 401, Map.of("error", "Unauthorized", "message", "Missing or invalid Bearer token"));
            return;
        }

        String method = ex.getRequestMethod().toUpperCase();
        String path = ex.getRequestURI().getPath();
        String prefix = "/api/v1/runs";
        String tail = path.length() > prefix.length() ? path.substring(prefix.length()) : "";
        if (tail.startsWith("/")) {
            tail = tail.substring(1);
        }

        try {
            if (tail.isEmpty()) {
                if ("POST".equals(method)) {
                    handleStartRun(ex);
                } else if ("GET".equals(method)) {
                    int limit = parseQueryInt(ex.getRequestURI().getRawQuery(), "limit", 20);
                    sendJson(ex, 200, executionManager.listTestRuns(limit));
                } else {
                    sendJson(ex, 405, Map.of("error", "Method Not Allowed"));
                }
                return;
            }

            String[] parts = tail.split("/");
            String runId = parts[0];

            if (parts.length == 1 && "GET".equals(method)) {
                sendJson(ex, 200, executionManager.getTestStatus(runId));
            } else if (parts.length == 2 && "stop".equals(parts[1]) && "POST".equals(method)) {
                boolean force = parseQueryBool(ex.getRequestURI().getRawQuery(), "force", false);
                sendJson(ex, 200, executionManager.stopTestRun(runId, force));
            } else if (parts.length == 2 && "jtl".equals(parts[1]) && "GET".equals(method)) {
                handleDownloadJtl(ex, runId);
            } else {
                sendJson(ex, 404, Map.of("error", "Not Found"));
            }
        } catch (SecurityException se) {
            sendJson(ex, 403, Map.of("error", "Forbidden", "message", se.getMessage()));
        } catch (IllegalArgumentException iae) {
            sendJson(ex, 400, Map.of("error", "Bad Request", "message", iae.getMessage()));
        } catch (IllegalStateException ise) {
            sendJson(ex, 429, Map.of("error", "Too Many Requests", "message", ise.getMessage()));
        } catch (Exception e) {
            log.error("RemoteWorkerServer request failed: {} {}", method, path, e);
            sendJson(ex, 500, Map.of("error", e.getClass().getSimpleName(), "message", String.valueOf(e.getMessage())));
        }
    }

    @SuppressWarnings("unchecked")
    private void handleStartRun(HttpExchange ex) throws IOException {
        byte[] raw = readBoundedBody(ex.getRequestBody(), MAX_REQUEST_BODY_BYTES);
        Map<String, Object> body = MAPPER.readValue(raw, new TypeReference<>() {
        });

        String jmxBase64 = asString(body.get("jmxBase64"));
        if (jmxBase64 == null || jmxBase64.isBlank()) {
            throw new IllegalArgumentException("jmxBase64 is required");
        }
        byte[] jmxBytes = Base64.getDecoder().decode(jmxBase64);
        String fileName = sanitizeFileName(asString(body.get("fileName")));
        String runName = asString(body.get("runName"));
        Integer maxHeapMb = body.get("maxHeapMb") instanceof Number n ? n.intValue() : null;

        Map<String, String> jProps = null;
        if (body.get("jmeterProperties") instanceof Map<?, ?> rawProps) {
            jProps = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : rawProps.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    jProps.put(entry.getKey().toString(), entry.getValue().toString());
                }
            }
        }

        Path uploadDir = safetyConfig.ensureRunsDir().resolve("_uploaded");
        Files.createDirectories(uploadDir);
        Path uploadedJmx = uploadDir.resolve(UUID.randomUUID().toString().substring(0, 8) + "-" + fileName);
        Files.write(uploadedJmx, jmxBytes);

        try {
            Map<String, Object> started = executionManager.startTestRun(
                    uploadedJmx.toString(), runName, jProps, maxHeapMb, "local", safetyConfig.getEngineMode());
            sendJson(ex, 201, started);
        } catch (RuntimeException | IOException e) {
            Files.deleteIfExists(uploadedJmx);
            throw e;
        }
    }

    private void handleDownloadJtl(HttpExchange ex, String runId) throws IOException {
        Path jtl = executionManager.resolveLocalJtlFile(runId);
        if (!Files.isRegularFile(jtl)) {
            sendJson(ex, 404, Map.of("error", "Not Found", "message", "JTL file not found for runId: " + runId));
            return;
        }
        byte[] bytes = Files.readAllBytes(jtl);
        ex.getResponseHeaders().set("Content-Type", "text/csv; charset=utf-8");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private boolean authenticate(HttpExchange ex) {
        String expectedKey = safetyConfig.getServerApiKey();
        if (expectedKey == null) {
            return true;
        }
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            return false;
        }
        String provided = auth.substring("Bearer ".length()).trim();
        return MessageDigest.isEqual(
                expectedKey.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] readBoundedBody(InputStream in, int maxBytes) throws IOException {
        byte[] buf = in.readNBytes(maxBytes + 1);
        if (buf.length > maxBytes) {
            throw new IllegalArgumentException("Request payload exceeds limit of " + maxBytes + " bytes");
        }
        return buf;
    }

    private static void sendJson(HttpExchange ex, int status, Object payload) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(payload);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String asString(Object o) {
        return o == null ? null : o.toString();
    }

    private static String sanitizeFileName(String raw) {
        String name = raw != null && !raw.isBlank() ? Path.of(raw).getFileName().toString() : "plan.jmx";
        name = name.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (!name.endsWith(".jmx")) {
            name = name + ".jmx";
        }
        return name;
    }

    private static int parseQueryInt(String query, String key, int def) {
        String val = parseQueryParam(query, key);
        if (val == null) {
            return def;
        }
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean parseQueryBool(String query, String key, boolean def) {
        String val = parseQueryParam(query, key);
        return val != null ? Boolean.parseBoolean(val) : def;
    }

    private static String parseQueryParam(String query, String key) {
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }
}
