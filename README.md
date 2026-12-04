# JMeter MCP Server 项目说明

基于 **Java 17 + 官方 MCP Java SDK (`1.0.0`) + Apache JMeter (`5.6.3`)** 实现的原生 JMeter MCP（Model Context Protocol）服务端。

专为 AI Agent（Cursor、Claude Desktop、Windsurf、T3 Code 等）打造，提供**免安装本地 JMeter、原生结构化编排 `.jmx`、单线程冒烟校验、本地/远程可切换异步压测、JTL 性能瓶颈分析与原生 HTML 报告生成**的完整闭环能力。

---

## 一、整体架构

项目采用 **“本地原生控制面 + 可配置本地/远程隔离压测执行”** 混合架构：

```text
AI 客户端（Cursor / Claude Desktop / Windsurf / T3 Code）
   │  stdio JSON-RPC（客户端无需安装 JMeter）
   ▼
本地 jmeter-mcp-server（内嵌 Apache JMeter 5.6.3）
   ├── .jmx 解析 / 创建 / 修改 / cURL 导入 / 单线程冒烟（SaveService / DslPrinterTraverser / BasicCurlParser）
   ├── JTL 指标分析 / 版本回归对比 / 官方 HTML Dashboard 报告（ReportGenerator）
   └── 异步压测调度 start_test_run(executionTarget = "local" | "remote")
         ├── local（默认） ──► 本机独立子 JVM（JMeterWorkerMain）发流，适合 localhost / 内网 / 开发环境
         └── remote       ──► 云端/Docker RemoteWorkerServer（HTTP + Bearer 鉴权）发流，
                              任务结束后自动将 results.jtl 同步回本地进行分析与出报告
```

### 核心设计特点

1. **零本地 JMeter 安装依赖**：通过内置 `ApacheJMeter_config:5.6.3`，首次启动自动将 `bin/*.properties` 与 `report-template/` 解压至 `~/.jmeter-mcp-server/jmeter-home-5.6.3`，无需手动下载 JMeter 或配置 `JMETER_HOME`。
2. **原生对象树操作，告别 XML 拼接**：直接基于 JMeter `HashTree` 与 `SaveService` 读写 `.jmx`，生成脚本 100% 兼容 JMeter 桌面 GUI 与 CLI。
3. **压测进程完全隔离**：重负载压测运行在独立子 JVM（`JMeterWorkerMain`）中，规避 JMeter 静态单例（`StandardJMeterEngine`）冲突、内存溢出拖垮 MCP 主进程以及 `System.exit` 误杀服务等问题。
4. **stdio 通信零污染**：启动阶段接管原始 `stdout` 专供 MCP JSON-RPC 传输，将 JMeter 内部输出及 Log4j2 日志统一重定向至 `stderr`。
5. **本地/远程无缝切换**：支持环境变量全局切换或单次工具调用指定 `executionTarget`，远程压测完成后自动拉回 JTL，所有分析与报告工具用法完全一致。

---

## 二、已实现的功能（共 15 个 MCP 工具）

### 1. 测试计划编排、修改与冒烟校验（7 个）

