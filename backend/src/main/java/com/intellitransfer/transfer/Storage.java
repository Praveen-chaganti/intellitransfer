package com.intellitransfer.transfer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

@Component
class Storage implements AutoCloseable {
    private final Path localRoot;
    private final String bucket;
    private final String kmsKey;
    private final S3Client s3;
    final long maxBytes;

    Storage(@Value("${intellitransfer.local}") boolean local,
            @Value("${intellitransfer.storage-root}") String root,
            @Value("${intellitransfer.storage-bucket}") String bucket,
            @Value("${intellitransfer.storage-kms-key}") String kmsKey,
            @Value("${intellitransfer.aws-region}") String region,
            @Value("${intellitransfer.s3-test-url}") String s3TestUrl,
            @Value("${intellitransfer.max-bytes}") long maxBytes) throws IOException {
        if (!local && (bucket.isBlank() || kmsKey.isBlank())) throw new IllegalStateException("Production storage requires an S3 bucket and KMS key.");
        if (maxBytes < 1024 || maxBytes > 536870912) throw new IllegalStateException("File limit must be between 1 KiB and 512 MiB.");
        this.maxBytes = maxBytes;
        this.bucket = bucket;
        this.kmsKey = kmsKey;
        localRoot = Path.of(root).toAbsolutePath().normalize();
        if (bucket.isBlank()) Files.createDirectories(localRoot.resolve("blobs"));
        var builder = S3Client.builder().region(Region.of(region)).httpClientBuilder(UrlConnectionHttpClient.builder()
                .connectionTimeout(Duration.ofSeconds(6)).socketTimeout(Duration.ofSeconds(45)))
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(85)));
        if (!s3TestUrl.isBlank()) {
            if (!local) throw new IllegalStateException("S3 test URLs are only available in local mode.");
            var testUrl = java.net.URI.create(s3TestUrl);
            if (!"127.0.0.1".equals(testUrl.getHost())) throw new IllegalStateException("Use a loopback S3 test URL.");
            builder.endpointOverride(testUrl).forcePathStyle(true);
        }
        s3 = builder.build();
    }

    Path localRoot() { return localRoot; }
    S3Client s3() { return s3; }

    String save(Path file) throws IOException {
        String key = UUID.randomUUID().toString();
        if (bucket.isBlank()) {
            Path directory = localRoot.resolve("blobs");
            Path temporary = Files.createTempFile(directory, "writing-", ".tmp");
            try {
                Files.copy(file, temporary, StandardCopyOption.REPLACE_EXISTING);
                Files.move(temporary, directory.resolve(key), StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } else {
            s3.putObject(builder -> builder.bucket(bucket).key("blobs/" + key)
                    .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(kmsKey),
                    RequestBody.fromFile(file));
        }
        return key;
    }

    void load(String key, Path target) throws IOException {
        UUID.fromString(key);
        try (InputStream input = bucket.isBlank() ? Files.newInputStream(localRoot.resolve("blobs").resolve(key))
                : s3.getObject(builder -> builder.bucket(bucket).key("blobs/" + key))) {
            copy(input,target,maxBytes + 1024 * 1024);
        }
    }

    void remove(String key) throws IOException {
        if (key == null) return;
        UUID.fromString(key);
        if (bucket.isBlank()) Files.deleteIfExists(localRoot.resolve("blobs").resolve(key));
        else s3.deleteObject(builder -> builder.bucket(bucket).key("blobs/" + key));
    }

    static Path temporary() throws IOException { return Files.createTempFile("intellitransfer-", ".tmp"); }

    static String copy(InputStream input, Path target, long limit) throws IOException {
        var sha = hash();
        try (var output = Files.newOutputStream(target, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[65536];
            long total = 0;
            for (int read; (read = input.read(buffer)) != -1; ) {
                total += read;
                if (total > limit) throw new TooLarge();
                sha.update(buffer,0,read);
                output.write(buffer,0,read);
            }
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    static String digest(InputStream input, long maxBytes) throws IOException {
        var hash = hash();
        var digest = new DigestInputStream(input,hash);
        byte[] buffer = new byte[65536];
        long total = 0;
        for (int read; (read = digest.read(buffer)) != -1; ) {
            total += read;
            if (total > maxBytes) throw new TooLarge();
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    static String digest(Path path) throws IOException {
        try (var stream = Files.newInputStream(path)) { return digest(stream,Long.MAX_VALUE); }
    }

    private static MessageDigest hash() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static class TooLarge extends IOException {
        TooLarge() { super("File exceeds the configured size limit."); }
    }

    @Override
    @PreDestroy
    public void close() { s3.close(); }
}
