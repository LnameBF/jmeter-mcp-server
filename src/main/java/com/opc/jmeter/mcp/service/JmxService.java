package com.opc.jmeter.mcp.service;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import org.apache.jmeter.assertions.AssertionResult;
import org.apache.jmeter.assertions.DurationAssertion;
import org.apache.jmeter.assertions.ResponseAssertion;
import org.apache.jmeter.assertions.gui.AssertionGui;
import org.apache.jmeter.assertions.gui.DurationAssertionGui;
import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.config.gui.ArgumentsPanel;
import org.apache.jmeter.control.LoopController;
import org.apache.jmeter.control.gui.LoopControlPanel;
import org.apache.jmeter.control.gui.TestPlanGui;
import org.apache.jmeter.dsl.DslPrinterTraverser;
import org.apache.jmeter.engine.StandardJMeterEngine;
import org.apache.jmeter.engine.util.NoThreadClone;
import org.apache.jmeter.extractor.json.jsonpath.JSONPostProcessor;
import org.apache.jmeter.extractor.json.jsonpath.gui.JSONPostProcessorGui;
import org.apache.jmeter.protocol.http.control.CookieManager;
import org.apache.jmeter.protocol.http.control.Header;
import org.apache.jmeter.protocol.http.control.HeaderManager;
import org.apache.jmeter.protocol.http.control.gui.HttpTestSampleGui;
import org.apache.jmeter.protocol.http.curl.BasicCurlParser;
import org.apache.jmeter.protocol.http.gui.CookiePanel;
import org.apache.jmeter.protocol.http.gui.HeaderPanel;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerProxy;
import org.apache.jmeter.samplers.SampleEvent;
import org.apache.jmeter.samplers.SampleListener;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.testelement.AbstractTestElement;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.testelement.TestPlan;
import org.apache.jmeter.testelement.TestStateListener;
import org.apache.jmeter.testelement.property.JMeterProperty;
import org.apache.jmeter.threads.AbstractThreadGroup;
import org.apache.jmeter.threads.ThreadGroup;
import org.apache.jmeter.threads.gui.ThreadGroupGui;
import org.apache.jmeter.timers.ConstantTimer;
import org.apache.jorphan.collections.HashTree;
import org.apache.jorphan.collections.ListedHashTree;

import com.opc.jmeter.mcp.config.SafetyConfig;
import com.opc.jmeter.mcp.runtime.JMeterBootstrap;

/**
 * Native JMeter Test Plan (.jmx) inspection, authoring, mutation, and smoke dry-run service.
 *
 * <p>Operates directly on JMeter's {@link HashTree} and {@link SaveService} APIs rather than
 * fragile raw XML string manipulation, ensuring generated plans are 100% compatible with
 * both JMeter CLI and Desktop GUI.
 */
public final class JmxService {

    private static final Object DRY_RUN_LOCK = new Object();

    private final SafetyConfig safetyConfig;

    public JmxService(SafetyConfig safetyConfig) {
        this.safetyConfig = safetyConfig;
    }

    public record HttpRequestSpec(
            String name,
            String method,
            String url,
            Map<String, String> headers,
            String body,
            String contentType,
            Integer connectTimeoutMs,
            Integer responseTimeoutMs,
            Integer expectedStatusCode,
            String jsonExtractVar,
            String jsonExtractPath) {
    }

    public Map<String, Object> inspectJmx(String jmxPath, boolean includeDsl) throws IOException {
        ensureJMeter();
        Path file = safetyConfig.resolvePath(jmxPath);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("JMX file not found: " + file);
        }
        List<String> safetyWarnings = new ArrayList<>();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", file.toString());
        result.put("sizeBytes", Files.size(file));

