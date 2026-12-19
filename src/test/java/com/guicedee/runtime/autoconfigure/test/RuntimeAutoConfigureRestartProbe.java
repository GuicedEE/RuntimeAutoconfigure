// SPDX-License-Identifier: Apache-2.0
package com.guicedee.runtime.autoconfigure.test;

import com.guicedee.client.Environment;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.client.utils.Discovery;
import com.guicedee.guicedinjection.GuiceContext;
import com.guicedee.runtime.autoconfigure.RuntimeEnvironment;
import com.guicedee.runtime.autoconfigure.implementations.PlatformAnnotationDefaults;
import com.guicedee.runtime.autoconfigure.implementations.RuntimeAutoConfigurePreStartup;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Repeatable A/B restart fixture for runtime auto-configuration, run in its own JVM per discovery row. The
 * simulated platform settings are system properties and every credential is a fake disposable value; the driver
 * verifies none of them reach the process output.
 */
public class RuntimeAutoConfigureRestartProbe {
    /** Registers the annotated fixture package for SPI discovery; scan mode finds the same package itself. */
    public static class Index implements IGuiceDiscovery<Index> {
        @Override
        public Collection<Package> packages() {
            try {
                return List.of(Class.forName("com.guicedee.runtime.autoconfigure.test.azure.package-info")
                        .getPackage());
            } catch (ClassNotFoundException missing) {
                throw new IllegalStateException(missing);
            }
        }
    }

    private static final List<String> AZURE = List.of(
            "CONTAINER_APP_NAME", "CONTAINER_APP_ENV_DNS_SUFFIX", "CONTAINER_APP_PORT", "CONTAINER_APP_REVISION",
            "CONTAINER_APP_REPLICA_NAME", "CONTAINER_APP_ENV_NAME", "CLOUD_RUNTIME_SERVICE_NAME", "CLOUD_RUNTIME_PORT",
            "CLOUD_RUNTIME_HOSTNAME", "CONTAINER_APP_HOSTNAME", "AZURE_CLIENT_SECRET");
    private static final List<String> ECS = List.of(
            "ECS_CONTAINER_METADATA_URI_V4", "ECS_SERVICE_NAME", "ECS_TASK_ARN", "ECS_CLUSTER", "AWS_REGION",
            "PORT", "AWS_SECRET_ACCESS_KEY", "AWS_ACCESS_KEY_ID", "CLOUD_RUNTIME_PREFERRED_PROVIDER");
    private static final List<String> SWITCHES = List.of("CLOUD_RUNTIME_ENABLED");

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        System.setProperty("GUICEDEE_DISCOVERY_MODE", mode);
        System.setProperty("restart.caller", "caller-owned");
        // A disposable, explicitly empty .env stops the nearest-file search from importing a workstation file.
        Files.writeString(Path.of(".env"), "");
        if (mode.equals("scan")) IGuiceContext.registerModule("com.guicedee.runtime.autoconfigure.test");
        var failing = new AtomicBoolean();
        IGuiceContext.registerModule(binder -> {
            if (failing.get()) binder.addError("fixture-autoconfigure-rollback");
        });
        var context = GuiceContext.instance();
        // Process-wide registration: it must be one of the registered classes, not a new instance per cycle.
        require(Discovery.mode().equals(mode), "Discovery mode");

        // Cycle A: Azure Container Apps, explicit overrides beat detected values.
        clear();
        azure("a");
        start(context);
        RuntimeEnvironment first = RuntimeAutoConfigurePreStartup.current().orElseThrow();
        require(first.provider().equals("azure-container-apps"), "A: provider " + first.provider());
        require(RuntimeAutoConfigurePreStartup.getDetectedProviderId().equals("azure-container-apps"), "A: provider id");
        require(first.serviceName().equals("svc-a"), "A: explicit service name wins: " + first.serviceName());
        require(first.port() == 3100, "A: explicit port wins: " + first.port());
        require(first.revision().equals("rev-a"), "A: detected revision");
        require(first.extra("environmentName").orElse("").equals("env-a"), "A: extras");
        require(first.fqdn().equals("wallet-a.example-a.test"), "A: fqdn");
        requireNoCredentials(first);
        stopped(context, "A");

        // Cycle B: the same annotation, every platform setting removed. Nothing from A may survive.
        clear();
        start(context);
        require(RuntimeAutoConfigurePreStartup.current().isEmpty(), "B: stale environment after settings were removed");
        require(RuntimeAutoConfigurePreStartup.getDetectedProviderId() == null, "B: stale provider id");
        stopped(context, "B");

        // Cycle C: a preferred-provider override outranks the annotation, with both platforms simulated.
        clear();
        azure("c");
        System.setProperty("CLOUD_RUNTIME_PREFERRED_PROVIDER", "aws-ecs");
        System.setProperty("ECS_CONTAINER_METADATA_URI_V4", "http://metadata.invalid/v4/fake");
        System.setProperty("ECS_SERVICE_NAME", "svc-ecs");
        System.setProperty("ECS_TASK_ARN", "arn:aws:ecs:test-region-1:000000000000:task/fake");
        System.setProperty("AWS_REGION", "test-region-1");
        System.setProperty("AWS_SECRET_ACCESS_KEY", "FAKE-AWS-SECRET-C");
        System.setProperty("AWS_ACCESS_KEY_ID", "FAKE-AWS-KEY-C");
        start(context);
        RuntimeEnvironment second = RuntimeAutoConfigurePreStartup.current().orElseThrow();
        require(second.provider().equals("aws-ecs"), "C: override must select ECS, was " + second.provider());
        require(second.serviceName().equals("svc-c"), "C: explicit service name still wins: " + second.serviceName());
        require(second.region().equals("test-region-1"), "C: region");
        require(second != first && !second.provider().equals(first.provider()), "C: a new generation");
        requireNoCredentials(second);
        stopped(context, "C");

