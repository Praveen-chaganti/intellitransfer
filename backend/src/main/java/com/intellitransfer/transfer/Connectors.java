package com.intellitransfer.transfer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.S3Exception;

import static com.intellitransfer.transfer.EndpointCatalog.Endpoint;

@Component
class Connectors {
    enum Presence { MATCH, MISSING, CONFLICT }
    static class Uncertain extends IOException { Uncertain() { super("Remote acknowledgment is unavailable. Reconcile before replay."); } }
    static class Conflict extends IOException { Conflict() { super("Remote object exists with a different checksum."); } }

    private final Storage storage;
    private final Secrets secrets;
    private final ObjectMapper json;

    Connectors(Storage storage, Secrets secrets, ObjectMapper json) {
        this.storage = storage;
        this.secrets = secrets;
        this.json = json;
    }

    void pull(Endpoint endpoint, String name, Path target) throws IOException, GeneralSecurityException {
        requireFilename(name);
        URI address = endpoint.target(false);
        switch (endpoint.protocol()) {
            case LOCAL -> {
                try (var stream = Files.newInputStream(local(address,name))) { Storage.copy(stream,target,storage.maxBytes); }
            }
            case S3 -> {
                try (var stream = storage.s3().getObject(request -> request.bucket(address.getHost()).key(remote(address,name,false)))) {
                    Storage.copy(stream,target,storage.maxBytes);
                }
            }
            case HTTPS -> pullHttps(endpoint,address,name,target);
            case SFTP -> sftp(endpoint,address,client -> {
                try (var stream = client.read(remote(address,name,true))) { Storage.copy(stream,target,storage.maxBytes); }
                return null;
            });
        }
    }

    Presence inspect(Endpoint endpoint, boolean test, String name, String digest) throws Exception {
        URI address = endpoint.target(test);
        return switch (endpoint.protocol()) {
            case LOCAL -> {
                Path target = local(address,name);
                yield !Files.exists(target) ? Presence.MISSING : compare(Storage.digest(target),digest);
            }
            case S3 -> {
                try {
                    var head = storage.s3().headObject(request -> request.bucket(address.getHost()).key(remote(address,name,false)));
                    yield compare(head.metadata().get("sha256"),digest);
                } catch (S3Exception exception) {
                    if (exception.statusCode() == 404) yield Presence.MISSING;
                    throw exception;
                }
            }
            case HTTPS -> httpPresence(endpoint,address,name,digest);
            case SFTP -> sftp(endpoint,address,client -> sftpPresence(client,remote(address,name,true),digest));
        };
    }

    void send(Endpoint endpoint, boolean test, String name, String digest, Path file, UUID delivery) throws Exception {
        URI address = endpoint.target(test);
        switch (endpoint.protocol()) {
            case LOCAL -> sendLocal(address,name,digest,file);
            case S3 -> {
                try {
                    storage.s3().putObject(request -> request.bucket(address.getHost()).key(remote(address,name,false))
                                    .ifNoneMatch("*").metadata(Map.of("sha256",digest))
                                    .checksumSHA256(Base64.getEncoder().encodeToString(java.util.HexFormat.of().parseHex(digest))),
                            RequestBody.fromFile(file));
                } catch (S3Exception exception) {
                    if (exception.statusCode() != 412) throw exception;
                    requireMatch(inspect(endpoint,test,name,digest));
                }
            }
            case HTTPS -> putHttps(endpoint,address,name,digest,file,delivery);
            case SFTP -> sftp(endpoint,address,client -> {
                String remote = remote(address,name,true);
                Presence presence = sftpPresence(client,remote,digest);
                if (presence == Presence.MATCH) return null;
                if (presence == Presence.CONFLICT) throw new Conflict();
                String scratch = remote.substring(0,remote.lastIndexOf('/') + 1) + ".intellitransfer-" + UUID.randomUUID() + ".part";
                try {
                    try (var out = client.write(scratch, SftpClient.OpenMode.Write,SftpClient.OpenMode.Create,SftpClient.OpenMode.Exclusive)) {
                        Files.copy(file,out);
                    }
                    client.rename(scratch,remote);
                } finally {
                    try { client.remove(scratch); } catch (SftpException ignored) { /* Rename normally removed the temporary file. */ }
                }
                requireMatch(sftpPresence(client,remote,digest));
                return null;
            });
        }
    }

