package com.intellitransfer.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConnectorTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void sftpChecksPinnedHostAndReconcilesExistingFile() throws Exception {
        Path serverRoot = Files.createDirectory(root.resolve("server"));
        for (String path : List.of("live","test")) Files.createDirectory(serverRoot.resolve(path));
        var keyGenerator = KeyPairGenerator.getInstance("RSA");
        keyGenerator.initialize(2048);
        var identity = keyGenerator.generateKeyPair();
        String pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64,new byte[]{'\n'})
                .encodeToString(identity.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
        var secrets = mock(Secrets.class);
        when(secrets.get("ssh")).thenReturn(json.writeValueAsString(Map.of("username","qa","privateKey",pem)));

        try (var server = SshServer.setUpDefaultServer(); var storage = local()) {
            server.setHost("127.0.0.1");
            server.setPort(0);
            var hostKeys = new SimpleGeneratorHostKeyProvider(root.resolve("server-key"));
            hostKeys.setAlgorithm("RSA");
            hostKeys.setKeySize(2048);
            server.setKeyPairProvider(hostKeys);
            server.setPublickeyAuthenticator((username,key,session) -> "qa".equals(username) && KeyUtils.compareKeys(identity.getPublic(),key));
            server.setSubsystemFactories(List.of(new SftpSubsystemFactory.Builder().build()));
            server.setFileSystemFactory(new VirtualFileSystemFactory(serverRoot));
            server.start();
            String pin = KeyUtils.getFingerPrint(hostKeys.loadKeys(null).iterator().next().getPublic());
            String address = "sftp://127.0.0.1:" + server.getPort();
            var endpoint = endpoint(EndpointCatalog.Protocol.SFTP,address,"ssh",pin);
            var transport = new Connectors(storage,secrets,json);
            Path payload = Files.writeString(root.resolve("payload"),"file exchange contents");
            String digest = Storage.digest(payload);
            transport.send(endpoint,true,"sample.txt",digest,payload,UUID.randomUUID());
            transport.send(endpoint,true,"sample.txt",digest,payload,UUID.randomUUID());
            assertThat(transport.inspect(endpoint,true,"sample.txt",digest)).isEqualTo(Connectors.Presence.MATCH);
            assertThat(transport.inspect(endpoint,true,"sample.txt","other")).isEqualTo(Connectors.Presence.CONFLICT);
            assertThat(Files.exists(serverRoot.resolve("live/sample.txt"))).isFalse();
            Files.copy(payload,serverRoot.resolve("live/input.txt"));
            Path pulled = Files.createFile(root.resolve("pulled"));
            transport.pull(endpoint,"input.txt",pulled);
            assertThat(Files.readString(pulled)).isEqualTo(Files.readString(payload));
            var wrong = endpoint(EndpointCatalog.Protocol.SFTP,address,"ssh","SHA256:incorrect");
            assertThatThrownBy(() -> transport.inspect(wrong,true,"sample.txt",digest)).isInstanceOf(Exception.class);
        }
    }

    @Test
    void httpsRequiresATrustedPeerAndMatchingReceipt() throws Exception {
        var keyGenerator = KeyPairGenerator.getInstance("RSA");
        keyGenerator.initialize(2048);
        var pair = keyGenerator.generateKeyPair();
        var issuer = new X500Name("CN=localhost");
        var builder = new JcaX509v3CertificateBuilder(issuer,new java.math.BigInteger("1"),
                Date.from(Instant.now().minusSeconds(60)),Date.from(Instant.now().plusSeconds(3600)),issuer,pair.getPublic());
        builder.addExtension(Extension.subjectAlternativeName,false,new GeneralNames(new GeneralName(GeneralName.iPAddress,"127.0.0.1")));
        var certificate = new JcaX509CertificateConverter().getCertificate(builder.build(
                new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate())));
        char[] password = "test-context-password".toCharArray();
        var keys = KeyStore.getInstance("PKCS12");
        keys.load(null,null);
        keys.setKeyEntry("server",pair.getPrivate(),password,new X509Certificate[]{certificate});
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys,password);
        var trust = KeyStore.getInstance("PKCS12");
        trust.load(null,null);
        trust.setCertificateEntry("server",certificate);
        var verifiers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        verifiers.init(trust);
        var context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(),verifiers.getTrustManagers(),new SecureRandom());

        var previous = SSLContext.getDefault();
        var server = HttpsServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var objects = new ConcurrentHashMap<String,String>();
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        server.createContext("/",exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if (!"Bearer test-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401,-1);
                    return;
                }
                if ("PUT".equals(exchange.getRequestMethod())) {
                    String digest = Storage.digest(exchange.getRequestBody(),4096);
                    assertThat(exchange.getRequestHeaders().getFirst("If-None-Match")).isEqualTo("*");
                    int status = objects.putIfAbsent(path,digest) == null ? 201 : 412;
                    exchange.getResponseHeaders().set("X-Content-SHA256",objects.get(path));
                    exchange.sendResponseHeaders(status,-1);
                } else {
                    String digest = objects.get(path);
                    if (digest != null) exchange.getResponseHeaders().set("X-Content-SHA256",digest);
                    exchange.sendResponseHeaders(digest == null ? 404 : 200,-1);
                }
            }
        });
        server.start();
        try (var storage = local()) {
            var secrets = mock(Secrets.class);
            when(secrets.get("tls")).thenReturn("{\"bearer\":\"test-token\"}");
            var transport = new Connectors(storage,secrets,json);
            var endpoint = endpoint(EndpointCatalog.Protocol.HTTPS,"https://127.0.0.1:" + server.getAddress().getPort(),"tls",null);
            Path payload = Files.writeString(root.resolve("payload"),"TLS verified sample");
            String digest = Storage.digest(payload);
            assertThatThrownBy(() -> transport.inspect(endpoint,true,"receipt.txt",digest)).isInstanceOf(Exception.class);
            SSLContext.setDefault(context);
            transport.send(endpoint,true,"receipt.txt",digest,payload,UUID.randomUUID());
            transport.send(endpoint,true,"receipt.txt",digest,payload,UUID.randomUUID());
            assertThat(transport.inspect(endpoint,true,"receipt.txt",digest)).isEqualTo(Connectors.Presence.MATCH);
            assertThat(transport.inspect(endpoint,false,"receipt.txt",digest)).isEqualTo(Connectors.Presence.MISSING);
            assertThat(transport.inspect(endpoint,true,"receipt.txt","other")).isEqualTo(Connectors.Presence.CONFLICT);
        } finally {
            server.stop(0);
            SSLContext.setDefault(previous);
        }
    }

    private Storage local() throws Exception { return new Storage(true,root.toString(),"","","us-east-1","",1048576); }

    private static EndpointCatalog.Endpoint endpoint(EndpointCatalog.Protocol protocol,String address,String secret,String pin) {
        return new EndpointCatalog.Endpoint(UUID.randomUUID(),UUID.randomUUID(),"Test",protocol,address + "/live",address + "/test",secret,pin);
    }
}