| 工具名 | 功能说明 | 常用参数 |
| --- | --- | --- |
| `inspect_jmx` | 解析 `.jmx` 为紧凑 JSON 树结构（可选输出去默认值的 JMeter DSL），并扫描安全风险告警 | `jmxPath`, `includeDsl` |
| `create_http_plan` | 原生创建 HTTP 压测计划（支持多请求、默认 Header、Cookie 管理器、状态码断言、JSONPath 变量提取） | `outputPath`, `planName`, `threads`, `rampUpSeconds`, `loops`, `durationSeconds`, `variables`, `defaultHeaders`, `enableCookies`, `requests` |
| `import_curl_to_jmx` | 调用 JMeter 内置 `BasicCurlParser` 将 `curl` 命令一键转为可运行 `.jmx` | `curlCommand`, `outputPath`, `threads`, `loops`, `expectedStatusCode` |
| `add_http_request` | 向已有 `.jmx` 的指定线程组追加 HTTP 请求（支持串联 `${var}`、独立 Header、状态断言、JSONPath 提取） | `jmxPath`, `outputPath`, `threadGroupName`, `name`, `method`, `url`, `headers`, `body`, `expectedStatusCode`, `jsonExtractVar`, `jsonExtractPath` |
| `add_assertion` | 为指定请求或线程组添加断言：状态码（`status_code`）、响应包含（`body_contains`）、正则（`body_regex`）、耗时上限（`duration_ms`） | `jmxPath`, `targetElementName`, `assertionType`, `expectedValue`, `maxDurationMs` |
| `update_jmx_params` | 安全修改线程数、Ramp-up、循环次数、持续时长、目标协议/域名/端口/路径/方法/请求体及全局变量 | `jmxPath`, `outputPath`, `threadGroupName`, `threads`, `rampUpSeconds`, `loops`, `durationSeconds`, `samplerName`, `domain`, `port`, `path`, `method`, `body`, `variables` |
| `dry_run_jmx` | **不修改磁盘文件**，在内存中强制以 1 线程 1 循环快速冒烟，返回每个请求的状态码、耗时、断言失败原因与响应体预览（前 500 字符） | `jmxPath`, `timeoutSeconds`, `maxSamples` |

### 2. 本地 / 远程异步压测管理（5 个）

| 工具名 | 功能说明 | 常用参数 |
| --- | --- | --- |
| `start_test_run` | 异步启动压测（立即返回 `runId`，不阻塞超时），支持通过 `executionTarget` 选择本机或远程发流，以及通过 `engineMode` 选择内置引擎或本机已安装 JMeter（含第三方插件） | `jmxPath`, `runName`, `executionTarget` (`local`/`remote`), `engineMode` (`embedded`/`external`), `jmeterProperties`, `maxHeapMb` |
| `get_execution_config` | 查看当前默认执行模式、引擎模式（内置/外部 JMeter 可用状态）、安全护栏配置及远程压测节点连通性 | 无 |
| `get_test_status` | 查询指定 `runId` 的实时/最终状态（TPS、平均/最小/最大延迟、错误率、活跃线程数、JTL 路径）；远程任务完成后自动同步 JTL 到本地 | `runId` |
| `list_test_runs` | 按时间倒序列出运行中与历史压测任务（含本地与远程） | `limit` |
| `stop_test_run` | 优雅停止（默认）或强制终止（`force=true`）正在运行的本地或远程压测 | `runId`, `force` |

### 3. 性能结果分析与官方报告（3 个）

| 工具名 | 功能说明 | 常用参数 |
| --- | --- | --- |
| `analyze_jtl` | 解析 CSV 格式 `.jtl`，输出全局与分接口 KPI（`P50/P90/P95/P99`、TPS、错误率、吞吐带宽）、Top 错误原因，以及自动瓶颈诊断（高错误率、高 P95、长尾延迟倾斜、建连开销过高、中后期性能劣化） | `jtlPath`, `p95ThresholdMs`, `errorRateThresholdPercent` |
| `compare_runs` | 对比基线（baseline）与候选（candidate）两次 JTL，自动标记 P95 劣化（>+15%）、TPS 下降（<-10%）或错误率上升（>+0.5%）回归项 | `baselineJtlPath`, `candidateJtlPath` |
| `generate_html_report` | 调用 Apache JMeter 原生 `ReportGenerator` 生成交互式 HTML Dashboard 报告（输出 `index.html` 与 `statistics.json`） | `jtlPath`, `outputDir` |

### 4. 远程压测节点 HTTP API（`--mode=worker-server`）

部署在云端或 Docker 时内置以下 REST 接口（`/api/v1/*` 均受 Bearer Token 保护）：

- `GET /healthz`：健康检查与节点限额信息
- `POST /api/v1/runs`：接收 Base64 `.jmx` 与运行参数，经服务端护栏校验后拉起隔离压测子进程
- `GET /api/v1/runs`：查看节点任务列表
- `GET /api/v1/runs/{runId}`：查询实时/最终执行指标
- `POST /api/v1/runs/{runId}/stop?force=true|false`：优雅/强制停止任务
- `GET /api/v1/runs/{runId}/jtl`：下载 `results.jtl`

---

## 三、使用方式

### 1. 构建与打包（需 JDK 17+）

