package com.opc.jmeter.mcp.remote;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * HTTP client used by the local MCP server to dispatch JMeter test runs to a remote
 * {@link RemoteWorkerServer}, poll live progress, stop runs, and download JTL results.
 */
public final class RemoteWorkerClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String baseUrl;
    private final String bearerToken;
    private final HttpClient http;

    public RemoteWorkerClient(String baseUrl, String bearerToken) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("Remote worker URL must not be blank");
        }
        String normalized = baseUrl.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        this.baseUrl = normalized;
        this.bearerToken = bearerToken != null && !bearerToken.isBlank() ? bearerToken.trim() : null;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public Map<String, Object> startRemoteRun(
            Path jmxFile,
            String runName,
            Map<String, String> jmeterProperties,
            Integer maxHeapMb) throws IOException {
        byte[] jmxBytes = Files.readAllBytes(jmxFile);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jmxBase64", Base64.getEncoder().encodeToString(jmxBytes));
        payload.put("fileName", jmxFile.getFileName().toString());
        if (runName != null && !runName.isBlank()) {
            payload.put("runName", runName);
        }
        if (jmeterProperties != null && !jmeterProperties.isEmpty()) {
            payload.put("jmeterProperties", jmeterProperties);
        }
        if (maxHeapMb != null) {
            payload.put("maxHeapMb", maxHeapMb);
        }

        HttpRequest req = baseRequest("/api/v1/runs")
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();
        return sendJsonRequest(req, 200, 299);
    }

    public Map<String, Object> getRemoteStatus(String remoteRunId) throws IOException {
        HttpRequest req = baseRequest("/api/v1/runs/" + encode(remoteRunId))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
        return sendJsonRequest(req, 200, 299);
    }

    public Map<String, Object> stopRemoteRun(String remoteRunId, boolean force) throws IOException {
        HttpRequest req = baseRequest("/api/v1/runs/" + encode(remoteRunId) + "/stop?force=" + force)
                .timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return sendJsonRequest(req, 200, 299);
    }

    public boolean downloadRemoteJtl(String remoteRunId, Path destinationFile) throws IOException {
        HttpRequest req = baseRequest("/api/v1/runs/" + encode(remoteRunId) + "/jtl")
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build();
        try {
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 404) {
                return false;
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Remote worker returned HTTP " + resp.statusCode()
                        + " downloading JTL: " + new String(resp.body(), StandardCharsets.UTF_8));
            }
            if (destinationFile.getParent() != null) {
                Files.createDirectories(destinationFile.getParent());
            }
            Files.write(destinationFile, resp.body());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading remote JTL", e);
        }
    }

    public Map<String, Object> checkHealth() throws IOException {
        HttpRequest req = baseRequest("/healthz")
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        return sendJsonRequest(req, 200, 299);
    }

    private HttpRequest.Builder baseRequest(String path) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path));
        if (bearerToken != null) {
            b.header("Authorization", "Bearer " + bearerToken);
        }
        return b;
    }

    private Map<String, Object> sendJsonRequest(HttpRequest req, int minStatus, int maxStatus) throws IOException {
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < minStatus || resp.statusCode() > maxStatus) {
                throw new IOException("Remote worker error (HTTP " + resp.statusCode() + "): " + resp.body());
            }
            return MAPPER.readValue(resp.body(), new TypeReference<>() {
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted calling remote worker " + req.uri(), e);
        }
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