        // Cycle D: the optional feature disabled by switch, with settings that would otherwise detect.
        clear();
        azure("d");
        System.setProperty("CLOUD_RUNTIME_ENABLED", "false");
        start(context);
        require(RuntimeAutoConfigurePreStartup.current().isEmpty(), "D: disabled detection still detected");
        require(!RuntimeAutoConfigurePreStartup.isCloudDetected(), "D: disabled detection reported a cloud");
        stopped(context, "D");

        // Cycle E: startup fails after auto-configuration ran. Rollback must clear the detected state.
        clear();
        azure("e");
        failing.set(true);
        Throwable failure = null;
        try {
            context.inject();
            context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        } catch (Throwable expected) {
            failure = expected;
        } finally {
            failing.set(false);
        }
        require(failure != null, "E: startup did not fail");
        require(RuntimeAutoConfigurePreStartup.current().isEmpty(), "E: failed startup retained the detected environment");
        require(RuntimeAutoConfigurePreStartup.getDetectedProviderId() == null, "E: failed startup retained the provider");
        require(PlatformAnnotationDefaults.fallback("CONTAINER_APP_NAME", "unset").equals("unset"), "E: annotation defaults retained");
        require(context.existingInjector().isEmpty(), "E: failed startup retained the injector");

        // Cycle F: A's settings again after the failure. Same values, a new instance, no hysteresis.
        clear();
        azure("a");
        start(context);
        RuntimeEnvironment third = RuntimeAutoConfigurePreStartup.current().orElseThrow();
        require(third != first && third.equals(first), "F: A's settings must produce an equal, new environment");
        stopped(context, "F");

        require("caller-owned".equals(System.getProperty("restart.caller")), "Caller-owned system property changed");
        // The .env file is read once per JVM by the client Environment; report whether a restart re-reads it.
        Files.writeString(Path.of(".env"), "RESTART_DOTENV=changed\n");
        System.out.println("DOTENV_REREAD_AFTER_RESTART=" + "changed".equals(Environment.getSystemPropertyOrEnvironment("RESTART_DOTENV")));
        System.out.println("AUTOCONFIGURE_RESTART_OK " + mode);
    }

    private static void azure(String suffix) {
        System.setProperty("CONTAINER_APP_NAME", "wallet-" + suffix);
        System.setProperty("CONTAINER_APP_ENV_DNS_SUFFIX", "example-" + suffix + ".test");
        System.setProperty("CONTAINER_APP_PORT", "3000");
        System.setProperty("CONTAINER_APP_REVISION", "rev-" + suffix);
        System.setProperty("CONTAINER_APP_ENV_NAME", "env-" + suffix);
        System.setProperty("CLOUD_RUNTIME_SERVICE_NAME", "svc-" + suffix);
        System.setProperty("CLOUD_RUNTIME_PORT", "3100");
        System.setProperty("AZURE_CLIENT_SECRET", "FAKE-AZURE-SECRET-" + suffix.toUpperCase());
    }

    /** Masks inherited platform settings (the driver also strips the environment) and the previous cycle's. */
    private static void clear() {
        for (var group : List.of(AZURE, ECS, SWITCHES)) group.forEach(System::clearProperty);
        System.setProperty("CLOUD_RUNTIME_ENABLED", "true");
    }

    private static void start(GuiceContext<?> context) throws Exception {
        context.inject();
        context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    private static void stopped(GuiceContext<?> context, String label) {
        context.destroy();
        require(RuntimeAutoConfigurePreStartup.current().isEmpty(), label + ": environment retained after destroy");
        require(!RuntimeAutoConfigurePreStartup.isCloudDetected(), label + ": cloud flag retained after destroy");
        require(RuntimeAutoConfigurePreStartup.getDetectedProviderId() == null, label + ": provider id retained");
        require(RuntimeAutoConfigurePreStartup.getDetectedEnvironment() == null, label + ": environment field retained");
        require(RuntimeAutoConfigurePreStartup.getResolvedOptions() == null, label + ": options retained");
        require(PlatformAnnotationDefaults.fallback("CONTAINER_APP_NAME", "unset").equals("unset"), label + ": annotation defaults retained");
        require(context.existingInjector().isEmpty(), label + ": injector retained");
        context.destroy();
        require(RuntimeAutoConfigurePreStartup.current().isEmpty(), label + ": repeated destroy resurrected state");
    }

    private static void requireNoCredentials(RuntimeEnvironment environment) {
        String text = environment + " " + environment.extras();
        require(!text.contains("FAKE-"), "Detected environment exposes a credential: " + text);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