```bash
cd E:\opc\jmeter-mcp-server

# 运行单元测试与端到端集成测试（覆盖本地编排、冒烟、本地/远程异步压测、JTL 分析、HTML 报告、MCP stdio 协议）
./gradlew test

# 打包可执行分发目录：build/install/jmeter-mcp-server/
./gradlew installDist
```

Windows 下可使用 `.\gradlew.bat test installDist`。

### 2. 方式一：本地模式接入 MCP 客户端（推荐，默认本地发流量）

打包完成后，将以下配置添加到 Claude Desktop / Cursor / Windsurf 等 MCP 客户端配置文件中：

- **默认使用内置 JMeter 5.6.3（免安装、零配置）**：`JMETER_MCP_ENGINE=embedded`（可省略）
- **切换使用本机已安装的 JMeter（加载你本机 `lib/ext` 第三方插件，如 Dubbo/gRPC/自定义线程组）**：设置 `JMETER_MCP_ENGINE=external`（或 `JMETER_MCP_USE_LOCAL_JMETER=true`）并指定 `JMETER_HOME` 或 `JMETER_BIN`（若 `jmeter` 已在系统 `PATH` 中也可自动发现）。

```json
{
  "mcpServers": {
    "jmeter": {
      "command": "E:/opc/jmeter-mcp-server/build/install/jmeter-mcp-server/bin/jmeter-mcp-server.bat",
      "env": {
        "JMETER_MCP_WORKSPACE": "E:/my-perf-tests",
        "JMETER_MCP_EXECUTION_MODE": "local",
        "JMETER_MCP_ENGINE": "embedded",
        "JMETER_HOME": "D:/apache-jmeter-5.6.3",
        "JMETER_MCP_ALLOWED_HOSTS": "localhost,127.0.0.1,*.staging.internal",
        "JMETER_MCP_MAX_THREADS": "200",
        "JMETER_MCP_MAX_DURATION_SEC": "600",
        "JMETER_MCP_MAX_CONCURRENT_RUNS": "3",
        "JMETER_MCP_ALLOW_SCRIPTING": "false"
      }
    }
  }
}
```

> - 当 `JMETER_MCP_ENGINE=embedded` 时，即使配置了 `JMETER_HOME` 也不会干扰内置 5.6.3 引擎；仅当你将 `JMETER_MCP_ENGINE` 设为 `external`（或在调用 `start_test_run` 时临时传 `engineMode: "external"`）时，才会调用你本机安装的 `JMETER_BIN` / `JMETER_HOME/bin/jmeter[.bat]`。
> - 对于包含第三方插件的 `.jmx` 文件，`inspect_jmx` 与 `external` 模式下的安全校验均内置了 XML 兜底解析，不会因为内置引擎缺少第三方插件类而报错。
> - Linux / macOS 将 `command` 替换为 `.../bin/jmeter-mcp-server` 即可。

### 3. 方式二：客户端免装 JDK，直接用 Docker 跑本地 MCP

```bash
docker build -t jmeter-mcp-server:latest .
```

客户端 MCP 配置：

```json
{
  "mcpServers": {
    "jmeter": {
      "command": "docker",
      "args": [
        "run", "-i", "--rm",
        "-v", "E:/my-perf-tests:/workspace",
        "-e", "JMETER_MCP_EXECUTION_MODE=local",
        "jmeter-mcp-server:latest"
      ]
    }
  }
}
```

### 4. 方式三：配合云端 Docker 远程压测节点（按需切换远程发流）

**第一步：在云服务器上启动远程压测节点**

```bash
export JMETER_MCP_API_KEY="请替换为强随机密钥"
export JMETER_MCP_ALLOWED_HOSTS="staging.example.com,*.test.internal"
docker compose up -d
```

建议在 `8090` 端口前放置 Nginx / Caddy / Traefik / Cloudflare Tunnel 提供 HTTPS。

**第二步：在本地 MCP 客户端环境变量中补充远程节点配置**

```json
"env": {
  "JMETER_MCP_WORKSPACE": "E:/my-perf-tests",
  "JMETER_MCP_EXECUTION_MODE": "local",
  "JMETER_MCP_REMOTE_WORKER_URL": "https://worker.your-domain.com",
  "JMETER_MCP_REMOTE_WORKER_TOKEN": "请替换为强随机密钥"
}
```

