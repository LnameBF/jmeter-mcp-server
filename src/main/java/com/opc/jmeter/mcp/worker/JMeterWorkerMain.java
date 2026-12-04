package com.opc.jmeter.mcp.worker;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.jmeter.engine.StandardJMeterEngine;
import org.apache.jmeter.engine.util.NoThreadClone;
import org.apache.jmeter.reporters.ResultCollector;
import org.apache.jmeter.reporters.Summariser;
import org.apache.jmeter.samplers.SampleEvent;
import org.apache.jmeter.samplers.SampleListener;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.samplers.SampleSaveConfiguration;
import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.testelement.AbstractTestElement;
import org.apache.jmeter.testelement.TestStateListener;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jorphan.collections.HashTree;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.opc.jmeter.mcp.runtime.JMeterBootstrap;

/**
 * Standalone child-JVM worker that executes a single JMeter test plan in isolation.
 *
 * <p>Benefits of isolating each load test run in its own child JVM:
 * <ul>
 *   <li>Eliminates JMeter's static singleton conflicts ({@link StandardJMeterEngine})</li>
 *   <li>Allows concurrent test runs without cross-talk or heap starvation of the MCP Server</li>
 *   <li>Streams real-time structured progress metrics to {@code status.json}</li>
 *   <li>Supports graceful stop via stdin commands ({@code STOP} / {@code STOP_NOW})</li>
 * </ul>
 */
