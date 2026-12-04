# JMeter MCP Server

Native Java **Model Context Protocol (MCP)** Server for Apache JMeter — designed for AI agents to **author, inspect, modify, smoke-validate, asynchronously execute, and analyze** JMeter load tests without fragile raw XML editing or external JMeter binary setup.

## Architecture (Hybrid Native Control Plane + Isolated Worker)

- **Native JMeter Control Plane (In-Process, Java 17 + Official MCP Java SDK 1.0.0 + Apache JMeter 5.6.3)**
  - Uses JMeter's official `SaveService`, `HashTree`, `DslPrinterTraverser`, `BasicCurlParser`, and `ReportGenerator` directly.
  - Self-contained: automatically extracts `bin/*.properties` and `report-template/` from `ApacheJMeter_config` on the classpath when `JMETER_HOME` is unset.
  - Protects MCP `stdio` JSON-RPC framing by redirecting `System.out` to `System.err` while dedicating original `stdout` strictly to `StdioServerTransportProvider`.
- **Isolated Async Load Execution (Child JVM Worker)**
  - `start_test_run` spawns an isolated child JVM (`JMeterWorkerMain`) per run so JMeter's static singletons (`StandardJMeterEngine`) and high load heap usage never affect the MCP Server.
  - Streams structured real-time KPIs (`status.json`) and supports graceful `STOP` / `STOP_NOW` via worker stdin.
- **Built-in Safety Guardrails**
  - Workspace path sandboxing (`JMETER_MCP_WORKSPACE`)
  - Target host allowlist / denylist (`JMETER_MCP_ALLOWED_HOSTS`, `JMETER_MCP_BLOCKED_HOSTS`)
  - Concurrency & duration caps (`JMETER_MCP_MAX_THREADS`, `JMETER_MCP_MAX_DURATION_SEC`)
  - Arbitrary-code scripting elements (JSR223 / BeanShell / OSProcessSampler) blocked by default (`JMETER_MCP_ALLOW_SCRIPTING=false`)

## Available MCP Tools (14)

### 1. Test Plan Authoring & Editing
- `inspect_jmx`: Parse `.jmx` into a compact structured JSON tree (optionally including non-default JMeter DSL) + safety warnings.
- `create_http_plan`: Generate a valid `.jmx` with ThreadGroup, CookieManager, Default Headers, HTTP requests, status assertions, and JSONPath extractors.
- `import_curl_to_jmx`: Convert a `curl` command into a runnable `.jmx` using JMeter's `BasicCurlParser`.
- `add_http_request`: Append an HTTP Sampler (+ headers / assertion / JSONPath extractor) into an existing `.jmx`.
- `add_assertion`: Add `status_code`, `body_contains`, `body_regex`, or `duration_ms` assertions.
- `update_jmx_params`: Safely update threads, ramp-up, loops, duration, URL/host/port/path/method/body, or TestPlan variables.
- `dry_run_jmx`: Fast 1-thread, 1-loop in-memory smoke validation returning status codes, timings, assertion failures, and response previews.

### 2. Isolated Async Execution
- `start_test_run`: Launch an isolated child-JVM load test and return `runId` immediately.
- `get_test_status`: Read live/final TPS, latency, active threads, error rate, and JTL path.
- `list_test_runs`: List active and recent runs.
- `stop_test_run`: Gracefully or forcefully stop an active run.

### 3. Result Analysis & Reporting
- `analyze_jtl`: Compute overall & per-endpoint KPIs (P50/P90/P95/P99, TPS, error rate), Top errors, and automated bottleneck findings.
- `compare_runs`: Compare baseline vs candidate JTL runs and flag latency/TPS/error-rate regressions.
- `generate_html_report`: Generate Apache JMeter's official interactive HTML Dashboard report.

## Build & Package

Requires **JDK 17+**.

```bash
# Run unit & end-to-end integration tests
./gradlew test

# Build standalone distribution (generates build/install/jmeter-mcp-server/bin/jmeter-mcp-server[.bat])
./gradlew installDist
```

## MCP Client Configuration Example

After running `./gradlew installDist`:

```json
{
  "mcpServers": {
    "jmeter": {
      "command": "E:/opc/jmeter-mcp-server/build/install/jmeter-mcp-server/bin/jmeter-mcp-server.bat",
      "env": {
        "JMETER_MCP_WORKSPACE": "E:/my-perf-tests",
        "JMETER_MCP_ALLOWED_HOSTS": "localhost,127.0.0.1,*.staging.internal",
        "JMETER_MCP_MAX_THREADS": "200",
        "JMETER_MCP_MAX_DURATION_SEC": "600",
        "JMETER_MCP_ALLOW_SCRIPTING": "false"
      }
    }
  }
}
```

## Environment Variables

| Variable | Default | Description |
| --- | --- | --- |
| `JMETER_MCP_WORKSPACE` | Current working directory | Sandbox root for `.jmx`, `.jtl`, and report paths |
| `JMETER_MCP_ALLOW_ANY_PATH` | `false` | Allow paths outside `JMETER_MCP_WORKSPACE` |
| `JMETER_MCP_RUNS_DIR` | `<workspace>/.jmeter-mcp-runs` | Directory storing async run JTLs, logs, and status files |
| `JMETER_MCP_ALLOWED_HOSTS` | *(empty = all except blocked)* | Comma-separated host allowlist (supports `*.domain.com`) |
| `JMETER_MCP_BLOCKED_HOSTS` | *(empty)* | Comma-separated host denylist |
| `JMETER_MCP_MAX_THREADS` | `200` | Maximum allowed virtual users |
| `JMETER_MCP_MAX_DURATION_SEC` | `600` | Maximum allowed scheduled test duration in seconds |
| `JMETER_MCP_ALLOW_SCRIPTING` | `false` | Allow JSR223 / BeanShell / OS Process samplers |
| `JMETER_HOME` | *(auto-extracted)* | Optional external Apache JMeter home directory |