**第三步：与 AI 协作的典型对话流程**

1. **生成/导入脚本**：*“帮我把这条 curl 导入成 `plans/order.jmx`，并追加一个查询订单接口，用登录返回的 `$.data.token` 做鉴权。”*
2. **冒烟验证**：*“先用 `dry_run_jmx` 单线程验证一下 `plans/order.jmx` 是否通畅。”*
3. **启动压测**：
   - 本地发流：*“把并发改成 20 线程跑 60 秒，本地启动压测并帮我盯进度。”*
   - 远程发流：*“这次改用远程节点（`executionTarget="remote"`）跑 100 并发 120 秒。”*
4. **分析与报告**：*“压测结束后分析 JTL 瓶颈，和上次结果做回归对比，并生成官方 HTML 报告。”*

---

## 四、环境变量一览

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `JMETER_MCP_MODE` | `mcp` | 启动模式：`mcp`（本地 stdio MCP）或 `worker-server`（远程 HTTP 压测节点），也可用 `--mode=...` 传参 |
| `JMETER_MCP_EXECUTION_MODE` | `local` | `start_test_run` 默认发流位置：`local`（本机）或 `remote`（远程节点） |
| `JMETER_MCP_ENGINE` | `embedded` | 默认压测引擎：`embedded`（内置 JMeter 5.6.3，免安装）或 `external`（使用本机已安装 JMeter CLI，支持第三方插件） |
| `JMETER_MCP_USE_LOCAL_JMETER` | `false` | 布尔快捷开关：设为 `true` 等价于 `JMETER_MCP_ENGINE=external` |
| `JMETER_BIN` | *(自动查找)* | `external` 模式下指定本机 `jmeter.bat` / `jmeter` 完整路径（优先级高于 `JMETER_HOME`） |
| `JMETER_HOME` | *(自动查找)* | `external` 模式下指定本机 JMeter 安装根目录（自动查找 `bin/jmeter[.bat]`；`embedded` 模式下不受此变量影响） |
| `JMETER_MCP_JMETER_HOME` | *(自动解压)* | 可选：仅用于覆盖 `embedded` 内置引擎的配置目录 |
| `JMETER_MCP_REMOTE_WORKER_URL` | *(空)* | 远程 `worker-server` 地址（使用 `remote` 模式时必填） |
| `JMETER_MCP_REMOTE_WORKER_TOKEN` | *(空)* | 调用远程 `worker-server` 时携带的 Bearer Token |
| `JMETER_MCP_API_KEY` | *(空)* | `worker-server` 服务端鉴权密钥（监听非回环地址时强制要求设置） |
| `JMETER_MCP_ALLOW_UNAUTHENTICATED_WORKER` | `false` | 仅限受信任私网测试时跳过非回环密钥检查（公网严禁设为 `true`） |
| `JMETER_MCP_WORKER_HOST` | `0.0.0.0` | `worker-server` 监听地址，也可用 `--host=...` 传参 |
| `JMETER_MCP_WORKER_PORT` | `8090` | `worker-server` 监听端口，也可用 `--port=...` 传参 |
| `JMETER_MCP_WORKSPACE` | 当前工作目录 | 文件读写沙箱根目录（所有 `.jmx`/`.jtl`/报告路径默认限制在此目录内） |
| `JMETER_MCP_ALLOW_ANY_PATH` | `false` | 是否允许读写 `JMETER_MCP_WORKSPACE` 之外的路径 |
| `JMETER_MCP_RUNS_DIR` | `<workspace>/.jmeter-mcp-runs` | 存放各次运行的 `results.jtl`、`status.json`、`worker.log` 的目录 |
| `JMETER_MCP_ALLOWED_HOSTS` | *(空=不限白名单)* | 允许压测的目标域名白名单，逗号分隔，支持通配符（如 `localhost,*.staging.internal`） |
| `JMETER_MCP_BLOCKED_HOSTS` | *(空)* | 禁止压测的目标域名黑名单，逗号分隔（优先级高于白名单） |
| `JMETER_MCP_MAX_THREADS` | `200` | 单次压测允许的最大并发线程数 |
| `JMETER_MCP_MAX_DURATION_SEC` | `600` | 单次定时压测允许的最大持续时长（秒） |
| `JMETER_MCP_MAX_CONCURRENT_RUNS` | `3` | 同时运行的异步压测子进程数量上限 |
| `JMETER_MCP_ALLOW_SCRIPTING` | `false` | 是否允许执行 JSR223 / BeanShell / OS Process 类元件 |