public final class JMeterWorkerMain {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public static void main(String[] args) {
        String jmxPath = null;
        String jtlPath = null;
        String statusPath = null;
        String jmeterHome = null;
        Map<String, String> jProps = new LinkedHashMap<>();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--jmx" -> jmxPath = args[++i];
                case "--jtl" -> jtlPath = args[++i];
                case "--status" -> statusPath = args[++i];
                case "--jmeter-home" -> jmeterHome = args[++i];
                case "-J" -> {
                    String kv = args[++i];
                    int eq = kv.indexOf('=');
                    if (eq > 0) {
                        jProps.put(kv.substring(0, eq), kv.substring(eq + 1));
                    }
                }
                default -> {
                    // ignore unknown args
                }
            }
        }

        if (jmxPath == null || jtlPath == null || statusPath == null) {
            System.err.println("Usage: JMeterWorkerMain --jmx <file> --jtl <file> --status <file> [--jmeter-home <dir>] [-J k=v]");
            System.exit(2);
            return;
        }

        Path statusFile = Path.of(statusPath).toAbsolutePath().normalize();
        Path jtlFile = Path.of(jtlPath).toAbsolutePath().normalize();
        Path jmxFile = Path.of(jmxPath).toAbsolutePath().normalize();
        Instant startedAt = Instant.now();

        try {
            JMeterBootstrap.ensureInitialized(jmeterHome);
            jProps.forEach((k, v) -> JMeterUtils.getJMeterProperties().setProperty(k, v));

            HashTree tree = SaveService.loadTree(jmxFile.toFile());
            if (jtlFile.getParent() != null) {
                Files.createDirectories(jtlFile.getParent());
            }

            // Configure ResultCollector to write standard CSV JTL
            ResultCollector resultCollector = new ResultCollector(new Summariser());
            resultCollector.setName("MCP Worker JTL Collector");
            resultCollector.setFilename(jtlFile.toString());
            SampleSaveConfiguration saveConfig = new SampleSaveConfiguration(true);
            saveConfig.setAsXml(false);
            saveConfig.setFieldNames(true);
            saveConfig.setTime(true);
            saveConfig.setTimestamp(true);
            saveConfig.setSuccess(true);
            saveConfig.setLabel(true);
            saveConfig.setCode(true);
            saveConfig.setMessage(true);
            saveConfig.setThreadName(true);
            saveConfig.setDataType(true);
            saveConfig.setBytes(true);
            saveConfig.setSentBytes(true);
            saveConfig.setThreadCounts(true);
            saveConfig.setLatency(true);
            saveConfig.setConnectTime(true);
            saveConfig.setAssertionResultsFailureMessage(true);
            resultCollector.setSaveConfig(saveConfig);

            CountDownLatch finishedLatch = new CountDownLatch(1);
            AtomicBoolean stopRequested = new AtomicBoolean(false);
            ProgressTracker tracker = new ProgressTracker(jmxFile, jtlFile, statusFile, startedAt, finishedLatch, stopRequested);

            for (Object rootKey : tree.list()) {
                HashTree sub = tree.getTree(rootKey);
                if (sub != null) {
                    sub.add(resultCollector);
                    sub.add(tracker);
                }
            }

            StandardJMeterEngine engine = new StandardJMeterEngine();
            engine.configure(tree);

            // Listen on stdin for graceful STOP / STOP_NOW commands from parent MCP server
            Thread controlThread = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String cmd = line.trim().toUpperCase();
                        if ("STOP".equals(cmd)) {
                            stopRequested.set(true);
                            engine.stopTest(false);
                        } else if ("STOP_NOW".equals(cmd)) {
                            stopRequested.set(true);
                            engine.stopTest(true);
                            break;
                        }
                    }
                } catch (IOException ignored) {
                    // stdin closed
                }
            }, "mcp-worker-stdin-control");
            controlThread.setDaemon(true);
            controlThread.start();

            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mcp-worker-status-writer");
                t.setDaemon(true);
                return t;
            });
            tracker.writeStatus("RUNNING", null);
            scheduler.scheduleAtFixedRate(() -> tracker.writeStatus("RUNNING", null), 1, 1, TimeUnit.SECONDS);

            try {
                engine.runTest();
                finishedLatch.await();
                try {
                    engine.awaitTermination(Duration.ofSeconds(10));
                } catch (Exception ignored) {
                    // best effort
                }
            } finally {
                scheduler.shutdownNow();
                resultCollector.flushFile();
            }

            String finalState = stopRequested.get() ? "STOPPED" : "COMPLETED";
            tracker.writeStatus(finalState, null);
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            writeFailureStatus(jmxFile, jtlFile, statusFile, startedAt, t.getClass().getSimpleName() + ": " + t.getMessage());
            System.exit(1);
        }
    }

    private static void writeFailureStatus(Path jmxFile, Path jtlFile, Path statusFile, Instant startedAt, String error) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", "FAILED");
        status.put("jmxPath", jmxFile.toString());
        status.put("jtlPath", jtlFile.toString());
        status.put("startedAt", startedAt.toString());
        status.put("updatedAt", Instant.now().toString());
        status.put("finishedAt", Instant.now().toString());
        status.put("error", error);
        writeJsonAtomic(statusFile, status);
    }

    private static void writeJsonAtomic(Path target, Map<String, Object> data) {
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            MAPPER.writeValue(tmp.toFile(), data);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("Failed to write status file " + target + ": " + e.getMessage());
        }
    }

    public static final class ProgressTracker extends AbstractTestElement
            implements SampleListener, TestStateListener, NoThreadClone {

        private final transient Path jmxFile;
        private final transient Path jtlFile;
        private final transient Path statusFile;
        private final transient Instant startedAt;
        private final transient CountDownLatch finishedLatch;
        private final transient AtomicBoolean stopRequested;

        private final transient AtomicLong totalSamples = new AtomicLong();
        private final transient AtomicLong errorSamples = new AtomicLong();
        private final transient AtomicLong totalElapsedMs = new AtomicLong();
        private final transient AtomicLong minMs = new AtomicLong(Long.MAX_VALUE);
        private final transient AtomicLong maxMs = new AtomicLong(0);
        private final transient AtomicLong totalBytes = new AtomicLong();
        private final transient AtomicReference<String> lastError = new AtomicReference<>();

        public ProgressTracker(
                Path jmxFile,
                Path jtlFile,
                Path statusFile,
                Instant startedAt,
                CountDownLatch finishedLatch,
                AtomicBoolean stopRequested) {
            this.jmxFile = jmxFile;
            this.jtlFile = jtlFile;
            this.statusFile = statusFile;
            this.startedAt = startedAt;
            this.finishedLatch = finishedLatch;
            this.stopRequested = stopRequested;
            setName("MCP Progress Tracker");
            setEnabled(true);
        }

        @Override
        public void sampleOccurred(SampleEvent e) {
            SampleResult r = e.getResult();
            long elapsed = r.getTime();
            totalSamples.incrementAndGet();
            totalElapsedMs.addAndGet(elapsed);
            totalBytes.addAndGet(r.getBytesAsLong());
            minMs.accumulateAndGet(elapsed, Math::min);
            maxMs.accumulateAndGet(elapsed, Math::max);
            if (!r.isSuccessful()) {
                errorSamples.incrementAndGet();
                lastError.set(r.getSampleLabel() + " [" + r.getResponseCode() + "] " + r.getResponseMessage());
            }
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
            finishedLatch.countDown();
        }

        @Override
        public void testEnded(String host) {
            finishedLatch.countDown();
        }

        void writeStatus(String state, String errorMessage) {
            Instant now = Instant.now();
            long elapsedWallMs = Math.max(1L, Duration.between(startedAt, now).toMillis());
            long total = totalSamples.get();
            long errors = errorSamples.get();
            double avgMs = total > 0 ? (double) totalElapsedMs.get() / total : 0.0;
            double errorPct = total > 0 ? (errors * 100.0) / total : 0.0;
            double tps = total / (elapsedWallMs / 1000.0);

            Map<String, Object> status = new LinkedHashMap<>();
            status.put("state", state);
            status.put("pid", ProcessHandle.current().pid());
            status.put("jmxPath", jmxFile.toString());
            status.put("jtlPath", jtlFile.toString());
            status.put("startedAt", startedAt.toString());
            status.put("updatedAt", now.toString());
            if (!"RUNNING".equals(state)) {
                status.put("finishedAt", now.toString());
            }
            status.put("elapsedSeconds", Math.round(elapsedWallMs / 100.0) / 10.0);
            status.put("activeThreads", JMeterContextService.getNumberOfThreads());
            status.put("totalSamples", total);
            status.put("errorSamples", errors);
            status.put("errorRatePercent", Math.round(errorPct * 100.0) / 100.0);
            status.put("avgResponseTimeMs", Math.round(avgMs * 100.0) / 100.0);
            status.put("minResponseTimeMs", total > 0 ? minMs.get() : 0);
            status.put("maxResponseTimeMs", total > 0 ? maxMs.get() : 0);
            status.put("throughputTps", Math.round(tps * 100.0) / 100.0);
            status.put("totalBytes", totalBytes.get());
            status.put("stopRequested", stopRequested.get());
            if (lastError.get() != null) {
                status.put("lastSampleError", lastError.get());
            }
            if (errorMessage != null) {
                status.put("error", errorMessage);
            }
            writeJsonAtomic(statusFile, status);
        }
    }
}