    private void sendLocal(URI address, String name, String digest, Path file) throws IOException {
        Path target = local(address,name);
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "delivery-", ".tmp");
        try {
            Files.copy(file,temporary,StandardCopyOption.REPLACE_EXISTING);
            try { Files.createLink(target,temporary); }
            catch (java.nio.file.FileAlreadyExistsException exists) { requireMatch(compare(Storage.digest(target),digest)); }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    Path local(URI address, String name) {
        requireFilename(name);
        Path base = storage.localRoot().resolve("endpoints").resolve(address.getHost()).normalize();
        Path path = base.resolve(remote(address,name,false)).normalize();
        if (!path.startsWith(base)) throw new IllegalArgumentException("Invalid endpoint path.");
        return path;
    }

    private void pullHttps(Endpoint endpoint, URI address, String name, Path target) throws IOException, GeneralSecurityException {
        JsonNode credential = credential(endpoint);
        HttpsURLConnection connection = (HttpsURLConnection) child(address,name).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(7000);
        connection.setReadTimeout(25000);
        connection.setSSLSocketFactory(tls(credential).getSocketFactory());
        token(credential).ifPresent(token -> connection.setRequestProperty("Authorization","Bearer " + token));
        try {
            if (connection.getResponseCode() != 200) throw new IOException("Source endpoint did not return a file.");
            try (var input = connection.getInputStream()) { Storage.copy(input,target,storage.maxBytes); }
        } finally {
            connection.disconnect();
        }
    }

    private Presence httpPresence(Endpoint endpoint, URI address, String name, String digest) throws Exception {
        JsonNode credential = credential(endpoint);
        var result = client(credential).send(request(address,name,credential)
                .method("HEAD",HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());
        if (result.statusCode() == 404) return Presence.MISSING;
        if (result.statusCode() != 200) throw new Uncertain();
        return compare(result.headers().firstValue("X-Content-SHA256").orElse(null),digest);
    }

    private void putHttps(Endpoint endpoint, URI address, String name, String digest, Path file, UUID delivery) throws Exception {
        JsonNode credential = credential(endpoint);
        var result = client(credential).send(request(address,name,credential)
                .header("Content-Type","application/octet-stream").header("If-None-Match","*")
                .header("Idempotency-Key",delivery.toString()).header("X-Content-SHA256",digest)
                .PUT(HttpRequest.BodyPublishers.ofFile(file)).build(),HttpResponse.BodyHandlers.discarding());
        if (result.statusCode() >= 200 && result.statusCode() < 300
                && digest.equalsIgnoreCase(result.headers().firstValue("X-Content-SHA256").orElse(""))) return;
        if (result.statusCode() >= 400 && result.statusCode() < 500 && result.statusCode() != 409
                && result.statusCode() != 408 && result.statusCode() != 412 && result.statusCode() != 429) {
            throw new IOException("HTTPS destination rejected the delivery.");
        }
        requireMatch(httpPresence(endpoint,address,name,digest));
    }

    private static HttpRequest.Builder request(URI address, String name, JsonNode credential) {
        var request = HttpRequest.newBuilder(child(address,name)).timeout(Duration.ofSeconds(55));
        token(credential).ifPresent(value -> request.header("Authorization","Bearer " + value));
        return request;
    }

    private static Optional<String> token(JsonNode credential) {
        return Optional.of(credential.path("bearer").asText("")).filter(value -> !value.isBlank());
    }

    private static HttpClient client(JsonNode credential) throws GeneralSecurityException, IOException {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(7))
                .sslContext(tls(credential)).build();
    }

    private static SSLContext tls(JsonNode credential) throws GeneralSecurityException, IOException {
        if (!credential.hasNonNull("pkcs12")) return SSLContext.getDefault();
        var store = KeyStore.getInstance("PKCS12");
        char[] passphrase = credential.path("passphrase").asText("").toCharArray();
        try {
            store.load(new ByteArrayInputStream(Base64.getDecoder().decode(credential.get("pkcs12").asText())),passphrase);
            var manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            manager.init(store,passphrase);
            var tls = SSLContext.getInstance("TLS");
            tls.init(manager.getKeyManagers(),null,null);
            return tls;
        } finally {
            java.util.Arrays.fill(passphrase,'\0');
        }
    }

    private Presence sftpPresence(SftpClient client, String path, String digest) throws IOException {
        try (var in = client.read(path)) {
            return compare(Storage.digest(in,storage.maxBytes + 1024 * 1024),digest);
        } catch (SftpException error) {
            if (error.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE
                    || error.getStatus() == SftpConstants.SSH_FX_NO_SUCH_PATH) return Presence.MISSING;
            throw error;
        }
    }

    private <T> T sftp(Endpoint endpoint, URI address, SftpAction<T> action) throws IOException, GeneralSecurityException {
        JsonNode secret = credential(endpoint);
        String username = secret.path("username").asText();
        if (username.isBlank() || !secret.hasNonNull("privateKey")) throw new IOException("SFTP identity is missing.");
        try (SshClient ssh = SshClient.setUpDefaultClient()) {
            ssh.setServerKeyVerifier((session,remote,key) -> KeyUtils.getFingerPrint(key).equals(endpoint.hostFingerprint()));
            ssh.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
            ssh.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
            ssh.setAgentFactory(null);
            CoreModuleProperties.IDLE_TIMEOUT.set(ssh,Duration.ofSeconds(35));
            ssh.start();
            try (var session = ssh.connect(username,address.getHost(),address.getPort() < 0 ? 22 : address.getPort())
                    .verify(Duration.ofSeconds(12)).getSession()) {
                for (var key : SecurityUtils.loadKeyPairIdentities(session,NamedResource.ofName("endpoint-identity"),
                        new ByteArrayInputStream(secret.get("privateKey").asText().getBytes(StandardCharsets.UTF_8)),
                        FilePasswordProvider.of(secret.path("passphrase").asText("")))) session.addPublicKeyIdentity(key);
                session.auth().verify(Duration.ofSeconds(12));
                try (var client = SftpClientFactory.instance().createSftpClient(session)) { return action.run(client); }
            }
        }
    }

    private JsonNode credential(Endpoint endpoint) throws IOException {
        return endpoint.credentialRef() == null || endpoint.credentialRef().isBlank() ? json.createObjectNode()
                : json.readTree(secrets.get(endpoint.credentialRef()));
    }

    private static void requireMatch(Presence presence) throws IOException {
        if (presence == Presence.CONFLICT) throw new Conflict();
        if (presence == Presence.MISSING) throw new Uncertain();
    }

    private static Presence compare(String remote, String expected) {
        return remote != null && remote.equalsIgnoreCase(expected) ? Presence.MATCH : Presence.CONFLICT;
    }

    private static URI child(URI address, String name) { return URI.create(address + "/" + name); }

    private static String remote(URI address, String name, boolean absolute) {
        String prefix = address.getPath().replaceFirst("^/","");
        return (absolute ? "/" : "") + (prefix.isBlank() ? "" : prefix + "/") + name;
    }

    static void requireFilename(String name) {
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,239}") || name.contains("..")) {
            throw new IllegalArgumentException("Use a filename containing letters, numbers, dots, dashes, or underscores.");
        }
    }

    private interface SftpAction<T> { T run(SftpClient client) throws IOException; }
}
