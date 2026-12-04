package com.opc.jmeter.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opc.jmeter.mcp.config.SafetyConfig;
import com.opc.jmeter.mcp.remote.RemoteWorkerClient;
import com.opc.jmeter.mcp.remote.RemoteWorkerServer;
import com.opc.jmeter.mcp.service.ExecutionManager;
import com.opc.jmeter.mcp.service.JmxService;
import com.opc.jmeter.mcp.service.JmxService.HttpRequestSpec;
import com.opc.jmeter.mcp.service.JtlAnalyzer;
import com.sun.net.httpserver.HttpServer;

import io.modelcontextprotocol.server.McpSyncServer;

class JMeterMcpEndToEndTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static HttpServer httpServer;
    private static int port;

    @BeforeAll
    static void startMockHttpServer() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = httpServer.getAddress().getPort();

        httpServer.createContext("/api/login", exchange -> {
            byte[] body = "{\"token\":\"tok-xyz-123\",\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        httpServer.createContext("/api/items", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if ("Bearer tok-xyz-123".equals(auth)) {
                byte[] body = "{\"items\":[\"alpha\",\"beta\"]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            } else {
                byte[] body = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            }
        });

        httpServer.start();
    }

    @AfterAll
    static void stopMockHttpServer() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    private SafetyConfig newSafetyConfig(Path tempDir) {
        return new SafetyConfig(
                tempDir,
                tempDir.resolve("runs"),
                false,
                List.of("127.0.0.1", "localhost"),
                List.of(),
                50,
                120,
                false,
                null,
                null);
    }

    @Test
    void fullJmxAuthoringDryRunAndCurlImport(@TempDir Path tempDir) throws Exception {
        SafetyConfig cfg = newSafetyConfig(tempDir);
        JmxService jmx = new JmxService(cfg);

        // 1. Create plan with login + JSONPath extractor
        HttpRequestSpec loginReq = new HttpRequestSpec(
                "Login",
                "POST",
                "http://127.0.0.1:" + port + "/api/login",
                Map.of("Accept", "application/json"),
                "{\"user\":\"tester\"}",
                "application/json",
                5000,
                5000,
                200,
                "authToken",
                "$.token");

        Map<String, Object> created = jmx.createHttpPlan(
                "plans/flow.jmx",
                "Checkout Flow",
                "Users",
                5,
                1,
                2,
                0,
                Map.of("env", "local"),
                Map.of("X-Client", "jmeter-mcp"),
                true,
                List.of(loginReq));
        assertTrue(Files.isRegularFile(Path.of(created.get("savedPath").toString())));

        // 2. Append chained request consuming ${authToken}
        HttpRequestSpec itemsReq = new HttpRequestSpec(
                "List Items",
                "GET",
                "http://127.0.0.1:" + port + "/api/items",
                Map.of("Authorization", "Bearer ${authToken}"),
                null,
                null,
                5000,
                5000,
                200,
                null,
                null);
        jmx.addHttpRequest("plans/flow.jmx", null, "Users", itemsReq);
        jmx.addAssertion("plans/flow.jmx", null, "List Items", "body_contains", "alpha", null);
        jmx.addAssertion("plans/flow.jmx", null, "List Items", "duration_ms", null, 5000);

        // 3. Mutate parameters
        Map<String, Object> updated = jmx.updateJmxParams(
                "plans/flow.jmx", null, "Users", 4, 0, 3, null,
                null, null, null, null, null, null, null, Map.of("version", "2"));
        assertTrue(((Number) updated.get("changeCount")).intValue() >= 3);

        // 4. Inspect JMX with compact tree + DSL
        Map<String, Object> inspected = jmx.inspectJmx("plans/flow.jmx", true);
        assertNotNull(inspected.get("dsl"));
        assertTrue(inspected.get("dsl").toString().contains("HTTPSamplerProxy"));

        // 5. Dry-run smoke check (1 thread, 1 loop) — validates token extraction & chaining
        Map<String, Object> dryRun = jmx.dryRunJmx("plans/flow.jmx", 30, 20);
        assertEquals(true, dryRun.get("allPassed"), "Dry-run result: " + dryRun);
        assertEquals(2, ((Number) dryRun.get("totalSamples")).intValue());

        // 6. Import cURL command to JMX and dry-run it
        String curl = "curl -X POST -H \"Content-Type: application/json\" -d '{\"a\":1}' http://127.0.0.1:" + port + "/api/login";
        Map<String, Object> imported = jmx.importCurlToJmx(curl, "plans/from-curl.jmx", "Curl Plan", 2, 0, 1, 0, 200);
        assertEquals("POST", imported.get("parsedMethod"));
        Map<String, Object> curlDry = jmx.dryRunJmx("plans/from-curl.jmx", 30, 10);
        assertEquals(true, curlDry.get("allPassed"), "cURL dry-run result: " + curlDry);
    }

    @Test
    void asyncChildJvmExecutionAnalyzeCompareAndHtmlReport(@TempDir Path tempDir) throws Exception {
        SafetyConfig cfg = newSafetyConfig(tempDir);
        JmxService jmx = new JmxService(cfg);
        ExecutionManager exec = new ExecutionManager(cfg, jmx);
        JtlAnalyzer analyzer = new JtlAnalyzer(cfg);

        HttpRequestSpec loginReq = new HttpRequestSpec(
                "Login",
                "POST",
                "http://127.0.0.1:" + port + "/api/login",
                Map.of(),
                "{\"u\":\"load\"}",
                "application/json",
                5000,
                5000,
                200,
                null,
                null);

        jmx.createHttpPlan("plans/load.jmx", "Load Test", "LoadGroup", 2, 0, 5, 0, null, null, false, List.of(loginReq));

        // 1. Start async load run in isolated child JVM
        Map<String, Object> started = exec.startTestRun("plans/load.jmx", "smoke", null, 256);
        String runId = started.get("runId").toString();
        assertNotNull(runId);

        // 2. Poll until COMPLETED
        Map<String, Object> status = null;
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            status = exec.getTestStatus(runId);
            String state = String.valueOf(status.get("state"));
            if ("COMPLETED".equals(state) || "FAILED".equals(state) || "STOPPED".equals(state)) {
                break;
            }
            Thread.sleep(300);
        }
        assertNotNull(status);
        assertEquals("COMPLETED", status.get("state"), "Run status: " + status);
        assertEquals(10L, ((Number) status.get("totalSamples")).longValue());

        String jtlPath = status.get("jtlPath").toString();
        assertTrue(Files.isRegularFile(Path.of(jtlPath)));

        // 3. Analyze JTL
        Map<String, Object> analysis = analyzer.analyzeJtl(jtlPath, 1000.0, 1.0);
        @SuppressWarnings("unchecked")
        Map<String, Object> overall = (Map<String, Object>) analysis.get("overall");
        assertEquals(10, ((Number) overall.get("totalSamples")).intValue());
        assertEquals(0.0, ((Number) overall.get("errorRatePercent")).doubleValue());

        // 4. Compare baseline vs degraded synthetic candidate JTL
        Path degradedJtl = tempDir.resolve("runs/degraded.jtl");
        Files.writeString(degradedJtl, """
                timeStamp,elapsed,label,responseCode,responseMessage,threadName,dataType,success,failureMessage,bytes,sentBytes,grpThreads,allThreads,URL,Latency,IdleTime,Connect
                1700000000000,2500,Login,200,OK,t1,text,true,,100,50,1,1,http://127.0.0.1/api/login,2400,0,10
                1700000003000,3200,Login,500,Internal Server Error,t1,text,false,Expected 200,100,50,1,1,http://127.0.0.1/api/login,3100,0,10
                """);
        Map<String, Object> cmp = analyzer.compareRuns(jtlPath, degradedJtl.toString());
        assertEquals(true, cmp.get("hasRegressions"));

        // 5. Generate official JMeter HTML Dashboard Report
        Map<String, Object> report = analyzer.generateHtmlReport(jtlPath, tempDir.resolve("runs/html-out").toString());
        assertEquals(true, report.get("generated"));
        assertTrue(Files.isRegularFile(Path.of(report.get("indexHtml").toString())));
    }

    @Test
    void mcpStdioJsonRpcProtocolRoundTrip(@TempDir Path tempDir) throws Exception {
        SafetyConfig cfg = newSafetyConfig(tempDir);
        JmxService jmx = new JmxService(cfg);
        jmx.createHttpPlan("plans/mcp.jmx", "MCP Plan", "TG", 1, 0, 1, 0, null, null, true,
                List.of(new HttpRequestSpec("Health", "GET", "http://127.0.0.1:" + port + "/api/login",
                        null, null, null, null, null, 200, null, null)));

        PipedOutputStream clientToServerOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServerOut, 65536);

        PipedOutputStream serverOut = new PipedOutputStream();
        PipedInputStream clientFromServerIn = new PipedInputStream(serverOut, 65536);

        McpSyncServer server = JMeterMcpServerMain.startServer(serverIn, serverOut, cfg);
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(clientToServerOut, StandardCharsets.UTF_8));
             BufferedReader reader = new BufferedReader(new InputStreamReader(clientFromServerIn, StandardCharsets.UTF_8))) {

            // 1. initialize
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"test-client\",\"version\":\"1.0\"}}}\n");
            writer.flush();
            JsonNode initResp = JSON.readTree(reader.readLine());
            assertEquals(1, initResp.get("id").asInt());
            assertEquals(JMeterMcpServerMain.SERVER_NAME, initResp.path("result").path("serverInfo").path("name").asText());

            // 2. notifications/initialized
            writer.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n");
            writer.flush();

            // 3. tools/list
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}\n");
            writer.flush();
            JsonNode listResp = JSON.readTree(reader.readLine());
            JsonNode tools = listResp.path("result").path("tools");
            assertEquals(15, tools.size());

            // 4. tools/call -> inspect_jmx
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"inspect_jmx\",\"arguments\":{\"jmxPath\":\"plans/mcp.jmx\"}}}\n");
            writer.flush();
            JsonNode callResp = JSON.readTree(reader.readLine());
            assertFalse(callResp.path("result").path("isError").asBoolean());
            String text = callResp.path("result").path("content").get(0).path("text").asText();
            assertTrue(text.contains("MCP Plan"));
            assertTrue(text.contains("HTTPSamplerProxy"));
        } finally {
            server.closeGracefully();
        }
    }

    @Test
    void remoteWorkerServerDispatchAuthAndAutoJtlSync(@TempDir Path tempDir) throws Exception {
        Path serverDir = tempDir.resolve("remote-worker");
        Path clientDir = tempDir.resolve("local-client");
        Files.createDirectories(serverDir);
        Files.createDirectories(clientDir);

        String apiKey = "secret-worker-token-123";
        SafetyConfig serverCfg = new SafetyConfig(
                serverDir, serverDir.resolve("runs"), false,
                List.of("127.0.0.1", "localhost"), List.of(),
                50, 120, false, null, null,
                "local", null, null, apiKey, 3);
        JmxService serverJmx = new JmxService(serverCfg);
        ExecutionManager serverExec = new ExecutionManager(serverCfg, serverJmx);

        RemoteWorkerServer workerServer = new RemoteWorkerServer("127.0.0.1", 0, serverCfg, serverExec, false);
        InetSocketAddress bound = workerServer.start();
        String workerUrl = "http://127.0.0.1:" + bound.getPort();

        try {
            // 1. Verify wrong Bearer token is rejected with 401
            RemoteWorkerClient badClient = new RemoteWorkerClient(workerUrl, "wrong-token");
            IOException authErr = assertThrows(IOException.class, () -> badClient.getRemoteStatus("nonexistent"));
            assertTrue(authErr.getMessage().contains("401"), "Expected 401 error, got: " + authErr.getMessage());

            // 2. Configure local client with default=local + remote worker URL & valid token
            SafetyConfig clientCfg = new SafetyConfig(
                    clientDir, clientDir.resolve("runs"), false,
                    List.of("127.0.0.1", "localhost"), List.of(),
                    50, 120, false, null, null,
                    "local", workerUrl, apiKey, null, 3);
            JmxService clientJmx = new JmxService(clientCfg);
            ExecutionManager clientExec = new ExecutionManager(clientCfg, clientJmx);
            JtlAnalyzer clientAnalyzer = new JtlAnalyzer(clientCfg);

            // Check execution config reports healthy remote worker
            Map<String, Object> execCfg = clientExec.getExecutionConfig();
            assertEquals("local", execCfg.get("defaultExecutionMode"));
            assertEquals(true, execCfg.get("remoteWorkerConfigured"));
            @SuppressWarnings("unchecked")
            Map<String, Object> health = (Map<String, Object>) execCfg.get("remoteWorkerHealth");
            assertEquals("ok", health.get("status"));

            // 3. Author plan locally, dispatch with executionTarget="remote"
            HttpRequestSpec req = new HttpRequestSpec(
                    "Remote Login", "POST", "http://127.0.0.1:" + port + "/api/login",
                    Map.of(), "{\"mode\":\"remote\"}", "application/json", 5000, 5000, 200, null, null);
            clientJmx.createHttpPlan("plans/remote.jmx", "Remote Plan", "TG", 2, 0, 4, 0, null, null, false, List.of(req));

            Map<String, Object> started = clientExec.startTestRun("plans/remote.jmx", "cloud", null, 256, "remote");
            assertEquals("remote", started.get("executionTarget"));
            String runId = started.get("runId").toString();

            // 4. Poll until COMPLETED — JTL must auto-sync back into local clientDir
            Map<String, Object> status = null;
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                status = clientExec.getTestStatus(runId);
                if ("COMPLETED".equals(status.get("state")) || "FAILED".equals(status.get("state"))) {
                    break;
                }
                Thread.sleep(300);
            }
            assertNotNull(status);
            assertEquals("COMPLETED", status.get("state"), "Remote status: " + status);
            assertEquals("remote", status.get("executionTarget"));
            assertEquals(true, status.get("jtlSynced"));

            Path syncedJtl = Path.of(status.get("jtlPath").toString());
            assertTrue(syncedJtl.startsWith(clientDir), "JTL should be synced into local client workspace");
            assertTrue(Files.isRegularFile(syncedJtl));

            // 5. Analyze synced remote JTL locally
            Map<String, Object> analysis = clientAnalyzer.analyzeJtl(syncedJtl.toString(), 1000.0, 1.0);
            @SuppressWarnings("unchecked")
            Map<String, Object> overall = (Map<String, Object>) analysis.get("overall");
            assertEquals(8, ((Number) overall.get("totalSamples")).intValue());
            assertEquals(0.0, ((Number) overall.get("errorRatePercent")).doubleValue());
        } finally {
            workerServer.stop();
        }
    }

    @Test
    void externalLocalJmeterModeAndThirdPartyPluginXmlFallback(@TempDir Path tempDir) throws Exception {
        boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path fakeHome = tempDir.resolve("local-jmeter");
        Path fakeBinDir = fakeHome.resolve("bin");
        Files.createDirectories(fakeBinDir);
        Path fakeBin = fakeBinDir.resolve(isWin ? "jmeter.bat" : "jmeter");

        if (isWin) {
            // Minimal mock jmeter.bat that finds "-l <jtl>" and writes 2 sample CSV rows
            Files.writeString(fakeBin, """
                    @echo off
                    setlocal enabledelayedexpansion
                    set JTL=
                    :loop
                    if "%~1"=="" goto done
                    if "%~1"=="-l" (
                      set JTL=%~2
                      shift
                    )
                    shift
                    goto loop
                    :done
                    > "%JTL%" echo timeStamp,elapsed,label,responseCode,responseMessage,threadName,dataType,success,failureMessage,bytes,sentBytes,grpThreads,allThreads,URL,Latency,IdleTime,Connect
                    >> "%JTL%" echo 1700000000000,25,gRPC Call,200,OK,tg1,text,true,,120,40,1,1,grpc://127.0.0.1/svc,20,0,2
                    >> "%JTL%" echo 1700000000100,35,gRPC Call,200,OK,tg1,text,true,,120,40,1,1,grpc://127.0.0.1/svc,30,0,3
                    exit /b 0
                    """);
        } else {
            Files.writeString(fakeBin, """
                    #!/usr/bin/env sh
                    JTL=""
                    while [ $# -gt 0 ]; do
                      if [ "$1" = "-l" ]; then
                        JTL="$2"
                        shift 2
                      else
                        shift
                      fi
                    done
                    cat << 'EOF' > "$JTL"
                    timeStamp,elapsed,label,responseCode,responseMessage,threadName,dataType,success,failureMessage,bytes,sentBytes,grpThreads,allThreads,URL,Latency,IdleTime,Connect
                    1700000000000,25,gRPC Call,200,OK,tg1,text,true,,120,40,1,1,grpc://127.0.0.1/svc,20,0,2
                    1700000000100,35,gRPC Call,200,OK,tg1,text,true,,120,40,1,1,grpc://127.0.0.1/svc,30,0,3
                    EOF
                    exit 0
                    """);
            fakeBin.toFile().setExecutable(true);
        }

        SafetyConfig cfg = new SafetyConfig(
                tempDir, tempDir.resolve("runs"), false,
                List.of("127.0.0.1", "localhost"), List.of(),
                50, 120, false,
                fakeHome.toString(), null,
                "local", null, null, null, 3,
                "external", null);

        JmxService jmx = new JmxService(cfg);
        ExecutionManager exec = new ExecutionManager(cfg, jmx);
        JtlAnalyzer analyzer = new JtlAnalyzer(cfg);

        // 1. Execution config reports external JMeter available
        Map<String, Object> execCfg = exec.getExecutionConfig();
        assertEquals("external", execCfg.get("engineMode"));
        assertEquals(true, execCfg.get("externalJmeterAvailable"));
        assertEquals(fakeBin.toAbsolutePath().normalize().toString(), execCfg.get("externalJmeterBin"));

        // 2. Write a JMX containing a third-party plugin class not in embedded JMeter
        Path pluginJmx = tempDir.resolve("plans/plugin-grpc.jmx");
        Files.createDirectories(pluginJmx.getParent());
        Files.writeString(pluginJmx, """
                <?xml version="1.0" encoding="UTF-8"?>
                <jmeterTestPlan version="1.2" properties="5.0" jmeter="5.6.3">
                  <hashTree>
                    <TestPlan guiclass="TestPlanGui" testclass="TestPlan" testname="Plugin Plan" enabled="true"/>
                    <hashTree>
                      <ThreadGroup guiclass="ThreadGroupGui" testclass="ThreadGroup" testname="TG" enabled="true">
                        <stringProp name="ThreadGroup.num_threads">2</stringProp>
                      </ThreadGroup>
                      <hashTree>
                        <com.example.plugins.CustomGrpcSampler testclass="com.example.plugins.CustomGrpcSampler" testname="gRPC Call" enabled="true">
                          <stringProp name="HTTPSampler.domain">127.0.0.1</stringProp>
                        </com.example.plugins.CustomGrpcSampler>
                        <hashTree/>
                      </hashTree>
                    </hashTree>
                  </hashTree>
                </jmeterTestPlan>
                """);

        // 3. inspectJmx falls back cleanly to XML tree inspection
        Map<String, Object> inspected = jmx.inspectJmx("plans/plugin-grpc.jmx", false);
        assertEquals("xml_fallback_third_party_plugins", inspected.get("parser"));
        assertTrue(inspected.toString().contains("CustomGrpcSampler"));

        // 4. Safety check still blocks dangerous scripting elements in third-party plugin JMX
        Path dangerousPluginJmx = tempDir.resolve("plans/dangerous-plugin.jmx");
        Files.writeString(dangerousPluginJmx, """
                <?xml version="1.0" encoding="UTF-8"?>
                <jmeterTestPlan version="1.2" properties="5.0" jmeter="5.6.3">
                  <hashTree>
                    <TestPlan testclass="TestPlan" testname="Bad" enabled="true"/>
                    <hashTree>
                      <com.example.plugins.CustomGrpcSampler testclass="com.example.plugins.CustomGrpcSampler" testname="gRPC" enabled="true"/>
                      <hashTree/>
                      <JSR223Sampler testclass="JSR223Sampler" testname="Shell" enabled="true"/>
                      <hashTree/>
                    </hashTree>
                  </hashTree>
                </jmeterTestPlan>
                """);
        assertThrows(SecurityException.class, () -> jmx.validateJmxFileSafety(dangerousPluginJmx, true, true));

        // 5. Run with external local JMeter CLI & verify live/final JTL stats + JtlAnalyzer
        Map<String, Object> started = exec.startTestRun("plans/plugin-grpc.jmx", "grpc-ext", null, 256, "local", "external");
        assertEquals("external", started.get("engineMode"));
        String runId = started.get("runId").toString();

        Map<String, Object> status = null;
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            status = exec.getTestStatus(runId);
            if ("COMPLETED".equals(status.get("state")) || "FAILED".equals(status.get("state"))) {
                break;
            }
            Thread.sleep(200);
        }
        assertNotNull(status);
        assertEquals("COMPLETED", status.get("state"), "External status: " + status);
        assertEquals("external", status.get("engineMode"));
        assertEquals(2L, ((Number) status.get("totalSamples")).longValue());

        Map<String, Object> analysis = analyzer.analyzeJtl(status.get("jtlPath").toString(), 1000.0, 1.0);
        @SuppressWarnings("unchecked")
        Map<String, Object> overall = (Map<String, Object>) analysis.get("overall");
        assertEquals(2, ((Number) overall.get("totalSamples")).intValue());
        assertEquals(30.0, ((Number) overall.get("avgMs")).doubleValue());
    }
}
