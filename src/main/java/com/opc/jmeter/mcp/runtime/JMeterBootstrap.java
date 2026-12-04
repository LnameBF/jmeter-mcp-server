package com.opc.jmeter.mcp.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.util.JMeterUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bootstraps an embedded Apache JMeter 5.6.3 runtime without requiring an external
 * JMeter installation.
 *
 * <p>Extracts {@code bin/} configuration files and {@code report-template/} from the
 * {@code ApacheJMeter_config} JAR on the classpath into a local cache directory when
 * {@code JMETER_HOME} is not explicitly provided. Also protects {@code System.out}
 * so JMeter internal logging never corrupts MCP stdio JSON-RPC frames.
 */
public final class JMeterBootstrap {

    private static final Logger log = LoggerFactory.getLogger(JMeterBootstrap.class);
    private static final String MARKER_FILE = ".extracted-5.6.3-v1";

    private static volatile boolean initialized = false;
    private static volatile Path resolvedJmeterHome;

    private JMeterBootstrap() {
    }

    /**
     * Captures the original {@code System.out} stream for exclusive MCP stdio transport use
     * and redirects global {@code System.out} to {@code System.err}.
     */
    public static PrintStream captureOriginalStdoutAndRedirect() {
        PrintStream originalOut = System.out;
        System.setOut(System.err);
        return originalOut;
    }

    /**
     * Idempotently initializes JMeter properties, locale, and {@link SaveService}.
     */
    public static synchronized Path ensureInitialized(String externalJmeterHome) {
        if (initialized) {
            return resolvedJmeterHome;
        }
        try {
            Path home = resolveOrExtractJmeterHome(externalJmeterHome);
            Path binDir = home.resolve("bin");
            Path jmeterProps = binDir.resolve("jmeter.properties");

            System.setProperty("java.awt.headless", "true");
            JMeterUtils.setJMeterHome(home.toAbsolutePath().toString());
            JMeterUtils.loadJMeterProperties(jmeterProps.toAbsolutePath().toString());

            Properties props = JMeterUtils.getJMeterProperties();
            // Never allow embedded JMeter engine to kill the MCP server JVM
            props.setProperty("jmeterengine.stopfail.system.exit", "false");
            props.setProperty("jmeterengine.force.system.exit", "false");
            props.setProperty("jmeterengine.remote.system.exit", "false");
            // Never print summariser lines to stdout
            props.setProperty("summariser.out", "false");
            props.setProperty("summariser.log", "false");
            // Standard CSV JTL output with header row for reliable analysis & ReportGenerator
            props.setProperty("jmeter.save.saveservice.output_format", "csv");
            props.setProperty("jmeter.save.saveservice.print_field_names", "true");
            props.setProperty("jmeter.save.saveservice.time", "true");
            props.setProperty("jmeter.save.saveservice.timestamp_format", "ms");
            props.setProperty("jmeter.save.saveservice.successful", "true");
            props.setProperty("jmeter.save.saveservice.label", "true");
            props.setProperty("jmeter.save.saveservice.response_code", "true");
            props.setProperty("jmeter.save.saveservice.response_message", "true");
            props.setProperty("jmeter.save.saveservice.thread_name", "true");
            props.setProperty("jmeter.save.saveservice.data_type", "true");
            props.setProperty("jmeter.save.saveservice.bytes", "true");
            props.setProperty("jmeter.save.saveservice.sent_bytes", "true");
            props.setProperty("jmeter.save.saveservice.thread_counts", "true");
            props.setProperty("jmeter.save.saveservice.latency", "true");
            props.setProperty("jmeter.save.saveservice.connect_time", "true");
            props.setProperty("jmeter.save.saveservice.assertion_results_failure_message", "true");

            // Point SaveService and Upgrade properties explicitly to our extracted bin directory
            props.setProperty("saveservice_properties",
                    binDir.resolve("saveservice.properties").toAbsolutePath().toString());
            props.setProperty("upgrade_properties",
                    binDir.resolve("upgrade.properties").toAbsolutePath().toString());
            props.setProperty("user_properties",
                    binDir.resolve("user.properties").toAbsolutePath().toString());
            props.setProperty("system_properties",
                    binDir.resolve("system.properties").toAbsolutePath().toString());
            props.setProperty("jmeter.reportgenerator.exporter.html.property.template_dir",
                    binDir.resolve("report-template").toAbsolutePath().toString());

            JMeterUtils.setLocale(Locale.ENGLISH);
            JMeterUtils.initLocale();
            SaveService.loadProperties();

            resolvedJmeterHome = home;
            initialized = true;
            log.info("Initialized embedded JMeter runtime with JMETER_HOME={}", home);
            return home;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize embedded JMeter runtime", e);
        }
    }

    public static Path getResolvedJmeterHome() {
        return resolvedJmeterHome;
    }

    private static Path resolveOrExtractJmeterHome(String externalJmeterHome) throws IOException {
        if (externalJmeterHome != null && !externalJmeterHome.isBlank()) {
            Path external = Path.of(externalJmeterHome).toAbsolutePath().normalize();
            if (Files.isRegularFile(external.resolve("bin").resolve("jmeter.properties"))) {
                return external;
            }
            log.warn("Configured JMETER_HOME={} does not contain bin/jmeter.properties; falling back to bundled config.",
                    external);
        }

        Path cacheHome = Path.of(System.getProperty("user.home"), ".jmeter-mcp-server", "jmeter-home-5.6.3")
                .toAbsolutePath().normalize();
        Path marker = cacheHome.resolve(MARKER_FILE);
        if (Files.isRegularFile(marker)
                && Files.isRegularFile(cacheHome.resolve("bin").resolve("jmeter.properties"))
                && Files.isRegularFile(cacheHome.resolve("bin").resolve("saveservice.properties"))) {
            return cacheHome;
        }

        extractConfigJarTo(cacheHome);
        Files.writeString(marker, "extracted\n");
        return cacheHome;
    }

    private static void extractConfigJarTo(Path targetHome) throws IOException {
        URL resource = JMeterBootstrap.class.getClassLoader().getResource("bin/jmeter.properties");
        if (resource == null) {
            throw new IOException(
                    "Could not locate 'bin/jmeter.properties' on classpath. Ensure ApacheJMeter_config is on classpath.");
        }
        String protocol = resource.getProtocol();
        if ("jar".equals(protocol)) {
            String spec = resource.getPath();
            int bang = spec.indexOf('!');
            String jarUrlStr = bang >= 0 ? spec.substring(0, bang) : spec;
            Path jarPath;
            try {
                jarPath = Path.of(new URL(jarUrlStr).toURI());
            } catch (URISyntaxException e) {
                throw new IOException("Invalid JAR URI: " + jarUrlStr, e);
            }
            Files.createDirectories(targetHome);
            try (JarFile jar = new JarFile(jarPath.toFile())) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!name.startsWith("bin/")) {
                        continue;
                    }
                    Path dest = targetHome.resolve(name).normalize();
                    if (!dest.startsWith(targetHome)) {
                        continue;
                    }
                    if (entry.isDirectory()) {
                        Files.createDirectories(dest);
                    } else {
                        Files.createDirectories(dest.getParent());
                        try (InputStream in = jar.getInputStream(entry)) {
                            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
            }
        } else {
            throw new IOException("Unsupported resource protocol for bin/jmeter.properties: " + protocol);
        }
    }
}