---

## 五、注意事项（必读）

### 1. 安全边界与防滥用
- **授权压测原则**：仅可对你有合法授权的测试/预发环境发起压测，切勿将 AI Agent 直接指向生产环境或第三方未授权站点；**强烈建议始终配置 `JMETER_MCP_ALLOWED_HOSTS` 白名单**。
- **脚本执行风险（源自 Apache JMeter 威胁模型）**：JMeter 的 `JSR223Sampler`、`BeanShellSampler`、`SystemSampler`（OS Process）可直接在宿主机执行任意代码。本服务默认将其禁用（`JMETER_MCP_ALLOW_SCRIPTING=false`），仅在完全信任 `.jmx` 来源且确有需求时才可开启。
- **不要加载不可信来源的 `.jmx`**：JMeter `SaveService` 底层采用 XStream 反序列化，请避免直接对外部不明 `.jmx` 调用 `inspect_jmx` 或执行。
- **公网远程节点防护**：若将 `worker-server` 部署在公网，务必：
  1. 配置强随机 `JMETER_MCP_API_KEY`；
  2. 前置反向代理启用 HTTPS，避免 Bearer Token 明文传输；
  3. 配置 `JMETER_MCP_ALLOWED_HOSTS` 并将 `169.254.169.254`（云元数据地址）及敏感内网段加入黑名单，防止 SSRF；
  4. 保持 `JMETER_MCP_ALLOW_SCRIPTING=false` 并通过 Docker 限制容器 CPU/内存/PID 上限。

### 2. 网络与运行环境
- **发流位置与网络可达性**：
  - `executionTarget="local"` 时，流量从本机发出，可压测 `localhost` 与本地 VPN/内网服务；若通过 Docker 运行本地 MCP 且需压测宿主机 `localhost`，请使用 `host.docker.internal`（或在 Linux 下使用 `--network=host`）。
  - `executionTarget="remote"` 时，流量从远程服务器发出，无法直接访问客户端本机的 `localhost`，目标服务必须对远程节点网络可达。
- **先冒烟再上量**：推荐先调用 `dry_run_jmx` 确认鉴权、变量提取与断言无误，再调用 `start_test_run` 施压，避免无效高并发浪费资源或产生大量错误日志。
- **内存与高并发调优**：
  - 每次 `start_test_run` 默认给子 JVM 分配 `maxHeapMb=512`（范围 `128~4096` MB）。若需 200+ 高并发或大响应体压测，请适当调大 `maxHeapMb` 并留意宿主机/容器内存余量。
  - 若需超过单机能力的大规模压测，建议降低 `JMETER_MCP_MAX_CONCURRENT_RUNS` 或将任务路由至高配远程节点。

### 3. 文件与格式说明
- **工作区沙箱限制**：默认所有传入的文件路径必须位于 `JMETER_MCP_WORKSPACE`（或 `JMETER_MCP_RUNS_DIR`）内，越界路径会被 `SecurityException` 拒绝。
- **JTL 格式要求**：`analyze_jtl`、`compare_runs`、`generate_html_report` 均针对标准 **CSV 格式** `.jtl`（本服务内置执行器默认即输出标准带表头 CSV）；若导入外部历史 `.jtl`，请确保其为 CSV 格式而非 XML 格式。
- **HTML 报告目录覆写**：`generate_html_report` 每次生成前会清空目标 `outputDir`（JMeter `ReportGenerator` 强制要求空目录），请勿将包含重要数据的目录直接设为 `outputDir`。
- **内置 JMeter 配置缓存**：首次启动会在用户目录下创建 `~/.jmeter-mcp-server/jmeter-home-5.6.3/` 缓存配置文件；如需重置，直接删除该目录后重启服务即可自动重新释放。
