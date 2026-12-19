// SPDX-License-Identifier: Apache-2.0
package com.guicedee.runtime.autoconfigure.implementations;

import com.guicedee.client.Environment;
import com.guicedee.client.services.lifecycle.IGuicePreStartup;
import com.guicedee.client.services.lifecycle.IGuicePreDestroy;
import com.guicedee.runtime.autoconfigure.AwsAppRunner;
import com.guicedee.runtime.autoconfigure.AwsEcs;
import com.guicedee.runtime.autoconfigure.AwsElasticBeanstalk;
import com.guicedee.runtime.autoconfigure.AwsLambda;
import com.guicedee.runtime.autoconfigure.AzureAppService;
import com.guicedee.runtime.autoconfigure.AzureContainerApps;
import com.guicedee.runtime.autoconfigure.CloudProvider;
import com.guicedee.runtime.autoconfigure.CloudRuntimeOptions;
import com.guicedee.runtime.autoconfigure.DigitalOceanApp;
import com.guicedee.runtime.autoconfigure.FlyIo;
import com.guicedee.runtime.autoconfigure.GcpAppEngine;
import com.guicedee.runtime.autoconfigure.GcpCloudRun;
import com.guicedee.runtime.autoconfigure.Heroku;
import com.guicedee.runtime.autoconfigure.Kubernetes;
import com.guicedee.runtime.autoconfigure.Railway;
import com.guicedee.runtime.autoconfigure.Render;
import com.guicedee.runtime.autoconfigure.RuntimeEnvironment;
import com.guicedee.runtime.autoconfigure.RuntimeEnvironmentProvider;
import io.vertx.core.Future;
import lombok.Getter;
import lombok.extern.log4j.Log4j2;

