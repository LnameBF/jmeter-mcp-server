package com.opc.jmeter.mcp;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.opc.jmeter.mcp.config.SafetyConfig;
import com.opc.jmeter.mcp.remote.RemoteWorkerServer;
import com.opc.jmeter.mcp.runtime.JMeterBootstrap;
import com.opc.jmeter.mcp.service.ExecutionManager;
import com.opc.jmeter.mcp.service.JmxService;
import com.opc.jmeter.mcp.service.JmxService.HttpRequestSpec;
import com.opc.jmeter.mcp.service.JtlAnalyzer;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Tool;

/**
 * Entry point for the Apache JMeter MCP Server (Option B: Native JMeter Java control plane
 * + isolated child-JVM async load test execution).
 */
public final class JMeterMcpServerMain {

    private static final Logger log = LoggerFactory.getLogger(JMeterMcpServerMain.class);
    private static final ObjectMapper PRETTY_JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public static final String SERVER_NAME = "jmeter-mcp-server";
    public static final String SERVER_VERSION = "0.1.0";

    public static void main(String[] args) throws Exception {
        String mode = System.getenv("JMETER_MCP_MODE");
        String host = System.getenv("JMETER_MCP_WORKER_HOST");
        int port = parseIntEnv("JMETER_MCP_WORKER_PORT", 8090);

        for (int i = 0; i < args.length; i++) {
            if ("--mode".equals(args[i]) && i + 1 < args.length) {
                mode = args[++i];
            } else if (args[i].startsWith("--mode=")) {
                mode = args[i].substring("--mode=".length());
            } else if ("--host".equals(args[i]) && i + 1 < args.length) {
                host = args[++i];
            } else if (args[i].startsWith("--host=")) {
                host = args[i].substring("--host=".length());
            } else if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if (args[i].startsWith("--port=")) {
                port = Integer.parseInt(args[i].substring("--port=".length()));
            }
        }

        if ("worker-server".equalsIgnoreCase(mode)) {
            startRemoteWorkerServerMode(host != null ? host : "0.0.0.0", port);
            return;
        }

        // Protect MCP stdio JSON-RPC framing from any JMeter/plugin System.out writes
        PrintStream mcpStdout = JMeterBootstrap.captureOriginalStdoutAndRedirect();

        SafetyConfig safetyConfig = SafetyConfig.fromEnv();
        JMeterBootstrap.ensureInitialized(safetyConfig.getEmbeddedJmeterHome());

        McpSyncServer server = startServer(System.in, mcpStdout, safetyConfig);
        log.info("{} v{} ready on stdio (workspace={}, defaultExecutionMode={}, engineMode={}, externalJmeter={}, remoteWorker={}, maxThreads={}, maxDurationSec={}, allowScripting={})",
                SERVER_NAME,
                SERVER_VERSION,
                safetyConfig.getWorkspaceRoot(),
                safetyConfig.getDefaultExecutionMode(),
                safetyConfig.getEngineMode(),
                safetyConfig.resolveExternalJmeterBin() != null ? safetyConfig.resolveExternalJmeterBin() : "not-found",
                safetyConfig.getRemoteWorkerUrl() != null ? safetyConfig.getRemoteWorkerUrl() : "none",
                safetyConfig.getMaxThreads(),
                safetyConfig.getMaxDurationSeconds(),
                safetyConfig.isAllowScripting());

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.closeGracefully();
            } catch (Exception ignored) {
                // shutdown
            }
        }, "mcp-server-shutdown"));
    }

    private static void startRemoteWorkerServerMode(String host, int port) throws Exception {
        SafetyConfig safetyConfig = SafetyConfig.fromEnv();
        JMeterBootstrap.ensureInitialized(safetyConfig.getEmbeddedJmeterHome());
        JmxService jmxService = new JmxService(safetyConfig);
        ExecutionManager executionManager = new ExecutionManager(safetyConfig, jmxService);
        boolean allowUnauth = Boolean.parseBoolean(System.getenv("JMETER_MCP_ALLOW_UNAUTHENTICATED_WORKER"));

        RemoteWorkerServer workerServer = new RemoteWorkerServer(host, port, safetyConfig, executionManager, allowUnauth);
        workerServer.start();
        Runtime.getRuntime().addShutdownHook(new Thread(workerServer::stop, "remote-worker-shutdown"));
    }

    private static int parseIntEnv(String key, int def) {
        String raw = System.getenv(key);
        if (raw == null || raw.isBlank()) {
            return def;
        }
        return Integer.parseInt(raw.trim());
    }

    public static McpSyncServer startServer(InputStream in, OutputStream out, SafetyConfig safetyConfig) {
        McpJsonMapper mcpJsonMapper = McpJsonDefaults.getMapper();
        StdioServerTransportProvider transport = new StdioServerTransportProvider(mcpJsonMapper, in, out);

        JmxService jmxService = new JmxService(safetyConfig);
        ExecutionManager executionManager = new ExecutionManager(safetyConfig, jmxService);
        JtlAnalyzer jtlAnalyzer = new JtlAnalyzer(safetyConfig);

        List<SyncToolSpecification> tools = buildToolSpecs(mcpJsonMapper, jmxService, executionManager, jtlAnalyzer);

        return McpServer.sync(transport)
                .serverInfo(SERVER_NAME, SERVER_VERSION)
                .instructions("""
                        Apache JMeter MCP Server for AI-assisted load test authoring, smoke validation,
                        isolated asynchronous load execution, and JTL performance analysis.
                        Recommended workflow:
                        1. Create or import a plan (create_http_plan / import_curl_to_jmx) or inspect an existing one (inspect_jmx).
                        2. Refine requests/assertions/params (add_http_request, add_assertion, update_jmx_params).
                        3. Validate correctness first with dry_run_jmx (1 thread, 1 loop).
                        4. Launch load asynchronously with start_test_run, monitor via get_test_status, and stop if needed with stop_test_run.
                        5. Analyze results with analyze_jtl, compare_runs, and generate_html_report.
                        """)
                .capabilities(ServerCapabilities.builder()
                        .tools(true)
                        .logging()
                        .build())
                .tools(tools)
                .build();
    }

    private static List<SyncToolSpecification> buildToolSpecs(
            McpJsonMapper mapper,
            JmxService jmxService,
            ExecutionManager executionManager,
            JtlAnalyzer jtlAnalyzer) {
        List<SyncToolSpecification> specs = new ArrayList<>();

        // 1. inspect_jmx
        specs.add(tool(mapper,
                "inspect_jmx",
                "Parse a JMeter .jmx test plan into a compact structured JSON tree (optionally including non-default JMeter DSL) and report safety warnings.",
                """
                {
                  "type": "object",
                  "properties": {
                    "jmxPath": { "type": "string", "description": "Path to the .jmx file (relative to workspace or absolute inside workspace)." },
                    "includeDsl": { "type": "boolean", "description": "If true, also returns concise non-default JMeter DSL text.", "default": false }
                  },
                  "required": ["jmxPath"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return jmxService.inspectJmx(reqStr(a, "jmxPath"), optBool(a, "includeDsl", false));
                }));

        // 2. create_http_plan
        specs.add(tool(mapper,
                "create_http_plan",
                "Create a valid JMeter .jmx HTTP load test plan natively via JMeter SaveService (supports multiple requests, headers, cookies, status assertions, and JSONPath variable extractors).",
                """
                {
                  "type": "object",
                  "properties": {
                    "outputPath": { "type": "string", "description": "Output .jmx file path." },
                    "planName": { "type": "string", "description": "TestPlan name." },
                    "threadGroupName": { "type": "string", "description": "ThreadGroup name." },
                    "threads": { "type": "integer", "description": "Concurrent virtual users (default 10).", "default": 10 },
                    "rampUpSeconds": { "type": "integer", "description": "Ramp-up time in seconds (default 5).", "default": 5 },
                    "loops": { "type": "integer", "description": "Iterations per thread (-1 for infinite when durationSeconds > 0). Default 1.", "default": 1 },
                    "durationSeconds": { "type": "integer", "description": "Optional test duration in seconds (0 disables scheduler).", "default": 0 },
                    "variables": { "type": "object", "additionalProperties": { "type": "string" }, "description": "Optional TestPlan User Defined Variables." },
                    "defaultHeaders": { "type": "object", "additionalProperties": { "type": "string" }, "description": "Optional HTTP headers applied to all requests." },
                    "enableCookies": { "type": "boolean", "description": "Attach HTTP Cookie Manager (default true).", "default": true },
                    "requests": {
                      "type": "array",
                      "description": "Ordered list of HTTP requests to include.",
                      "items": {
                        "type": "object",
                        "properties": {
                          "name": { "type": "string" },
                          "method": { "type": "string", "description": "GET, POST, PUT, DELETE, PATCH, etc." },
                          "url": { "type": "string", "description": "Full URL, e.g. http://localhost:8080/api/health" },
                          "headers": { "type": "object", "additionalProperties": { "type": "string" } },
                          "body": { "type": "string" },
                          "contentType": { "type": "string" },
                          "connectTimeoutMs": { "type": "integer" },
                          "responseTimeoutMs": { "type": "integer" },
                          "expectedStatusCode": { "type": "integer", "description": "If set, attaches an HTTP status code assertion." },
                          "jsonExtractVar": { "type": "string", "description": "Optional JMeter variable name to extract from JSON response." },
                          "jsonExtractPath": { "type": "string", "description": "JSONPath expression, e.g. $.data.token" }
                        },
                        "required": ["url"]
                      }
                    }
                  },
                  "required": ["outputPath", "requests"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    List<HttpRequestSpec> requests = parseRequestList(a.get("requests"));
                    return jmxService.createHttpPlan(
                            reqStr(a, "outputPath"),
                            optStr(a, "planName"),
                            optStr(a, "threadGroupName"),
                            optInt(a, "threads", 10),
                            optInt(a, "rampUpSeconds", 5),
                            optInt(a, "loops", 1),
                            optInt(a, "durationSeconds", 0),
                            optStringMap(a, "variables"),
                            optStringMap(a, "defaultHeaders"),
                            optBool(a, "enableCookies", true),
                            requests);
                }));

        // 3. import_curl_to_jmx
        specs.add(tool(mapper,
                "import_curl_to_jmx",
                "Parse a cURL command using JMeter's built-in BasicCurlParser and save it as a runnable .jmx test plan.",
                """
                {
                  "type": "object",
                  "properties": {
                    "curlCommand": { "type": "string", "description": "Full curl command string." },
                    "outputPath": { "type": "string", "description": "Output .jmx file path." },
                    "planName": { "type": "string" },
                    "threads": { "type": "integer", "default": 10 },
                    "rampUpSeconds": { "type": "integer", "default": 5 },
                    "loops": { "type": "integer", "default": 1 },
                    "durationSeconds": { "type": "integer", "default": 0 },
                    "expectedStatusCode": { "type": "integer", "description": "Optional HTTP status code assertion (e.g. 200)." }
                  },
                  "required": ["curlCommand", "outputPath"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return jmxService.importCurlToJmx(
                            reqStr(a, "curlCommand"),
                            reqStr(a, "outputPath"),
                            optStr(a, "planName"),
                            optInt(a, "threads", 10),
                            optInt(a, "rampUpSeconds", 5),
                            optInt(a, "loops", 1),
                            optInt(a, "durationSeconds", 0),
                            optNullableInt(a, "expectedStatusCode"));
                }));

        // 4. add_http_request
        specs.add(tool(mapper,
                "add_http_request",
                "Add a new HTTP Sampler (with optional headers, status assertion, and JSONPath extractor) into an existing .jmx ThreadGroup.",
                """
                {
                  "type": "object",
                  "properties": {
                    "jmxPath": { "type": "string", "description": "Existing .jmx file path." },
                    "outputPath": { "type": "string", "description": "Optional output path (defaults to overwriting jmxPath)." },
                    "threadGroupName": { "type": "string", "description": "Optional ThreadGroup name (defaults to first ThreadGroup)." },
                    "name": { "type": "string" },
                    "method": { "type": "string", "default": "GET" },
                    "url": { "type": "string" },
                    "headers": { "type": "object", "additionalProperties": { "type": "string" } },
                    "body": { "type": "string" },
                    "contentType": { "type": "string" },
                    "connectTimeoutMs": { "type": "integer" },
                    "responseTimeoutMs": { "type": "integer" },
                    "expectedStatusCode": { "type": "integer" },
                    "jsonExtractVar": { "type": "string" },
                    "jsonExtractPath": { "type": "string" }
                  },
                  "required": ["jmxPath", "url"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return jmxService.addHttpRequest(
                            reqStr(a, "jmxPath"),
                            optStr(a, "outputPath"),
                            optStr(a, "threadGroupName"),
                            parseRequestSpec(a));
                }));

        // 5. add_assertion
        specs.add(tool(mapper,
                "add_assertion",
                "Attach an assertion (status_code, body_contains, body_regex, or duration_ms) to a sampler or thread group in an existing .jmx.",
                """
                {
                  "type": "object",
                  "properties": {
                    "jmxPath": { "type": "string" },
                    "outputPath": { "type": "string", "description": "Optional output path (defaults to overwriting jmxPath)." },
                    "targetElementName": { "type": "string", "description": "Exact name of sampler or thread group (defaults to first ThreadGroup)." },
                    "assertionType": { "type": "string", "enum": ["status_code", "body_contains", "body_regex", "duration_ms"] },
                    "expectedValue": { "type": "string", "description": "Expected status code, substring, or regex pattern." },
                    "maxDurationMs": { "type": "integer", "description": "Max allowed response duration in ms (for duration_ms)." }
                  },
                  "required": ["jmxPath", "assertionType"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return jmxService.addAssertion(
                            reqStr(a, "jmxPath"),
                            optStr(a, "outputPath"),
                            optStr(a, "targetElementName"),
                            reqStr(a, "assertionType"),
                            optStr(a, "expectedValue"),
                            optNullableInt(a, "maxDurationMs"));
                }));

        // 6. update_jmx_params
        specs.add(tool(mapper,
                "update_jmx_params",
                "Safely modify load parameters (threads, rampUpSeconds, loops, durationSeconds), HTTP sampler fields (protocol, domain, port, path, method, body), or TestPlan variables in an existing .jmx.",
                """
                {
                  "type": "object",
                  "properties": {
                    "jmxPath": { "type": "string" },
                    "outputPath": { "type": "string", "description": "Optional output path (defaults to overwriting jmxPath)." },
                    "threadGroupName": { "type": "string", "description": "If omitted, updates all ThreadGroups." },
                    "threads": { "type": "integer" },
                    "rampUpSeconds": { "type": "integer" },
                    "loops": { "type": "integer" },
                    "durationSeconds": { "type": "integer" },
                    "samplerName": { "type": "string", "description": "If omitted, updates all HTTPSamplerProxy elements." },
                    "protocol": { "type": "string" },
                    "domain": { "type": "string" },
                    "port": { "type": "integer" },
                    "path": { "type": "string" },
                    "method": { "type": "string" },
                    "body": { "type": "string" },
                    "variables": { "type": "object", "additionalProperties": { "type": "string" } }
                  },
                  "required": ["jmxPath"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return jmxService.updateJmxParams(
                            reqStr(a, "jmxPath"),
                            optStr(a, "outputPath"),
                            optStr(a, "threadGroupName"),
                            optNullableInt(a, "threads"),
                            optNullableInt(a, "rampUpSeconds"),
                            optNullableInt(a, "loops"),
                            optNullableInt(a, "durationSeconds"),
                            optStr(a, "samplerName"),
                            optStr(a, "protocol"),
                            optStr(a, "domain"),
                            optNullableInt(a, "port"),
                            optStr(a, "path"),
                            optStr(a, "method"),
                            optStr(a, "body"),
                            optStringMap(a, "variables"));
                }));

        // 7. dry_run_jmx
        specs.add(tool(mapper,
                "dry_run_jmx",
                "Run an in-memory 1-thread, 1-loop smoke validation of a .jmx file (without modifying the file) and return status codes, timings, assertion failures, and response previews.",
                """
                {
                  "type": "object",
                  "properties": {
                    "jmxPath": { "type": "string" },
                    "timeoutSeconds": { "type": "integer", "default": 30 },
                    "maxSamples": { "type": "integer", "default": 50 }
                  },
                  "required": ["jmxPath"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return jmxService.dryRunJmx(
                            reqStr(a, "jmxPath"),
                            optInt(a, "timeoutSeconds", 30),
                            optInt(a, "maxSamples", 50));
                }));

        // 8. start_test_run
        specs.add(tool(mapper,
                "start_test_run",
                "Start an asynchronous JMeter load test either locally (embedded JMeter 5.6.3 or your local installed JMeter CLI with custom plugins) or remotely (configured RemoteWorkerServer). Returns runId immediately; poll progress via get_test_status.",
                """
                {
                  "type": "object",
                  "properties": {
                    "jmxPath": { "type": "string", "description": "Path to .jmx test plan." },
                    "runName": { "type": "string", "description": "Optional label prefix for runId." },
                    "executionTarget": { "type": "string", "enum": ["local", "remote"], "description": "Where load traffic originates from: 'local' (this machine) or 'remote' (configured remote worker server). Defaults to JMETER_MCP_EXECUTION_MODE." },
                    "engineMode": { "type": "string", "enum": ["embedded", "external"], "description": "Which JMeter engine runs the test: 'embedded' (bundled JMeter 5.6.3) or 'external' (local installed JMeter via JMETER_BIN / JMETER_HOME / PATH, supports third-party plugins). Defaults to JMETER_MCP_ENGINE." },
                    "jmeterProperties": { "type": "object", "additionalProperties": { "type": "string" }, "description": "Optional -J key=value runtime property overrides." },
                    "maxHeapMb": { "type": "integer", "description": "Child JVM -Xmx heap size in MB (default 512, max 4096).", "default": 512 }
                  },
                  "required": ["jmxPath"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return executionManager.startTestRun(
                            reqStr(a, "jmxPath"),
                            optStr(a, "runName"),
                            optStringMap(a, "jmeterProperties"),
                            optNullableInt(a, "maxHeapMb"),
                            optStr(a, "executionTarget"),
                            optStr(a, "engineMode"));
                }));

        // 9. get_execution_config
        specs.add(tool(mapper,
                "get_execution_config",
                "Inspect active MCP execution configuration: defaultExecutionMode (local vs remote), safety guardrails, and remote worker server health.",
                """
                {
                  "type": "object",
                  "properties": {}
                }
                """,
                req -> executionManager.getExecutionConfig()));

        // 9. get_test_status
        specs.add(tool(mapper,
                "get_test_status",
                "Get live or final execution status and real-time metrics (state, TPS, avg/min/max latency, error rate, JTL path) for a runId.",
                """
                {
                  "type": "object",
                  "properties": {
                    "runId": { "type": "string" }
                  },
                  "required": ["runId"]
                }
                """,
                req -> executionManager.getTestStatus(reqStr(argsOf(req), "runId"))));

        // 10. list_test_runs
        specs.add(tool(mapper,
                "list_test_runs",
                "List active and recent load test runs sorted newest first.",
                """
                {
                  "type": "object",
                  "properties": {
                    "limit": { "type": "integer", "default": 20 }
                  }
                }
                """,
                req -> executionManager.listTestRuns(optInt(argsOf(req), "limit", 20))));

        // 11. stop_test_run
        specs.add(tool(mapper,
                "stop_test_run",
                "Stop a running asynchronous load test gracefully (or forcefully with force=true).",
                """
                {
                  "type": "object",
                  "properties": {
                    "runId": { "type": "string" },
                    "force": { "type": "boolean", "default": false }
                  },
                  "required": ["runId"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return executionManager.stopTestRun(reqStr(a, "runId"), optBool(a, "force", false));
                }));

        // 12. analyze_jtl
        specs.add(tool(mapper,
                "analyze_jtl",
                "Analyze a JMeter CSV .jtl result file to compute overall & per-endpoint KPIs (P50/P90/P95/P99, TPS, error rate), top error causes, and automated bottleneck findings.",
                """
                {
                  "type": "object",
                  "properties": {
                    "jtlPath": { "type": "string" },
                    "p95ThresholdMs": { "type": "number", "description": "P95 latency bottleneck threshold in ms (default 1000).", "default": 1000 },
                    "errorRateThresholdPercent": { "type": "number", "description": "Error rate bottleneck threshold in percent (default 1.0).", "default": 1.0 }
                  },
                  "required": ["jtlPath"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return jtlAnalyzer.analyzeJtl(
                            reqStr(a, "jtlPath"),
                            optDouble(a, "p95ThresholdMs"),
                            optDouble(a, "errorRateThresholdPercent"));
                }));

        // 13. compare_runs
        specs.add(tool(mapper,
                "compare_runs",
                "Compare two JTL test runs (baseline vs candidate) overall and per endpoint, highlighting latency, throughput, and error-rate regressions.",
                """
                {
                  "type": "object",
                  "properties": {
                    "baselineJtlPath": { "type": "string" },
                    "candidateJtlPath": { "type": "string" }
                  },
                  "required": ["baselineJtlPath", "candidateJtlPath"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return jtlAnalyzer.compareRuns(reqStr(a, "baselineJtlPath"), reqStr(a, "candidateJtlPath"));
                }));

        // 14. generate_html_report
        specs.add(tool(mapper,
                "generate_html_report",
                "Generate Apache JMeter's official interactive HTML Dashboard report from a CSV .jtl file.",
                """
                {
                  "type": "object",
                  "properties": {
                    "jtlPath": { "type": "string" },
                    "outputDir": { "type": "string", "description": "Optional output directory (defaults to <jtlDir>/html-report)." }
                  },
                  "required": ["jtlPath"]
                }
                """,
                req -> {
                    Map<String, Object> a = argsOf(req);
                    return jtlAnalyzer.generateHtmlReport(reqStr(a, "jtlPath"), optStr(a, "outputDir"));
                }));

        return specs;
    }

    @FunctionalInterface
    private interface ToolLogic {
        Object run(CallToolRequest request) throws Exception;
    }

    private static SyncToolSpecification tool(
            McpJsonMapper mapper,
            String name,
            String description,
            String inputSchemaJson,
            ToolLogic logic) {
        Tool schema = Tool.builder()
                .name(name)
                .description(description)
                .inputSchema(mapper, inputSchemaJson)
                .build();

        return new SyncToolSpecification(schema, (exchange, request) -> {
            try {
                Object result = logic.run(request);
                String json = PRETTY_JSON.writeValueAsString(result);
                return CallToolResult.builder()
                        .addTextContent(json)
                        .isError(false)
                        .build();
            } catch (Exception e) {
                log.warn("Tool '{}' failed: {}", name, e.getMessage());
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", e.getClass().getSimpleName());
                err.put("message", e.getMessage());
                try {
                    return CallToolResult.builder()
                            .addTextContent(PRETTY_JSON.writeValueAsString(err))
                            .isError(true)
                            .build();
                } catch (Exception jsonEx) {
                    return CallToolResult.builder()
                            .addTextContent(e.getClass().getSimpleName() + ": " + e.getMessage())
                            .isError(true)
                            .build();
                }
            }
        });
    }

    private static Map<String, Object> argsOf(CallToolRequest req) {
        return req.arguments() != null ? req.arguments() : Map.of();
    }

    private static String reqStr(Map<String, Object> a, String key) {
        Object v = a.get(key);
        if (v == null || v.toString().isBlank()) {
            throw new IllegalArgumentException("Missing required argument: " + key);
        }
        return v.toString();
    }

    private static String optStr(Map<String, Object> a, String key) {
        Object v = a.get(key);
        return v == null ? null : v.toString();
    }

    private static int optInt(Map<String, Object> a, String key, int def) {
        Integer v = optNullableInt(a, key);
        return v != null ? v : def;
    }

    private static Integer optNullableInt(Map<String, Object> a, String key) {
        Object v = a.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        return Integer.parseInt(v.toString().trim());
    }

    private static Double optDouble(Map<String, Object> a, String key) {
        Object v = a.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        return Double.parseDouble(v.toString().trim());
    }

    private static boolean optBool(Map<String, Object> a, String key, boolean def) {
        Object v = a.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(v.toString().trim());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> optStringMap(Map<String, Object> a, String key) {
        Object v = a.get(key);
        if (!(v instanceof Map<?, ?> raw)) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        raw.forEach((k, val) -> {
            if (k != null && val != null) {
                out.put(k.toString(), val.toString());
            }
        });
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<HttpRequestSpec> parseRequestList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("requests must be a JSON array");
        }
        List<HttpRequestSpec> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("Each request item must be an object");
            }
            out.add(parseRequestSpec((Map<String, Object>) map));
        }
        return out;
    }

    private static HttpRequestSpec parseRequestSpec(Map<String, Object> m) {
        return new HttpRequestSpec(
                optStr(m, "name"),
                optStr(m, "method"),
                reqStr(m, "url"),
                optStringMap(m, "headers"),
                optStr(m, "body"),
                optStr(m, "contentType"),
                optNullableInt(m, "connectTimeoutMs"),
                optNullableInt(m, "responseTimeoutMs"),
                optNullableInt(m, "expectedStatusCode"),
                optStr(m, "jsonExtractVar"),
                optStr(m, "jsonExtractPath"));
    }
}