        try {
            HashTree tree = SaveService.loadTree(file.toFile());
            List<Map<String, Object>> nodes = serializeTree(tree, "", safetyWarnings);
            result.put("parser", "native_jmeter");
            result.put("elements", nodes);
            result.put("safetyWarnings", safetyWarnings);

            if (includeDsl) {
                DslPrinterTraverser dslPrinter = new DslPrinterTraverser(DslPrinterTraverser.DetailLevel.NON_DEFAULT);
                tree.traverse(dslPrinter);
                result.put("dsl", dslPrinter.toString());
            }
            return result;
        } catch (Exception nativeErr) {
            // Fall back to safe XML inspection for JMX files containing third-party plugin classes
            List<Map<String, Object>> nodes = inspectJmxXmlFallback(file, safetyWarnings);
            result.put("parser", "xml_fallback_third_party_plugins");
            result.put("nativeParseWarning", nativeErr.getClass().getSimpleName() + ": " + nativeErr.getMessage());
            result.put("elements", nodes);
            result.put("safetyWarnings", safetyWarnings);
            return result;
        }
    }

    public Map<String, Object> createHttpPlan(
            String outputPath,
            String planName,
            String threadGroupName,
            int threads,
            int rampUpSeconds,
            int loops,
            int durationSeconds,
            Map<String, String> variables,
            Map<String, String> defaultHeaders,
            boolean enableCookies,
            List<HttpRequestSpec> requests) throws IOException {
        ensureJMeter();
        safetyConfig.validateLoadLimits(threads, durationSeconds);
        if (requests == null || requests.isEmpty()) {
            throw new IllegalArgumentException("At least one HTTP request is required");
        }
        Path outFile = safetyConfig.resolvePath(outputPath);

        TestPlan testPlan = buildTestPlan(
                planName != null && !planName.isBlank() ? planName : "AI Generated Test Plan",
                variables);
        ThreadGroup threadGroup = buildThreadGroup(
                threadGroupName != null && !threadGroupName.isBlank() ? threadGroupName : "Thread Group",
                threads,
                rampUpSeconds,
                loops,
                durationSeconds);

        ListedHashTree rootTree = new ListedHashTree();
        HashTree planTree = rootTree.add(testPlan);
        HashTree tgTree = planTree.add(threadGroup);

        if (enableCookies) {
            tgTree.add(buildCookieManager());
        }
        if (defaultHeaders != null && !defaultHeaders.isEmpty()) {
            tgTree.add(buildHeaderManager("Default HTTP Headers", defaultHeaders));
        }

        for (int i = 0; i < requests.size(); i++) {
            HttpRequestSpec spec = requests.get(i);
            attachHttpRequest(tgTree, spec, "HTTP Request " + (i + 1));
        }

        saveTreeToFile(rootTree, outFile);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("savedPath", outFile.toString());
        res.put("planName", testPlan.getName());
        res.put("threads", threads);
        res.put("rampUpSeconds", rampUpSeconds);
        res.put("loops", loops);
        res.put("durationSeconds", durationSeconds);
        res.put("requestCount", requests.size());
        return res;
    }

    public Map<String, Object> importCurlToJmx(
            String curlCommand,
            String outputPath,
            String planName,
            int threads,
            int rampUpSeconds,
            int loops,
            int durationSeconds,
            Integer expectedStatusCode) throws IOException {
        ensureJMeter();
        if (curlCommand == null || curlCommand.isBlank()) {
            throw new IllegalArgumentException("curlCommand must not be blank");
        }
        BasicCurlParser parser = new BasicCurlParser();
        BasicCurlParser.Request parsed = parser.parse(curlCommand);
        if (parsed.getUrl() == null || parsed.getUrl().isBlank()) {
            throw new IllegalArgumentException("Failed to parse target URL from cURL command");
        }

        Map<String, String> headers = new LinkedHashMap<>();
        if (parsed.getHeaders() != null) {
            for (Map.Entry<String, String> entry : parsed.getHeaders()) {
                headers.put(entry.getKey(), entry.getValue());
            }
        }
        String method = parsed.getMethod() != null && !parsed.getMethod().isBlank()
                ? parsed.getMethod().toUpperCase()
                : (parsed.getPostData() != null && !parsed.getPostData().isEmpty() ? "POST" : "GET");

        HttpRequestSpec req = new HttpRequestSpec(
                "cURL " + method + " Request",
                method,
                parsed.getUrl(),
                headers,
                parsed.getPostData(),
                null,
                null,
                null,
                expectedStatusCode,
                null,
                null);

        Map<String, Object> result = createHttpPlan(
                outputPath,
                planName != null && !planName.isBlank() ? planName : "Imported cURL Test Plan",
                "cURL Thread Group",
                threads,
                rampUpSeconds,
                loops,
                durationSeconds,
                null,
                null,
                true,
                List.of(req));
        result.put("parsedMethod", method);
        result.put("parsedUrl", parsed.getUrl());
        result.put("parsedHeaderCount", headers.size());
        return result;
    }

    public Map<String, Object> addHttpRequest(
            String jmxPath,
            String outputPath,
            String targetThreadGroupName,
            HttpRequestSpec spec) throws IOException {
        ensureJMeter();
        Path inFile = safetyConfig.resolvePath(jmxPath);
        Path outFile = outputPath != null && !outputPath.isBlank()
                ? safetyConfig.resolvePath(outputPath)
                : inFile;
        HashTree tree = SaveService.loadTree(inFile.toFile());

        HashTree targetSubtree = findThreadGroupSubtree(tree, targetThreadGroupName);
        if (targetSubtree == null) {
            throw new IllegalArgumentException(
                    "ThreadGroup not found" + (targetThreadGroupName != null ? ": " + targetThreadGroupName : ""));
        }

        HTTPSamplerProxy sampler = attachHttpRequest(targetSubtree, spec, "HTTP Request");
        saveTreeToFile(tree, outFile);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("savedPath", outFile.toString());
        res.put("addedSampler", sampler.getName());
        res.put("method", sampler.getMethod());
        res.put("domain", sampler.getDomain());
        res.put("path", sampler.getPath());
        return res;
    }

    public Map<String, Object> addAssertion(
            String jmxPath,
            String outputPath,
            String targetElementName,
            String assertionType,
            String expectedValue,
            Integer maxDurationMs) throws IOException {
        ensureJMeter();
        Path inFile = safetyConfig.resolvePath(jmxPath);
        Path outFile = outputPath != null && !outputPath.isBlank()
                ? safetyConfig.resolvePath(outputPath)
                : inFile;
        HashTree tree = SaveService.loadTree(inFile.toFile());

        HashTree targetSubtree = targetElementName != null && !targetElementName.isBlank()
                ? findElementSubtreeByName(tree, targetElementName)
                : findThreadGroupSubtree(tree, null);
        if (targetSubtree == null) {
            throw new IllegalArgumentException("Target element not found: " + targetElementName);
        }

        TestElement assertion;
        String type = assertionType != null ? assertionType.trim().toLowerCase() : "status_code";
        switch (type) {
            case "status_code" -> {
                if (expectedValue == null || expectedValue.isBlank()) {
                    throw new IllegalArgumentException("expectedValue (e.g. '200') is required for status_code assertion");
                }
                assertion = buildResponseCodeAssertion(expectedValue.trim());
            }
            case "body_contains" -> {
                if (expectedValue == null || expectedValue.isBlank()) {
                    throw new IllegalArgumentException("expectedValue is required for body_contains assertion");
                }
                assertion = buildBodyContainsAssertion(expectedValue, false);
            }
            case "body_regex" -> {
                if (expectedValue == null || expectedValue.isBlank()) {
                    throw new IllegalArgumentException("expectedValue is required for body_regex assertion");
                }
                assertion = buildBodyContainsAssertion(expectedValue, true);
            }
            case "duration_ms" -> {
                if (maxDurationMs == null || maxDurationMs <= 0) {
                    throw new IllegalArgumentException("maxDurationMs > 0 is required for duration_ms assertion");
                }
                DurationAssertion da = new DurationAssertion();
                da.setName("Assert Duration <= " + maxDurationMs + "ms");
                da.setProperty(TestElement.GUI_CLASS, DurationAssertionGui.class.getName());
                da.setProperty(TestElement.TEST_CLASS, DurationAssertion.class.getName());
                da.setEnabled(true);
                da.setAllowedDuration(maxDurationMs);
                assertion = da;
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported assertionType: " + assertionType + " (use status_code, body_contains, body_regex, duration_ms)");
        }

        targetSubtree.add(assertion);
        saveTreeToFile(tree, outFile);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("savedPath", outFile.toString());
        res.put("assertionName", assertion.getName());
        res.put("assertionType", type);
        res.put("targetElement", targetElementName != null ? targetElementName : "<first ThreadGroup>");
        return res;
    }

    public Map<String, Object> updateJmxParams(
            String jmxPath,
            String outputPath,
            String targetThreadGroupName,
            Integer threads,
            Integer rampUpSeconds,
            Integer loops,
            Integer durationSeconds,
            String targetSamplerName,
            String protocol,
            String domain,
            Integer port,
            String path,
            String method,
            String body,
            Map<String, String> variables) throws IOException {
        ensureJMeter();
        Path inFile = safetyConfig.resolvePath(jmxPath);
        Path outFile = outputPath != null && !outputPath.isBlank()
                ? safetyConfig.resolvePath(outputPath)
                : inFile;
        HashTree tree = SaveService.loadTree(inFile.toFile());

        if (domain != null && !domain.isBlank()) {
            safetyConfig.validateTargetHost(domain);
        }

        List<String> changes = new ArrayList<>();
        updateTreeRecursive(tree, targetThreadGroupName, threads, rampUpSeconds, loops, durationSeconds,
                targetSamplerName, protocol, domain, port, path, method, body, variables, changes);

        validateTreeSafety(tree, true);
        saveTreeToFile(tree, outFile);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("savedPath", outFile.toString());
        res.put("changeCount", changes.size());
        res.put("changes", changes);
        return res;
    }

    /**
     * Runs an in-memory 1-thread, 1-loop smoke test without modifying the JMX file on disk.
     * Captures per-sample status codes, latencies, assertion failures, and truncated response bodies.
     */
    public Map<String, Object> dryRunJmx(String jmxPath, int timeoutSeconds, int maxSamples) throws IOException {
        ensureJMeter();
        Path file = safetyConfig.resolvePath(jmxPath);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("JMX file not found: " + file);
        }
        int boundedTimeout = Math.max(5, Math.min(timeoutSeconds > 0 ? timeoutSeconds : 30, 120));
        int boundedMaxSamples = Math.max(1, Math.min(maxSamples > 0 ? maxSamples : 50, 200));

        HashTree tree = SaveService.loadTree(file.toFile());
        validateTreeSafety(tree, false);
        overrideForSingleSmokeRun(tree);

        List<Map<String, Object>> samples = new CopyOnWriteArrayList<>();
        CountDownLatch doneLatch = new CountDownLatch(1);
        DryRunCollector collector = new DryRunCollector(samples, boundedMaxSamples, doneLatch);

        // Attach collector directly under root TestPlan
        for (Object rootKey : tree.list()) {
            HashTree sub = tree.getTree(rootKey);
            if (sub != null) {
                sub.add(collector);
            }
        }

        boolean timedOut = false;
        long startNs = System.nanoTime();
        synchronized (DRY_RUN_LOCK) {
            StandardJMeterEngine engine = new StandardJMeterEngine();
            engine.configure(tree);
            try {
                engine.runTest();
                if (!doneLatch.await(boundedTimeout, TimeUnit.SECONDS)) {
                    timedOut = true;
                    engine.stopTest(true);
                }
                try {
                    engine.awaitTermination(Duration.ofSeconds(5));
                } catch (Exception ignored) {
                    // Best-effort cleanup
                }
            } catch (Exception e) {
                throw new IOException("Dry-run execution failed: " + e.getMessage(), e);
            }
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

        long passed = samples.stream().filter(s -> Boolean.TRUE.equals(s.get("success"))).count();
        long failed = samples.size() - passed;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jmxPath", file.toString());
        result.put("mode", "dry_run_1_thread_1_loop");
        result.put("timedOut", timedOut);
        result.put("durationMs", elapsedMs);
        result.put("totalSamples", samples.size());
        result.put("passedSamples", passed);
        result.put("failedSamples", failed);
        result.put("allPassed", !timedOut && failed == 0 && !samples.isEmpty());
        result.put("samples", samples);
        return result;
    }

    /**
     * Validates that a JMX file satisfies all {@link SafetyConfig} rules (hosts, thread limits,
     * duration limits, scripting policy).
     */
    public void validateJmxFileSafety(Path jmxFile, boolean enforceLoadLimits) throws IOException {
        validateJmxFileSafety(jmxFile, enforceLoadLimits, false);
    }

    /**
     * Validates JMX safety rules, optionally falling back to safe XML inspection when running
     * with an external JMeter binary that has third-party plugins not present on the embedded classpath.
     */
    public void validateJmxFileSafety(
            Path jmxFile,
            boolean enforceLoadLimits,
            boolean allowThirdPartyPluginXmlFallback) throws IOException {
        ensureJMeter();
        try {
            HashTree tree = SaveService.loadTree(jmxFile.toFile());
            validateTreeSafety(tree, enforceLoadLimits);
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            if (!allowThirdPartyPluginXmlFallback) {
                throw e instanceof IOException io ? io : new IOException("Failed to load JMX: " + e.getMessage(), e);
            }
            validateJmxXmlFallbackSafety(jmxFile, enforceLoadLimits);
        }
    }

    private void validateTreeSafety(HashTree tree, boolean enforceLoadLimits) {
        if (tree == null) {
            return;
        }
        for (Object key : tree.list()) {
            if (key instanceof TestElement te) {
                if (!te.isEnabled()) {
                    continue;
                }
                safetyConfig.validateElementClassAllowed(te.getClass().getName());
                if (te instanceof HTTPSamplerProxy http) {
                    safetyConfig.validateTargetHost(http.getDomain());
                }
                if (enforceLoadLimits && te instanceof ThreadGroup tg) {
                    int threads = tg.getNumThreads();
                    int duration = tg.getScheduler() ? (int) tg.getDuration() : 0;
                    safetyConfig.validateLoadLimits(Math.max(1, threads), Math.max(0, duration));
                }
            }
            validateTreeSafety(tree.getTree(key), enforceLoadLimits);
        }
    }

    private void overrideForSingleSmokeRun(HashTree tree) {
        if (tree == null) {
            return;
        }
        for (Object key : tree.list()) {
            if (key instanceof ThreadGroup tg) {
                tg.setNumThreads(1);
                tg.setRampUp(0);
                tg.setScheduler(false);
                tg.setDuration(0);
                tg.setDelay(0);
                if (tg.getSamplerController() instanceof LoopController lc) {
                    lc.setLoops(1);
                    lc.setContinueForever(false);
                }
            }
            overrideForSingleSmokeRun(tree.getTree(key));
        }
    }

    private void updateTreeRecursive(
            HashTree tree,
            String targetThreadGroupName,
            Integer threads,
            Integer rampUpSeconds,
            Integer loops,
            Integer durationSeconds,
            String targetSamplerName,
            String protocol,
            String domain,
            Integer port,
            String path,
            String method,
            String body,
            Map<String, String> variables,
            List<String> changes) {
        if (tree == null) {
            return;
        }
        for (Object key : tree.list()) {
            if (key instanceof TestPlan tp && variables != null && !variables.isEmpty()) {
                Arguments args = tp.getArguments();
                if (args == null) {
                    args = new Arguments();
                    args.setProperty(TestElement.GUI_CLASS, ArgumentsPanel.class.getName());
                    args.setProperty(TestElement.TEST_CLASS, Arguments.class.getName());
                }
                Map<String, String> merged = new LinkedHashMap<>(args.getArgumentsAsMap());
                merged.putAll(variables);
                args.clear();
                merged.forEach(args::addArgument);
                tp.setUserDefinedVariables(args);
                changes.add("Updated TestPlan user variables: " + variables.keySet());
            }
            if (key instanceof ThreadGroup tg) {
                boolean match = targetThreadGroupName == null || targetThreadGroupName.isBlank()
                        || targetThreadGroupName.equals(tg.getName());
                if (match) {
                    if (threads != null) {
                        tg.setNumThreads(threads);
                        changes.add("ThreadGroup[" + tg.getName() + "].threads=" + threads);
                    }
                    if (rampUpSeconds != null) {
                        tg.setRampUp(rampUpSeconds);
                        changes.add("ThreadGroup[" + tg.getName() + "].rampUpSeconds=" + rampUpSeconds);
                    }
                    if (durationSeconds != null) {
                        if (durationSeconds > 0) {
                            tg.setScheduler(true);
                            tg.setDuration(durationSeconds);
                            if (loops == null && tg.getSamplerController() instanceof LoopController lc) {
                                lc.setLoops(-1);
                            }
                        } else {
                            tg.setScheduler(false);
                            tg.setDuration(0);
                        }
                        changes.add("ThreadGroup[" + tg.getName() + "].durationSeconds=" + durationSeconds);
                    }
                    if (loops != null && tg.getSamplerController() instanceof LoopController lc) {
                        lc.setLoops(loops);
                        lc.setContinueForever(loops < 0);
                        changes.add("ThreadGroup[" + tg.getName() + "].loops=" + loops);
                    }
                }
            }
            if (key instanceof HTTPSamplerProxy http) {
                boolean match = targetSamplerName == null || targetSamplerName.isBlank()
                        || targetSamplerName.equals(http.getName());
                if (match) {
                    if (protocol != null && !protocol.isBlank()) {
                        http.setProtocol(protocol);
                        changes.add("HTTPSampler[" + http.getName() + "].protocol=" + protocol);
                    }
                    if (domain != null && !domain.isBlank()) {
                        http.setDomain(domain);
                        changes.add("HTTPSampler[" + http.getName() + "].domain=" + domain);
                    }
                    if (port != null) {
                        http.setPort(port);
                        changes.add("HTTPSampler[" + http.getName() + "].port=" + port);
                    }
                    if (path != null) {
                        http.setPath(path);
                        changes.add("HTTPSampler[" + http.getName() + "].path=" + path);
                    }
                    if (method != null && !method.isBlank()) {
                        http.setMethod(method.toUpperCase());
                        changes.add("HTTPSampler[" + http.getName() + "].method=" + method.toUpperCase());
                    }
                    if (body != null) {
                        http.getArguments().clear();
                        http.setPostBodyRaw(true);
                        http.addNonEncodedArgument("", body, "");
                        changes.add("HTTPSampler[" + http.getName() + "].body=(" + body.length() + " chars)");
                    }
                }
            }
            updateTreeRecursive(tree.getTree(key), targetThreadGroupName, threads, rampUpSeconds, loops,
                    durationSeconds, targetSamplerName, protocol, domain, port, path, method, body, variables, changes);
        }
    }

    private HTTPSamplerProxy attachHttpRequest(HashTree parentSubtree, HttpRequestSpec spec, String defaultName) {
        if (spec.url() == null || spec.url().isBlank()) {
            throw new IllegalArgumentException("HTTP request url must not be blank");
        }
        URI uri = URI.create(spec.url().trim());
        String scheme = uri.getScheme() != null ? uri.getScheme() : "http";
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URL must include a valid host: " + spec.url());
        }
        safetyConfig.validateTargetHost(host);

        HTTPSamplerProxy sampler = new HTTPSamplerProxy();
        sampler.setName(spec.name() != null && !spec.name().isBlank() ? spec.name() : defaultName);
        sampler.setProperty(TestElement.GUI_CLASS, HttpTestSampleGui.class.getName());
        sampler.setProperty(TestElement.TEST_CLASS, HTTPSamplerProxy.class.getName());
        sampler.setEnabled(true);
        sampler.setProtocol(scheme);
        sampler.setDomain(host);
        if (uri.getPort() > 0) {
            sampler.setPort(uri.getPort());
        }
        String rawPath = uri.getRawPath() != null && !uri.getRawPath().isEmpty() ? uri.getRawPath() : "/";
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            rawPath = rawPath + "?" + uri.getRawQuery();
        }
        sampler.setPath(rawPath);
        String method = spec.method() != null && !spec.method().isBlank() ? spec.method().toUpperCase() : "GET";
        sampler.setMethod(method);
        sampler.setFollowRedirects(true);
        sampler.setUseKeepAlive(true);
        sampler.setContentEncoding(StandardCharsets.UTF_8.name());

        if (spec.connectTimeoutMs() != null && spec.connectTimeoutMs() > 0) {
            sampler.setConnectTimeout(String.valueOf(spec.connectTimeoutMs()));
        }
        if (spec.responseTimeoutMs() != null && spec.responseTimeoutMs() > 0) {
            sampler.setResponseTimeout(String.valueOf(spec.responseTimeoutMs()));
        }
        if (spec.body() != null && !spec.body().isEmpty()) {
            sampler.setPostBodyRaw(true);
            sampler.addNonEncodedArgument("", spec.body(), "");
        }

        HashTree samplerSubtree = parentSubtree.add(sampler);

        Map<String, String> mergedHeaders = new LinkedHashMap<>();
        if (spec.headers() != null) {
            mergedHeaders.putAll(spec.headers());
        }
        if (spec.contentType() != null && !spec.contentType().isBlank()
                && mergedHeaders.keySet().stream().noneMatch(k -> k.equalsIgnoreCase("Content-Type"))) {
            mergedHeaders.put("Content-Type", spec.contentType());
        }
        if (!mergedHeaders.isEmpty()) {
            samplerSubtree.add(buildHeaderManager(sampler.getName() + " Headers", mergedHeaders));
        }

        if (spec.expectedStatusCode() != null && spec.expectedStatusCode() > 0) {
            samplerSubtree.add(buildResponseCodeAssertion(String.valueOf(spec.expectedStatusCode())));
        }

        if (spec.jsonExtractVar() != null && !spec.jsonExtractVar().isBlank()
                && spec.jsonExtractPath() != null && !spec.jsonExtractPath().isBlank()) {
            JSONPostProcessor extractor = new JSONPostProcessor();
            extractor.setName("Extract " + spec.jsonExtractVar());
            extractor.setProperty(TestElement.GUI_CLASS, JSONPostProcessorGui.class.getName());
            extractor.setProperty(TestElement.TEST_CLASS, JSONPostProcessor.class.getName());
            extractor.setEnabled(true);
            extractor.setRefNames(spec.jsonExtractVar().trim());
            extractor.setJsonPathExpressions(spec.jsonExtractPath().trim());
            extractor.setDefaultValues("NOT_FOUND");
            extractor.setMatchNumbers("1");
            samplerSubtree.add(extractor);
        }

        return sampler;
    }

    private TestPlan buildTestPlan(String name, Map<String, String> variables) {
        TestPlan testPlan = new TestPlan(name);
        testPlan.setProperty(TestElement.GUI_CLASS, TestPlanGui.class.getName());
        testPlan.setProperty(TestElement.TEST_CLASS, TestPlan.class.getName());
        testPlan.setEnabled(true);
        testPlan.setFunctionalMode(false);
        testPlan.setTearDownOnShutdown(true);
        testPlan.setSerialized(false);

        Arguments args = new Arguments();
        args.setName("User Defined Variables");
        args.setProperty(TestElement.GUI_CLASS, ArgumentsPanel.class.getName());
        args.setProperty(TestElement.TEST_CLASS, Arguments.class.getName());
        args.setEnabled(true);
        if (variables != null) {
            variables.forEach(args::addArgument);
        }
        testPlan.setUserDefinedVariables(args);
        return testPlan;
    }

    private ThreadGroup buildThreadGroup(String name, int threads, int rampUpSeconds, int loops, int durationSeconds) {
        LoopController loopController = new LoopController();
        loopController.setName("Loop Controller");
        loopController.setProperty(TestElement.GUI_CLASS, LoopControlPanel.class.getName());
        loopController.setProperty(TestElement.TEST_CLASS, LoopController.class.getName());
        loopController.setEnabled(true);
        int effectiveLoops = durationSeconds > 0 && loops <= 0 ? -1 : (loops == 0 ? 1 : loops);
        loopController.setLoops(effectiveLoops);
        loopController.setContinueForever(effectiveLoops < 0);
        loopController.initialize();

        ThreadGroup tg = new ThreadGroup();
        tg.setName(name);
        tg.setProperty(TestElement.GUI_CLASS, ThreadGroupGui.class.getName());
        tg.setProperty(TestElement.TEST_CLASS, ThreadGroup.class.getName());
        tg.setEnabled(true);
        tg.setNumThreads(threads);
        tg.setRampUp(Math.max(0, rampUpSeconds));
        tg.setSamplerController(loopController);
        if (durationSeconds > 0) {
            tg.setScheduler(true);
            tg.setDuration(durationSeconds);
            tg.setDelay(0);
        } else {
            tg.setScheduler(false);
        }
        return tg;
    }

    private HeaderManager buildHeaderManager(String name, Map<String, String> headers) {
        HeaderManager hm = new HeaderManager();
        hm.setName(name);
        hm.setProperty(TestElement.GUI_CLASS, HeaderPanel.class.getName());
        hm.setProperty(TestElement.TEST_CLASS, HeaderManager.class.getName());
        hm.setEnabled(true);
        headers.forEach((k, v) -> hm.add(new Header(k, v)));
        return hm;
    }

    private CookieManager buildCookieManager() {
        CookieManager cm = new CookieManager();
        cm.setName("HTTP Cookie Manager");
        cm.setProperty(TestElement.GUI_CLASS, CookiePanel.class.getName());
        cm.setProperty(TestElement.TEST_CLASS, CookieManager.class.getName());
        cm.setEnabled(true);
        cm.setClearEachIteration(true);
        return cm;
    }

    private ResponseAssertion buildResponseCodeAssertion(String expectedCode) {
        ResponseAssertion ra = new ResponseAssertion();
        ra.setName("Assert HTTP " + expectedCode);
        ra.setProperty(TestElement.GUI_CLASS, AssertionGui.class.getName());
        ra.setProperty(TestElement.TEST_CLASS, ResponseAssertion.class.getName());
        ra.setEnabled(true);
        ra.setTestFieldResponseCode();
        ra.setToEqualsType();
        ra.addTestString(expectedCode);
        return ra;
    }

    private ResponseAssertion buildBodyContainsAssertion(String pattern, boolean regex) {
        ResponseAssertion ra = new ResponseAssertion();
        ra.setName((regex ? "Assert Body Regex: " : "Assert Body Contains: ") + truncate(pattern, 40));
        ra.setProperty(TestElement.GUI_CLASS, AssertionGui.class.getName());
        ra.setProperty(TestElement.TEST_CLASS, ResponseAssertion.class.getName());
        ra.setEnabled(true);
        ra.setTestFieldResponseData();
        if (regex) {
            ra.setToContainsType();
        } else {
            ra.setToSubstringType();
        }
        ra.addTestString(pattern);
        return ra;
    }

    private HashTree findThreadGroupSubtree(HashTree tree, String name) {
        if (tree == null) {
            return null;
        }
        for (Object key : tree.list()) {
            if (key instanceof AbstractThreadGroup tg) {
                if (name == null || name.isBlank() || name.equals(tg.getName())) {
                    return tree.getTree(key);
                }
            }
            HashTree found = findThreadGroupSubtree(tree.getTree(key), name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private HashTree findElementSubtreeByName(HashTree tree, String name) {
        if (tree == null) {
            return null;
        }
        for (Object key : tree.list()) {
            if (key instanceof TestElement te && name.equals(te.getName())) {
                return tree.getTree(key);
            }
            HashTree found = findElementSubtreeByName(tree.getTree(key), name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private List<Map<String, Object>> serializeTree(HashTree tree, String prefix, List<String> warnings) {
        List<Map<String, Object>> list = new ArrayList<>();
        if (tree == null) {
            return list;
        }
        int idx = 0;
        for (Object key : tree.list()) {
            String nodeId = prefix.isEmpty() ? String.valueOf(idx) : prefix + "." + idx;
            idx++;
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("id", nodeId);
            if (key instanceof TestElement te) {
                node.put("name", te.getName());
                node.put("type", te.getClass().getSimpleName());
                node.put("className", te.getClass().getName());
                node.put("enabled", te.isEnabled());

                if (SafetyConfig.DANGEROUS_ELEMENT_CLASSES.contains(te.getClass().getName())) {
                    warnings.add("Scripting/OS element detected at [" + nodeId + "] " + te.getName()
                            + " (" + te.getClass().getSimpleName() + ")");
                }

                Map<String, Object> summary = summarizeElement(te);
                if (!summary.isEmpty()) {
                    node.put("summary", summary);
                }
            } else {
                node.put("type", key.getClass().getSimpleName());
                node.put("value", key.toString());
            }

            List<Map<String, Object>> children = serializeTree(tree.getTree(key), nodeId, warnings);
            if (!children.isEmpty()) {
                node.put("children", children);
            }
            list.add(node);
        }
        return list;
    }

    private Map<String, Object> summarizeElement(TestElement te) {
        Map<String, Object> s = new LinkedHashMap<>();
        if (te instanceof TestPlan tp) {
            Arguments args = tp.getArguments();
            if (args != null && args.getArgumentCount() > 0) {
                s.put("variables", args.getArgumentsAsMap());
            }
        } else if (te instanceof ThreadGroup tg) {
            s.put("threads", tg.getNumThreads());
            s.put("rampUpSeconds", tg.getRampUp());
            s.put("scheduler", tg.getScheduler());
            if (tg.getScheduler()) {
                s.put("durationSeconds", tg.getDuration());
            }
            if (tg.getSamplerController() instanceof LoopController lc) {
                s.put("loops", lc.getLoops());
            }
        } else if (te instanceof HTTPSamplerProxy http) {
            s.put("method", http.getMethod());
            s.put("protocol", http.getProtocol());
            s.put("domain", http.getDomain());
            if (http.getPort() > 0) {
                s.put("port", http.getPort());
            }
            s.put("path", http.getPath());
            if (http.getPostBodyRaw() && http.getArguments() != null && http.getArguments().getArgumentCount() > 0) {
                String body = http.getArguments().getArgument(0).getValue();
                s.put("bodyPreview", truncate(body, 200));
            }
        } else if (te instanceof HeaderManager hm) {
            Map<String, String> headers = new LinkedHashMap<>();
            for (int i = 0; i < hm.size(); i++) {
                Header h = hm.get(i);
                headers.put(h.getName(), h.getValue());
            }
            s.put("headers", headers);
        } else if (te instanceof ResponseAssertion ra) {
            List<String> patterns = new ArrayList<>();
            for (JMeterProperty prop : ra.getTestStrings()) {
                patterns.add(prop.getStringValue());
            }
            s.put("patterns", patterns);
        } else if (te instanceof DurationAssertion da) {
            s.put("allowedDurationMs", da.getPropertyAsString(DurationAssertion.DURATION_KEY));
        } else if (te instanceof JSONPostProcessor jp) {
            s.put("referenceNames", jp.getRefNames());
            s.put("jsonPathExpressions", jp.getJsonPathExpressions());
        } else if (te instanceof ConstantTimer ct) {
            s.put("delayMs", ct.getDelay());
        }
        return s;
    }

    private void saveTreeToFile(HashTree tree, Path outFile) throws IOException {
        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }
        try (OutputStream out = Files.newOutputStream(outFile)) {
            SaveService.saveTree(tree, out);
        }
    }

    private void ensureJMeter() {
        JMeterBootstrap.ensureInitialized(safetyConfig.getEmbeddedJmeterHome());
    }

    private Document parseJmxXmlSafe(Path jmxFile) throws IOException {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setExpandEntityReferences(false);
            DocumentBuilder builder = dbf.newDocumentBuilder();
            return builder.parse(jmxFile.toFile());
        } catch (Exception e) {
            throw new IOException("Failed to parse JMX XML: " + e.getMessage(), e);
        }
    }

    private List<Map<String, Object>> inspectJmxXmlFallback(Path jmxFile, List<String> warnings) throws IOException {
        Document doc = parseJmxXmlSafe(jmxFile);
        Element root = doc.getDocumentElement();
        List<Element> childElements = directChildElements(root);
        for (Element el : childElements) {
            if ("hashTree".equals(el.getTagName())) {
                return serializeXmlHashTree(el, "", warnings);
            }
        }
        return List.of();
    }

    private List<Map<String, Object>> serializeXmlHashTree(Element hashTree, String prefix, List<String> warnings) {
        List<Map<String, Object>> result = new ArrayList<>();
        List<Element> children = directChildElements(hashTree);
        int idx = 0;
        for (int i = 0; i < children.size(); i++) {
            Element el = children.get(i);
            if ("hashTree".equals(el.getTagName())) {
                continue;
            }
            String nodeId = prefix.isEmpty() ? String.valueOf(idx) : prefix + "." + idx;
            idx++;
            String testClass = el.getAttribute("testclass");
            String tag = el.getTagName();
            String type = !testClass.isBlank() ? testClass : tag;
            String testName = el.getAttribute("testname");
            boolean enabled = !"false".equalsIgnoreCase(el.getAttribute("enabled"));

            if (isDangerousXmlElement(tag, testClass)) {
                warnings.add("Scripting/OS element detected at [" + nodeId + "] " + testName + " (" + type + ")");
            }

            Map<String, Object> node = new LinkedHashMap<>();
            node.put("id", nodeId);
            node.put("name", testName);
            node.put("type", type);
            node.put("tagName", tag);
            node.put("enabled", enabled);

            Map<String, String> props = readDirectXmlProps(el);
            if (!props.isEmpty()) {
                node.put("summary", props);
            }

            if (i + 1 < children.size() && "hashTree".equals(children.get(i + 1).getTagName())) {
                List<Map<String, Object>> sub = serializeXmlHashTree(children.get(i + 1), nodeId, warnings);
                if (!sub.isEmpty()) {
                    node.put("children", sub);
                }
                i++;
            }
            result.add(node);
        }
        return result;
    }

    private void validateJmxXmlFallbackSafety(Path jmxFile, boolean enforceLoadLimits) throws IOException {
        Document doc = parseJmxXmlSafe(jmxFile);
        NodeList all = doc.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            if (!(all.item(i) instanceof Element el)) {
                continue;
            }
            if ("false".equalsIgnoreCase(el.getAttribute("enabled"))) {
                continue;
            }
            String tag = el.getTagName();
            String testClass = el.getAttribute("testclass");
            if (isDangerousXmlElement(tag, testClass)) {
                if (!safetyConfig.isAllowScripting()) {
                    throw new SecurityException(
                            "Scripting/OS element '" + (!testClass.isBlank() ? testClass : tag)
                                    + "' is blocked by default for safety. Set JMETER_MCP_ALLOW_SCRIPTING=true to allow.");
                }
            }
            Map<String, String> props = readDirectXmlProps(el);
            String domain = props.get("HTTPSampler.domain");
            if (domain != null && !domain.isBlank()) {
                safetyConfig.validateTargetHost(domain);
            }
            if (enforceLoadLimits && (tag.contains("ThreadGroup") || testClass.contains("ThreadGroup"))) {
                Integer threads = tryParseInt(props.get("ThreadGroup.num_threads"));
                Integer duration = "true".equalsIgnoreCase(props.get("ThreadGroup.scheduler"))
                        ? tryParseInt(props.get("ThreadGroup.duration"))
                        : 0;
                if (threads != null || (duration != null && duration > 0)) {
                    safetyConfig.validateLoadLimits(
                            threads != null ? Math.max(1, threads) : 1,
                            duration != null ? Math.max(0, duration) : 0);
                }
            }
        }
    }

    private static boolean isDangerousXmlElement(String tag, String testClass) {
        if (SafetyConfig.DANGEROUS_ELEMENT_CLASSES.contains(testClass)
                || SafetyConfig.DANGEROUS_ELEMENT_CLASSES.contains(tag)) {
            return true;
        }
        for (String cls : SafetyConfig.DANGEROUS_ELEMENT_CLASSES) {
            String simple = cls.substring(cls.lastIndexOf('.') + 1);
            if (simple.equals(tag) || simple.equals(testClass)) {
                return true;
            }
        }
        return false;
    }

    private static List<Element> directChildElements(Element parent) {
        List<Element> list = new ArrayList<>();
        NodeList nl = parent.getChildNodes();
        for (int i = 0; i < nl.getLength(); i++) {
            Node n = nl.item(i);
            if (n instanceof Element e) {
                list.add(e);
            }
        }
        return list;
    }

    private static Map<String, String> readDirectXmlProps(Element el) {
        Map<String, String> props = new LinkedHashMap<>();
        for (Element child : directChildElements(el)) {
            String t = child.getTagName();
            if ("stringProp".equals(t) || "intProp".equals(t) || "longProp".equals(t) || "boolProp".equals(t)) {
                String name = child.getAttribute("name");
                String val = child.getTextContent();
                if (name != null && !name.isBlank() && val != null && !val.isBlank()) {
                    props.put(name, truncate(val.trim(), 200));
                }
            }
        }
        return props;
    }

    private static Integer tryParseInt(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...(truncated)";
    }

    /**
     * In-memory collector for single-thread smoke dry-runs.
     */
    public static final class DryRunCollector extends AbstractTestElement
            implements SampleListener, TestStateListener, NoThreadClone {

        private final transient List<Map<String, Object>> samples;
        private final transient int maxSamples;
        private final transient CountDownLatch doneLatch;

        public DryRunCollector(List<Map<String, Object>> samples, int maxSamples, CountDownLatch doneLatch) {
            this.samples = samples;
            this.maxSamples = maxSamples;
            this.doneLatch = doneLatch;
            setName("MCP DryRun Collector");
            setEnabled(true);
        }

        @Override
        public void sampleOccurred(SampleEvent e) {
            if (samples.size() >= maxSamples) {
                return;
            }
            SampleResult r = e.getResult();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("label", r.getSampleLabel());
            item.put("success", r.isSuccessful());
            item.put("responseCode", r.getResponseCode());
            item.put("responseMessage", r.getResponseMessage());
            item.put("elapsedMs", r.getTime());
            item.put("latencyMs", r.getLatency());
            item.put("bytes", r.getBytesAsLong());
            item.put("url", r.getUrlAsString());

            List<String> failures = new ArrayList<>();
            AssertionResult[] assertionResults = r.getAssertionResults();
            if (assertionResults != null) {
                for (AssertionResult ar : assertionResults) {
                    if (ar.isFailure() || ar.isError()) {
                        failures.add(ar.getName() + ": " + ar.getFailureMessage());
                    }
                }
            }
            if (!failures.isEmpty()) {
                item.put("assertionFailures", failures);
            }
            String body = r.getResponseDataAsString();
            if (body != null && !body.isEmpty()) {
                item.put("responseBodyPreview", truncate(body, 500));
            }
            samples.add(item);
        }

        @Override
        public void sampleStarted(SampleEvent e) {
        }

        @Override
        public void sampleStopped(SampleEvent e) {
        }

        @Override
        public void testStarted() {
        }

        @Override
        public void testStarted(String host) {
        }

        @Override
        public void testEnded() {
            doneLatch.countDown();
        }

        @Override
        public void testEnded(String host) {
            doneLatch.countDown();
        }
    }
}
