// SPDX-License-Identifier: Apache-2.0
package com.guicedee.runtime.autoconfigure.implementations;

import java.lang.annotation.Annotation;
import java.util.LinkedHashMap;
import java.util.Map;

/** Raw platform annotation defaults, resolved only after the provider's normal key lookup. */
public final class PlatformAnnotationDefaults {
    private static volatile Map<String, String> defaults = Map.of();

    private PlatformAnnotationDefaults() {}

    static void configure(Annotation annotation) {
        var values = new LinkedHashMap<String, String>();
        if (annotation != null) {
            for (var entry : keys(annotation.annotationType().getSimpleName()).entrySet()) {
                try {
                    String value = (String) annotation
                            .annotationType()
                            .getMethod(entry.getKey())
                            .invoke(annotation);
                    if (!value.isEmpty()) values.put(entry.getValue(), value);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Invalid platform annotation mapping: " + entry.getKey(), e);
                }
            }
        }
        defaults = Map.copyOf(values);
    }

    /** Returns raw annotation text so Environment can check normal sources before resolving it. */
    public static String fallback(String key, String fallback) {
        return defaults.getOrDefault(key, fallback);
    }

    static Map<String, String> keys(String annotation) {
        return switch (annotation) {
            case "AwsAppRunner" -> Map.of("serviceName", "AWS_APP_RUNNER_SERVICE_NAME", "region", "AWS_REGION");
            case "AwsEcs" ->
                Map.of("serviceName", "ECS_SERVICE_NAME", "cluster", "ECS_CLUSTER", "region", "AWS_REGION");
            case "AwsElasticBeanstalk" ->
                Map.of("environmentName", "AWS_ELASTIC_BEANSTALK_ENVIRONMENT_NAME", "region", "AWS_REGION");
            case "AwsLambda" ->
                Map.of("functionName", "AWS_LAMBDA_FUNCTION_NAME", "region", "AWS_REGION", "handler", "_HANDLER");
            case "AzureAppService" ->
                Map.of("siteName", "WEBSITE_SITE_NAME", "slotName", "WEBSITE_SLOT_NAME", "region", "REGION_NAME");
            case "AzureContainerApps" ->
                Map.of(
                        "appName",
                        "CONTAINER_APP_NAME",
                        "dnsSuffix",
                        "CONTAINER_APP_ENV_DNS_SUFFIX",
                        "region",
                        "AZURE_REGION");
            case "DigitalOceanApp" ->
                Map.of(
                        "componentName",
                        "DIGITALOCEAN_APP_COMPONENT_NAME",
                        "region",
                        "DIGITALOCEAN_REGION",
                        "instanceSize",
                        "DIGITALOCEAN_INSTANCE_SIZE");
            case "FlyIo" -> Map.of("appName", "FLY_APP_NAME", "primaryRegion", "PRIMARY_REGION");
            case "GcpAppEngine" ->
                Map.of("serviceName", "GAE_SERVICE", "projectId", "GOOGLE_CLOUD_PROJECT", "region", "GAE_REGION");
            case "GcpCloudRun" ->
                Map.of(
                        "serviceName",
                        "K_SERVICE",
                        "region",
                        "GOOGLE_CLOUD_REGION",
                        "projectId",
                        "GOOGLE_CLOUD_PROJECT");
            case "Heroku" -> Map.of("appName", "HEROKU_APP_NAME");
            case "Kubernetes" ->
                Map.of(
                        "serviceName",
                        "KUBERNETES_SERVICE_NAME",
                        "namespace",
                        "KUBERNETES_NAMESPACE",
                        "cluster",
                        "KUBERNETES_CLUSTER");
            case "Railway" -> Map.of("serviceName", "RAILWAY_SERVICE_NAME", "region", "RAILWAY_REGION");
            case "Render" -> Map.of("serviceName", "RENDER_SERVICE_NAME", "region", "RENDER_REGION");
            default -> throw new IllegalArgumentException("Unsupported platform annotation: " + annotation);
        };
    }
}