import java.lang.annotation.Annotation;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Pre-startup hook that detects the cloud runtime environment.
 * <p>
 * Detection is driven by annotations found on packages or classes:
 * <ul>
 *   <li>{@link AzureContainerApps} → runs only the Azure Container Apps provider</li>
 *   <li>{@link AwsEcs} → runs only the AWS ECS provider</li>
 *   <li>{@link AwsLambda} → runs only the AWS Lambda provider</li>
 *   <li>{@link GcpCloudRun} → runs only the GCP Cloud Run provider</li>
 *   <li>{@link DigitalOceanApp} → runs only the DigitalOcean provider</li>
 *   <li>{@link Kubernetes} → runs only the Kubernetes provider</li>
 *   <li>{@link CloudRuntimeOptions} → uses {@code preferredProvider} or auto-detects from env</li>
 * </ul>
 * <p>
 * If no platform-specific annotation is found but {@link CloudRuntimeOptions} is present,
 * the {@code preferredProvider} field selects the provider. If set to {@link CloudProvider#AUTO},
 * environment variables are checked to determine the platform.
 * <p>
 * If NO annotation is found at all, no detection runs — this module is opt-in via annotation.
 * <p>
 * Override precedence:
 * <pre>
 * explicit env var > annotation value > cloud-detected value > framework default
 * </pre>
 */
@Log4j2
public class RuntimeAutoConfigurePreStartup implements IGuicePreStartup<RuntimeAutoConfigurePreStartup>,
        IGuicePreDestroy<RuntimeAutoConfigurePreStartup> {

    @Getter
    private static volatile RuntimeEnvironment detectedEnvironment;

    @Getter
    private static volatile String detectedProviderId;

    @Getter
    private static volatile CloudRuntimeOptions resolvedOptions;

    @Override
    public List<Future<Boolean>> onStartup() {
        return List.of(Future.succeededFuture(detect()));
    }

    private Boolean detect() {
        // Scan for annotations — the annotation determines which provider to run
        CloudProvider targetProvider = scanForTargetProvider();

        if (targetProvider == null) {
            log.debug("☁️  No cloud runtime annotation found — skipping detection");
            return true;
        }

        // Check if detection is disabled via @CloudRuntimeOptions or env var
        if (resolvedOptions != null && !resolvedOptions.enabled()) {
            log.info("☁️  Cloud runtime detection disabled via @CloudRuntimeOptions(enabled=false)");
            return true;
        }
        String enabledEnv = Environment.getSystemPropertyOrEnvironment("CLOUD_RUNTIME_ENABLED", "true");
        if ("false".equalsIgnoreCase(enabledEnv)) {
            log.info("☁️  Cloud runtime detection disabled via CLOUD_RUNTIME_ENABLED=false");
            return true;
        }

        // Allow env var to override the annotation-selected provider
        String envOverride = Environment.getSystemPropertyOrEnvironment("CLOUD_RUNTIME_PREFERRED_PROVIDER", "");
        if (!envOverride.isEmpty()) {
            targetProvider = CloudProvider.fromId(envOverride);
            if (targetProvider == CloudProvider.AUTO) {
                targetProvider = null; // invalid override, fall through to auto
            }
        }

        // Find and run only the matching provider
        ServiceLoader<RuntimeEnvironmentProvider> providers = ServiceLoader.load(RuntimeEnvironmentProvider.class);

        final CloudProvider finalTarget = targetProvider;
        for (var providerEntry : providers) {
            // If we have a specific target, only run that one
            if (finalTarget != null && finalTarget != CloudProvider.AUTO) {
                if (!finalTarget.id().equals(providerEntry.providerId())) {
                    continue;
                }
            }

            try {
                if (providerEntry.detected()) {
                    detectedEnvironment = applyOverrides(providerEntry.runtimeEnvironment());
                    detectedProviderId = providerEntry.providerId();
                    log.info(
                            "☁️  Cloud runtime detected: {} (provider={})",
                            detectedProviderId,
                            providerEntry.getClass().getName());
                    log.info("   ├─ serviceName : {}", detectedEnvironment.serviceName());
                    log.info("   ├─ serviceId   : {}", detectedEnvironment.serviceId());
                    log.info("   ├─ hostname    : {}", detectedEnvironment.hostname());
                    log.info("   ├─ port        : {}", detectedEnvironment.port());
                    log.info("   ├─ region      : {}", detectedEnvironment.region());
                    log.info("   ├─ revision    : {}", detectedEnvironment.revision());
                    log.info("   └─ replicaName : {}", detectedEnvironment.replicaName());
                    return true;
                }
            } catch (Exception e) {
                log.debug(
                        "Provider {} threw during detection: {}",
                        providerEntry.getClass().getName(),
                        e.getMessage());
            }

            // If we targeted a specific provider and it didn't detect, stop
            if (finalTarget != null && finalTarget != CloudProvider.AUTO) {
                log.debug(
                        "☁️  Targeted provider '{}' did not detect — not running in that environment",
                        finalTarget.id());
                return true;
            }
        }

        log.debug("☁️  No cloud runtime detected — running in local/unknown environment");
        return true;
    }

    /**
     * Scans for platform-specific annotations to determine which provider to invoke.
     * <p>
     * Priority:
     * <ol>
     *   <li>Platform-specific annotations (@AzureContainerApps, @AwsLambda, etc.) → specific provider</li>
     *   <li>@CloudRuntimeOptions with preferredProvider set → that provider</li>
     *   <li>@CloudRuntimeOptions with AUTO → auto-detect from environment</li>
     *   <li>No annotation → null (skip detection entirely)</li>
     * </ol>
     */
    private CloudProvider scanForTargetProvider() {
        PlatformAnnotationDefaults.configure(null);
        resolvedOptions = null;
        try {
            resolvedOptions = com.guicedee.client.utils.Discovery.singleAnnotation(CloudRuntimeOptions.class)
                    .orElse(null);

            // Check for platform-specific annotations first
            CloudProvider platformTarget = scanPlatformAnnotations();
            if (platformTarget != null) return platformTarget;

            // Fall back to @CloudRuntimeOptions
            if (resolvedOptions != null) {
                return resolvedOptions.preferredProvider();
            }

        } catch (Exception e) {
            log.debug("Annotation scanning unavailable: {}", e.getMessage());
        }
        return null;
    }

    /**
     * Scans for platform-specific annotations and returns the corresponding provider.
     */
    private CloudProvider scanPlatformAnnotations() {
        // Map each annotation to its provider
        record AnnotationMapping(Class<? extends Annotation> annotationType, CloudProvider provider) {}

        var mappings = List.of(
                new AnnotationMapping(AzureContainerApps.class, CloudProvider.AZURE_CONTAINER_APPS),
                new AnnotationMapping(AzureAppService.class, CloudProvider.AZURE_APP_SERVICE),
                new AnnotationMapping(AwsEcs.class, CloudProvider.AWS_ECS),
                new AnnotationMapping(AwsLambda.class, CloudProvider.AWS_LAMBDA),
                new AnnotationMapping(AwsAppRunner.class, CloudProvider.AWS_APP_RUNNER),
                new AnnotationMapping(AwsElasticBeanstalk.class, CloudProvider.AWS_ELASTIC_BEANSTALK),
                new AnnotationMapping(GcpCloudRun.class, CloudProvider.GCP_CLOUD_RUN),
                new AnnotationMapping(GcpAppEngine.class, CloudProvider.GCP_APP_ENGINE),
                new AnnotationMapping(DigitalOceanApp.class, CloudProvider.DIGITALOCEAN_APP_PLATFORM),
                new AnnotationMapping(FlyIo.class, CloudProvider.FLY_IO),
                new AnnotationMapping(Railway.class, CloudProvider.RAILWAY),
                new AnnotationMapping(Render.class, CloudProvider.RENDER),
                new AnnotationMapping(Heroku.class, CloudProvider.HEROKU),
                new AnnotationMapping(Kubernetes.class, CloudProvider.KUBERNETES));

        for (var mapping : mappings) {
            var annotation = com.guicedee.client.utils.Discovery.singleAnnotation(mapping.annotationType)
                    .orElse(null);
            if (annotation != null) {
                PlatformAnnotationDefaults.configure(annotation);
                return mapping.provider;
            }
        }
        return null;
    }

    /**
     * Applies annotation overrides and env var overrides on top of detected values.
     */
    private RuntimeEnvironment applyOverrides(RuntimeEnvironment detected) {
        String serviceName = Environment.getSystemPropertyOrEnvironment(
                java.util.List.of(
                        "CLOUD_RUNTIME_"
                                + (resolvedOptions == null ? "default" : resolvedOptions.value())
                                        .toUpperCase(java.util.Locale.ROOT)
                                        .replace('.', '_')
                                        .replace('-', '_')
                                + "_SERVICE_NAME",
                        "CLOUD_RUNTIME_SERVICE_NAME"),
                resolvedOptions != null ? resolvedOptions.serviceName() : "");
        if (serviceName.isEmpty()) serviceName = detected.serviceName();

        String hostname = Environment.getSystemPropertyOrEnvironment(
                java.util.List.of(
                        "CLOUD_RUNTIME_"
                                + (resolvedOptions == null ? "default" : resolvedOptions.value())
                                        .toUpperCase(java.util.Locale.ROOT)
                                        .replace('.', '_')
                                        .replace('-', '_')
                                + "_HOSTNAME",
                        "CLOUD_RUNTIME_HOSTNAME"),
                resolvedOptions != null ? resolvedOptions.hostname() : "");
        if (hostname.isEmpty()) hostname = detected.hostname();

        int port = envInt(
                "CLOUD_RUNTIME_PORT",
                resolvedOptions != null && resolvedOptions.port() > 0 ? resolvedOptions.port() : detected.port());

        String region = Environment.getSystemPropertyOrEnvironment(
                java.util.List.of(
                        "CLOUD_RUNTIME_"
                                + (resolvedOptions == null ? "default" : resolvedOptions.value())
                                        .toUpperCase(java.util.Locale.ROOT)
                                        .replace('.', '_')
                                        .replace('-', '_')
                                + "_REGION",
                        "CLOUD_RUNTIME_REGION"),
                resolvedOptions != null ? resolvedOptions.region() : "");
        if (region.isEmpty()) region = detected.region();

        var extras = new java.util.HashMap<>(detected.extras());
        if (resolvedOptions != null) {
            extras.put("configurationName", Environment.resolveAnnotationValue(resolvedOptions.value()));
            extras.put(
                    "healthPath",
                    Environment.getSystemPropertyOrEnvironment(
                            java.util.List.of(
                                    "CLOUD_RUNTIME_"
                                            + resolvedOptions
                                                    .value()
                                                    .toUpperCase(java.util.Locale.ROOT)
                                                    .replace('.', '_')
                                                    .replace('-', '_')
                                            + "_HEALTH_PATH",
                                    "CLOUD_RUNTIME_HEALTH_PATH"),
                            resolvedOptions.healthPath()));
        }

        return new RuntimeEnvironment(
                detected.provider(),
                serviceName,
                detected.serviceId(),
                hostname,
                port,
                detected.revision(),
                detected.replicaName(),
                region,
                detected.zone(),
                java.util.Map.copyOf(extras));
    }

    /**
     * @return The detected environment if a provider matched, or empty.
     */
    public static Optional<RuntimeEnvironment> current() {
        return Optional.ofNullable(detectedEnvironment);
    }

    /**
     * @return true if any cloud runtime was detected.
     */
    public static boolean isCloudDetected() {
        return detectedEnvironment != null;
    }

    private static int envInt(String key, int defaultValue) {
        String value = Environment.getSystemPropertyOrEnvironment(key, "");
        if (value.isEmpty()) return defaultValue;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    @Override
    public Integer sortOrder() {
        return Integer.MIN_VALUE + 50;
    }

    @Override
    public void onDestroy() {
        detectedEnvironment = null;
        detectedProviderId = null;
        resolvedOptions = null;
        PlatformAnnotationDefaults.configure(null);
    }

    @Override
    public Integer shutdownSortOrder() {
        return Integer.MAX_VALUE - 50;
    }
}
