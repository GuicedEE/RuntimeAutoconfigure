// SPDX-License-Identifier: Apache-2.0
package com.guicedee.runtime.autoconfigure.test;

import com.guicedee.runtime.autoconfigure.implementations.RuntimeAutoConfigurePreStartup;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A class-path launch ignores {@code module-info}, so every {@code provides} clause needs the matching
 * {@code META-INF/services} entry. An empty service file silently disables detection on the class path.
 */
class ServiceRegistrationTest {
    @Test
    void serviceFilesMatchModuleProviders() throws Exception {
        var module = RuntimeAutoConfigurePreStartup.class.getModule();
        assertFalse(module.getDescriptor().provides().isEmpty());
        for (var provider : module.getDescriptor().provides()) {
            try (var resource = module.getResourceAsStream("META-INF/services/" + provider.service())) {
                assertNotNull(resource, provider.service());
                var lines = new String(resource.readAllBytes(), StandardCharsets.UTF_8)
                        .lines()
                        .map(line -> line.split("#", 2)[0].trim())
                        .filter(line -> !line.isEmpty())
                        .toList();
                assertEquals(Set.copyOf(provider.providers()), Set.copyOf(lines), provider.service());
                assertEquals(lines.size(), Set.copyOf(lines).size(), "duplicate entries in " + provider.service());
            }
        }
    }
}
