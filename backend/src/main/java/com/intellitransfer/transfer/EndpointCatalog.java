package com.intellitransfer.transfer;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.intellitransfer.security.Access;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EndpointCatalog {
    enum Protocol { LOCAL, HTTPS, S3, SFTP }
    record Endpoint(UUID id, UUID participantId, String name, Protocol protocol, String address, String testAddress,
                    String credentialRef, String hostFingerprint) {
        URI target(boolean test) { return URI.create(test ? testAddress : address); }
    }
    record View(UUID id, UUID participantId, String name, Protocol protocol, String type, String participantName,
                String address, String testAddress) {}
    record NewEndpoint(UUID participantId, String name, Protocol protocol, String address, String testAddress,
                       String credentialRef, String hostFingerprint) {}
    private final boolean local;
    private final Set<String> hosts;
    private final JdbcClient jdbc;
    private final Access access;
    private final Secrets secrets;
    private final Events events;

    EndpointCatalog(@Value("${intellitransfer.local}") boolean local,
                    @Value("${intellitransfer.connector-hosts}") String allowedHosts,
                    JdbcClient jdbc, Access access, Secrets secrets, Events events) {
        this.local = local;
        hosts = Arrays.stream(allowedHosts.split(",")).map(String::strip).filter(host -> !host.isEmpty())
                .map(host -> host.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
        this.jdbc = jdbc;
        this.access = access;
        this.secrets = secrets;
        this.events = events;
    }

    Endpoint get(UUID id) {
        Endpoint endpoint = jdbc.sql("SELECT * FROM endpoint WHERE id=:id").param("id",id).query(Endpoint.class).optional()
                .orElseThrow(Access::notFound);
        try {
            address(endpoint.protocol(),endpoint.address());
            address(endpoint.protocol(),endpoint.testAddress());
        } catch (IllegalArgumentException error) {
            throw Access.conflict("This endpoint is outside the configured connector policy.");
        }
        return endpoint;
    }

    public List<String> destinationNames(List<UUID> ids, TransferDirection direction) {
        return ids.stream().map(id -> {
            var endpoint = get(id);
            if (direction != null) direction.requireDestination(access.participant(endpoint.participantId()).type());
            return endpoint.name();
        }).toList();
    }

    List<View> list(Authentication actor) {
        access.requireAny(actor, "ADMIN","OWNER","OPERATOR","VIEWER");
        return jdbc.sql("""
                SELECT e.id,e.participant_id,e.name,e.protocol,p.type,p.name AS participant_name,e.address,e.test_address FROM endpoint e
                JOIN participant p ON p.id=e.participant_id ORDER BY e.name,e.id LIMIT 500
                """).query(View.class).list();
    }

    @Transactional
    public View create(Authentication actor, NewEndpoint input) {
        access.requireAny(actor,"ADMIN");
        if (input.participantId() == null || input.protocol() == null || input.name() == null || input.name().isBlank()
                || input.name().length() > 160 || input.address() == null || input.testAddress() == null) {
            throw Access.invalid("Provide an endpoint name, participant, protocol and both addresses.");
        }
        var participant = access.participant(input.participantId());
        String production;
        String test;
        try {
            production = address(input.protocol(), input.address());
            test = address(input.protocol(), input.testAddress());
            if (production.equals(test) || overlaps(production,test)) throw new IllegalArgumentException("Use separate production and test namespaces.");
            secrets.validate(input.credentialRef());
            if (input.protocol() == Protocol.SFTP && (input.credentialRef() == null || input.credentialRef().isBlank()
                    || input.hostFingerprint() == null || !input.hostFingerprint().matches("SHA256:[A-Za-z0-9+/]{43}"))) {
                throw new IllegalArgumentException("SFTP requires an SSH credential and a pinned SHA256 host fingerprint.");
            }
            if (input.protocol() == Protocol.LOCAL && (!participant.type().equals("Internal") || !local)) {
                throw new IllegalArgumentException("Local endpoints are only available for local internal participants.");
            }
        } catch (IllegalArgumentException error) {
            throw Access.invalid(error.getMessage());
        }
        jdbc.sql("LOCK TABLE endpoint IN SHARE ROW EXCLUSIVE MODE").update();
        for (Endpoint existing : jdbc.sql("SELECT * FROM endpoint").query(Endpoint.class).list()) {
            if (production.equals(existing.testAddress()) || test.equals(existing.address())
                    || overlaps(production,existing.testAddress()) || overlaps(test,existing.address())) {
                throw Access.conflict("A production namespace overlaps a registered test namespace.");
            }
        }
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("""
                    INSERT INTO endpoint(id,participant_id,name,protocol,address,test_address,credential_ref,host_fingerprint)
                    VALUES (:id,:participant,:name,:protocol,:address,:test,:credential,:host)
                    """).param("id",id).param("participant",participant.id()).param("name",input.name().strip())
                    .param("protocol",input.protocol().name()).param("address",production).param("test",test)
                    .param("credential",input.credentialRef()).param("host",input.hostFingerprint()).update();
        } catch (DataIntegrityViolationException error) {
            throw Access.conflict("An endpoint with this name already exists for the participant.");
        }
        events.audit(actor.getName(),"ENDPOINT_CREATED",participant.id(),id,input.protocol().name());
        String participantName = jdbc.sql("SELECT name FROM participant WHERE id=:id")
                .param("id",participant.id()).query(String.class).single();
        return new View(id,participant.id(),input.name().strip(),input.protocol(),participant.type(),participantName,production,test);
    }

    private static boolean overlaps(String left, String right) {
        return left.startsWith(right + "/") || right.startsWith(left + "/");
    }

    private String address(Protocol protocol, String input) {
        if (protocol == Protocol.LOCAL && !local) throw new IllegalArgumentException("Local endpoints require local mode.");
        if (input.length() > 750 || input.contains("%") || input.contains("\\") || input.contains("..")) {
            throw new IllegalArgumentException("Use a canonical address without encoded or relative path components.");
        }
        URI uri = URI.create(input.strip().replaceAll("/+$",""));
        if (!protocol.name().equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("The address must match the protocol and contain no embedded credentials or query.");
        }
        if (uri.getPath().contains("//") || !uri.getPath().equals(uri.normalize().getPath())) {
            throw new IllegalArgumentException("Use an endpoint path without duplicate or relative segments.");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if ((protocol == Protocol.HTTPS || protocol == Protocol.SFTP) && !hosts.contains(host)) {
            throw new IllegalArgumentException("The connector host is outside the configured allowlist.");
        }
        if ((protocol == Protocol.S3 || protocol == Protocol.LOCAL) && uri.getPort() != -1) {
            throw new IllegalArgumentException("This connector does not accept a port.");
        }
        if (uri.getPort() == 0 || uri.getPort() > 65535) throw new IllegalArgumentException("Invalid endpoint port.");
        int port = uri.getPort();
        if (protocol == Protocol.HTTPS && port == 443 || protocol == Protocol.SFTP && port == 22) port = -1;
        return protocol.name().toLowerCase(Locale.ROOT) + "://" + host + (port < 0 ? "" : ":" + port) + uri.getPath();
    }
}
