package com.opc.jmeter.mcp.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SafetyConfigTest {

    @Test
    void enforcesWorkspaceSandbox(@TempDir Path tempDir) {
        SafetyConfig cfg = new SafetyConfig(
                tempDir,
                tempDir.resolve("runs"),
                false,
                List.of(),
                List.of(),
                50,
                120,
                false,
                null,
                null);

        Path inside = cfg.resolvePath("plans/demo.jmx");
        assertEquals(tempDir.resolve("plans/demo.jmx").normalize(), inside);

        assertThrows(SecurityException.class, () -> cfg.resolvePath("../outside.jmx"));
    }

    @Test
    void enforcesHostAllowlistAndBlocklist(@TempDir Path tempDir) {
        SafetyConfig cfg = new SafetyConfig(
                tempDir,
                tempDir.resolve("runs"),
                false,
                List.of("localhost", "127.0.0.1", "*.staging.internal"),
                List.of("prod.staging.internal"),
                50,
                120,
                false,
                null,
                null);

        assertDoesNotThrow(() -> cfg.validateTargetHost("localhost"));
        assertDoesNotThrow(() -> cfg.validateTargetHost("api.staging.internal"));
        assertDoesNotThrow(() -> cfg.validateTargetHost("${targetHost}"));
        assertThrows(SecurityException.class, () -> cfg.validateTargetHost("prod.staging.internal"));
        assertThrows(SecurityException.class, () -> cfg.validateTargetHost("example.com"));
    }

    @Test
    void enforcesLoadAndScriptingLimits(@TempDir Path tempDir) {
        SafetyConfig cfg = new SafetyConfig(
                tempDir,
                tempDir.resolve("runs"),
                false,
                List.of(),
                List.of(),
                50,
                120,
                false,
                null,
                null);

        assertDoesNotThrow(() -> cfg.validateLoadLimits(50, 120));
        assertThrows(SecurityException.class, () -> cfg.validateLoadLimits(51, 60));
        assertThrows(SecurityException.class, () -> cfg.validateLoadLimits(10, 121));
        assertThrows(SecurityException.class,
                () -> cfg.validateElementClassAllowed("org.apache.jmeter.protocol.java.sampler.JSR223Sampler"));
    }

    @Test
    void resolvesExternalJmeterEngineConfig(@TempDir Path tempDir) throws Exception {
        boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path binDir = tempDir.resolve("my-jmeter").resolve("bin");
        Files.createDirectories(binDir);
        Path fakeBin = binDir.resolve(isWin ? "jmeter.bat" : "jmeter");
        Files.writeString(fakeBin, "@echo off\n");

        SafetyConfig fromShortcut = SafetyConfig.fromMap(Map.of(
                "JMETER_MCP_WORKSPACE", tempDir.toString(),
                "JMETER_MCP_USE_LOCAL_JMETER", "true",
                "JMETER_HOME", tempDir.resolve("my-jmeter").toString()
        ));
        assertEquals("external", fromShortcut.getEngineMode());
        assertEquals(fakeBin.toAbsolutePath().normalize(), fromShortcut.resolveExternalJmeterBin());

        SafetyConfig embedded = SafetyConfig.fromMap(Map.of(
                "JMETER_MCP_WORKSPACE", tempDir.toString(),
                "JMETER_HOME", tempDir.resolve("my-jmeter").toString()
        ));
        assertEquals("embedded", embedded.getEngineMode());
    }
}
