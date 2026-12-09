package com.intellitransfer.transfer;

import java.time.Duration;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

@Component
class Secrets {
    private final String prefix;
    private final SecretsManagerClient aws;

    Secrets(@Value("${intellitransfer.secret-prefix}") String prefix, @Value("${intellitransfer.aws-region}") String region) {
        if (prefix.isBlank()) throw new IllegalStateException("A secret name prefix is required.");
        this.prefix = prefix;
        aws = SecretsManagerClient.builder().region(Region.of(region)).httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(15))).build();
    }

    void validate(String reference) {
        if (reference == null || reference.isBlank()) return;
        if (reference.matches("env:INTELLITRANSFER_SECRET_[A-Z0-9_]{1,100}")) return;
        if (reference.startsWith("aws:" + prefix) && reference.substring(4).matches("[A-Za-z0-9/_+=.@-]{1,200}")) return;
        throw new IllegalArgumentException("Choose an IntelliTransfer environment or Secrets Manager reference.");
    }

    String get(String reference) {
        validate(reference);
        if (reference == null || reference.isBlank()) throw new IllegalStateException("Required credential is missing.");
        String value = reference.startsWith("env:") ? System.getenv(reference.substring(4))
                : aws.getSecretValue(request -> request.secretId(reference.substring(4))).secretString();
        if (value == null || value.isBlank()) throw new IllegalStateException("Required credential is missing.");
        return value;
    }

    @PreDestroy
    void close() { aws.close(); }
}
