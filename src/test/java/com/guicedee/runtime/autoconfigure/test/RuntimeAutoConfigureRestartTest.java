// SPDX-License-Identifier: Apache-2.0
package com.guicedee.runtime.autoconfigure.test;

import com.guicedee.client.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link RuntimeAutoConfigureRestartProbe}: cloud detection cycles A, B, C, D, a failed startup and A again,
 * in a fresh JVM per module-path/class-path and scan/SPI row.
 *
 * <p>Raw class-path scanning needs a named application module, so scan is exercised on the module path only.
 */
class RuntimeAutoConfigureRestartTest {
    @TempDir
    Path temporary;

    @Test
    void modulePathSpiDetectionResetsBetweenCycles() throws Exception {
        probe("spi", false);
    }

    @Test
    void classpathSpiDetectionResetsBetweenCycles() throws Exception {
        probe("spi", true);
    }

    @Test
    void modulePathScanDetectionResetsBetweenCycles() throws Exception {
        probe("scan", false);
    }

    private void probe(String mode, boolean classpath) throws Exception {
        Path output = Path.of("target/autoconfigure-restart-" + mode + (classpath ? "-classpath" : "-modulepath") + ".log")
                .toAbsolutePath();
        Files.createDirectories(output.getParent());
        var command = new ArrayList<String>();
        command.add(Path.of(Environment.getSystemPropertyOrEnvironment("java.home", null), "bin/java").toString());
        // Most verbose logging: the credential assertion below must hold at trace level too.
        command.add("-Dguicedee.trace=true");
        command.add("-Dguicedee.debug=true");
        command.add(classpath ? "-cp" : "--module-path");
        command.add(path());
        if (!classpath) command.addAll(List.of("--add-modules", "ALL-MODULE-PATH", "--module"));
        command.add((classpath ? "" : "com.guicedee.runtime.autoconfigure.test/")
                + RuntimeAutoConfigureRestartProbe.class.getName());
        command.add(mode);
        var builder = new ProcessBuilder(command)
                .directory(temporary.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile());
        builder.environment()
                .keySet()
                .removeIf(key -> !Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP").contains(key.toUpperCase(Locale.ROOT)));
        var process = builder.start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "Probe timed out: " + output);
            String log = Files.readString(output);
            assertEquals(0, process.exitValue(), "Probe failed: " + output + "\n" + tail(log));
            assertTrue(log.contains("AUTOCONFIGURE_RESTART_OK " + mode), log);
            assertFalse(log.contains("FAKE-"), "A fake credential reached the process output: " + output);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * The module path of this test run. With
     * {@code -Dpackaged.jar=target/runtime-autoconfigure-2.8.0-SNAPSHOT.jar} the packaged artifact replaces
     * {@code target/classes}, so the same probe checks the JAR's descriptor and {@code META-INF/services}.
     */
    private static String path() {
        String path = Environment.getSystemPropertyOrEnvironment("jdk.module.path", null);
        String packaged = System.getProperty("packaged.jar");
        if (packaged == null) return path;
        var entries = new ArrayList<>(List.of(path.split(java.io.File.pathSeparator)));
        boolean[] replaced = {false};
        entries.replaceAll(entry -> {
            if (!entry.replace('\\', '/').endsWith("/target/classes")) return entry;
            replaced[0] = true;
            return Path.of(packaged).toAbsolutePath().toString();
        });
        assertTrue(replaced[0], "No target/classes entry to replace: " + path);
        return String.join(java.io.File.pathSeparator, entries);
    }

    private static String tail(String log) {
        return log.length() > 6000 ? log.substring(log.length() - 6000) : log;
    }
}
