package com.intellitransfer.transfer;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intellitransfer.schema.FileSchema;
import com.intellitransfer.security.Access;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Contracts {
    record Id(UUID registrationId, int version) {}
    private record VersionHead(int currentVersion, TransferDirection direction) {}
    record Route(UUID endpointId, UUID encryptionKey, UUID signingKey, String approvedBy, String filenamePattern) {}
    record Setup(FileSchema schema, String businessPurpose, int retentionDays, UUID sourceEndpoint, String sourceName,
                 Integer intervalMinutes, UUID inboundKey, UUID senderKey, boolean denySensitive, List<Route> routes) {}
    record Contract(UUID registrationId, int version, FileSchema schema, String businessPurpose, int retentionDays,
                    UUID sourceEndpoint, String sourceName, Integer intervalMinutes, UUID inboundKey,
                    UUID senderKey, boolean denySensitive, OffsetDateTime publishedAt, List<Route> routes) {
        Id id() { return new Id(registrationId,version); }
    }
    record Approval(UUID registrationId, int version, UUID endpointId, String registrationName, String endpointName) {}
    private record Row(UUID registrationId, int version, String schema, String businessPurpose, int retentionDays,
                       UUID sourceEndpoint, String sourceName, Integer intervalMinutes, UUID inboundKey,
                       UUID senderKey, boolean denySensitive, OffsetDateTime publishedAt) {}

    private final JdbcClient jdbc;
    private final Access access;
    private final EndpointCatalog endpoints;
    private final KeyCatalog keys;
    private final Events events;
    private final ObjectMapper json;

    Contracts(JdbcClient jdbc, Access access, EndpointCatalog endpoints, KeyCatalog keys, Events events, ObjectMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.endpoints = endpoints;
        this.keys = keys;
        this.events = events;
        this.json = json;
    }

    Contract get(Authentication actor, Id id) {
        access.readRegistration(actor,id.registrationId());
        return get(id);
    }

    Contract active(UUID registration) {
        Integer version = jdbc.sql("SELECT active_version FROM file_registration WHERE id=:id AND active_version IS NOT NULL")
                .param("id",registration).query(Integer.class).optional()
                .orElseThrow(() -> Access.conflict("This registration has no active transfer contract."));
        return get(new Id(registration,version));
    }

    Contract get(Id id) {
        Row row = jdbc.sql("""
                SELECT registration_id,version,schema::text AS schema,business_purpose,retention_days,source_endpoint,
                       source_name,interval_minutes,inbound_key,sender_key,deny_sensitive,published_at
                FROM transfer_contract WHERE registration_id=:id AND version=:version
                """).param("id",id.registrationId()).param("version",id.version()).query(Row.class).optional()
                .orElseThrow(Access::notFound);
        var routes = jdbc.sql("""
                SELECT endpoint_id,encryption_key,signing_key,approved_by,filename_pattern FROM contract_route
                WHERE registration_id=:id AND version=:version ORDER BY endpoint_id
                """).param("id",id.registrationId()).param("version",id.version()).query(Route.class).list();
        try {
            return new Contract(row.registrationId(),row.version(),json.readValue(row.schema(),FileSchema.class),
                    row.businessPurpose(),row.retentionDays(),row.sourceEndpoint(),row.sourceName(),row.intervalMinutes(),
                    row.inboundKey(),row.senderKey(),row.denySensitive(),row.publishedAt(),routes);
        } catch (IOException error) {
            throw new IllegalStateException("Stored contract schema is invalid.",error);
        }
    }

    @Transactional
    public Contract configure(Authentication actor, Id id, Setup input) throws IOException {
        var source = access.ownRegistration(actor,id.registrationId());
        if (input.schema() == null || input.businessPurpose() == null || input.businessPurpose().isBlank()
                || input.businessPurpose().length() > 500 || input.retentionDays() < 1 || input.retentionDays() > 3650
                || input.routes() == null || input.routes().isEmpty() || input.routes().size() > 32) {
            throw Access.invalid("Provide an approved schema, purpose, retention and between 1 and 32 destinations.");
        }
        try {
            input.schema().check();
            if (input.sourceEndpoint() != null) Connectors.requireFilename(input.sourceName());
        } catch (IllegalArgumentException error) {
            throw Access.invalid(error.getMessage());
        }
        var head = lock(id.registrationId());
        if (head.currentVersion() != id.version()) throw Access.conflict("Configure the latest draft version.");
        if (head.direction() != null) head.direction().requireSource(source.type());
        if (input.sourceEndpoint() == null && (input.sourceName() != null || input.intervalMinutes() != null)
                || input.intervalMinutes() != null && (input.intervalMinutes() < 5 || input.intervalMinutes() > 525600)
                || input.sourceEndpoint() != null && !endpoints.get(input.sourceEndpoint()).participantId().equals(source.id())) {
            throw Access.invalid("A pull schedule needs a source endpoint owned by the source participant and a valid interval.");
        }
        if (source.type().equals("External") && input.inboundKey() == null) {
            throw Access.invalid("External sources require an inbound OpenPGP key.");
        }
        if (input.senderKey() != null && input.inboundKey() == null) throw Access.invalid("Signature verification requires an encrypted inbound file.");
        keys.usable(input.inboundKey(),source.id(),KeyCatalog.Purpose.INBOUND,true);
        keys.usable(input.senderKey(),source.id(),KeyCatalog.Purpose.VERIFY,true);

        var destinations = new HashSet<UUID>();
        for (Route route : input.routes()) {
            if (route == null || route.endpointId() == null || !destinations.add(route.endpointId())
                    || route.endpointId().equals(input.sourceEndpoint())) throw Access.invalid("Choose distinct destinations.");
            var endpoint = endpoints.get(route.endpointId());
            var owner = access.participant(endpoint.participantId());
            if (head.direction() != null) head.direction().requireDestination(owner.type());
            if (owner.type().equals("External") && route.encryptionKey() == null) {
                throw Access.invalid("Each external destination requires a recipient OpenPGP key.");
            }
            if (route.signingKey() != null && route.encryptionKey() == null) {
                throw Access.invalid("Signing requires a recipient OpenPGP encryption key.");
            }
            keys.usable(route.encryptionKey(),owner.id(),KeyCatalog.Purpose.OUTBOUND,true);
            keys.usable(route.signingKey(),source.id(),KeyCatalog.Purpose.SIGN,true);
            try {
                DestinationFilename.validate(DestinationFilename.normalize(route.filenamePattern()), route.encryptionKey() != null);
            } catch (IllegalArgumentException error) {
                throw Access.invalid(endpoint.name() + ": " + error.getMessage());
            }
        }
        int written = jdbc.sql("""
                INSERT INTO transfer_contract(registration_id,version,schema,business_purpose,retention_days,source_endpoint,
                    source_name,interval_minutes,inbound_key,sender_key,deny_sensitive)
                VALUES(:id,:version,CAST(:schema AS jsonb),:purpose,:days,:source,:filename,:interval,:inbound,:sender,:dlp)
                ON CONFLICT DO NOTHING
                """).param("id",id.registrationId()).param("version",id.version())
                .param("schema",json.writeValueAsString(input.schema())).param("purpose",input.businessPurpose().strip())
                .param("days",input.retentionDays()).param("source",input.sourceEndpoint()).param("filename",input.sourceName())
                .param("interval",input.intervalMinutes()).param("inbound",input.inboundKey()).param("sender",input.senderKey())
                .param("dlp",input.denySensitive()).update();
        if (written == 0) throw Access.conflict("This configuration is locked. Create a new registration version to change it.");
        for (Route route : input.routes()) {
            var destination = access.participant(endpoints.get(route.endpointId()).participantId());
            boolean autoApprove = destination.type().equals("Internal") && access.owns(actor,destination);
            jdbc.sql("""
                    INSERT INTO contract_route(registration_id,version,endpoint_id,encryption_key,signing_key,approved_by,filename_pattern)
                    VALUES(:id,:version,:endpoint,:encryption,:signing,:approved,:pattern)
                    """).param("id",id.registrationId()).param("version",id.version()).param("endpoint",route.endpointId())
                    .param("encryption",route.encryptionKey()).param("signing",route.signingKey())
                    .param("approved",autoApprove ? actor.getName() : null)
                    .param("pattern",DestinationFilename.normalize(route.filenamePattern())).update();
            if (!autoApprove) events.notify(destination.id(),"APPROVAL:" + id + ":" + route.endpointId(),
                    "A file route requires your approval under Operations → Tests & approvals.");
        }
        events.audit(actor.getName(),"CONTRACT_CONFIGURED",source.id(),id.registrationId(),"Owner approved schema for version " + id.version() + ".");
        return get(id);
    }

    List<Approval> approvals(Authentication actor) {
        access.requireAny(actor,"ADMIN","OWNER");
        return jdbc.sql("""
                SELECT r.registration_id,r.version,r.endpoint_id,v.name AS registration_name,e.name AS endpoint_name
                FROM contract_route r JOIN endpoint e ON e.id=r.endpoint_id
                JOIN participant p ON p.id=e.participant_id
                JOIN file_registration_version v ON v.registration_id=r.registration_id AND v.version=r.version
                WHERE r.approved_by IS NULL AND (:admin OR p.owner_subject=:actor)
                ORDER BY v.name,r.version LIMIT 250
                """).param("admin",access.has(actor,"ADMIN")).param("actor",actor.getName()).query(Approval.class).list();
    }

    @Transactional
    public void approve(Authentication actor, Id id, UUID endpoint) {
        var destination = access.participant(endpoints.get(endpoint).participantId());
        access.requireOwn(actor,destination);
        if (jdbc.sql("""
                UPDATE contract_route SET approved_by=:actor
                WHERE registration_id=:id AND version=:version AND endpoint_id=:endpoint AND approved_by IS NULL
                """).param("id",id.registrationId()).param("version",id.version()).param("endpoint",endpoint)
                .param("actor",actor.getName()).update() == 0) throw Access.notFound();
        events.audit(actor.getName(),"ROUTE_APPROVED",destination.id(),id.registrationId(),"Destination " + endpoint + " approved.");
    }

    @Transactional
    public Contract publish(Authentication actor, Id id) {
        var source = access.ownRegistration(actor,id.registrationId());
        int latest = lock(id.registrationId()).currentVersion();
        if (latest != id.version()) {
            throw Access.conflict("Version " + id.version() + " is out of date. Open version " + latest + " in File setup → Files.");
        }
        Contract contract = get(id);
        if (contract.publishedAt() != null) {
            throw Access.conflict("Version " + id.version() + " has already been activated. Check its current status in Files.");
        }
        requireApprovals(contract);
        keys.usable(contract.inboundKey(),source.id(),KeyCatalog.Purpose.INBOUND,false);
        keys.usable(contract.senderKey(),source.id(),KeyCatalog.Purpose.VERIFY,false);
        for (Route route : contract.routes()) {
            keys.usable(route.encryptionKey(),endpoints.get(route.endpointId()).participantId(),KeyCatalog.Purpose.OUTBOUND,false);
            keys.usable(route.signingKey(),source.id(),KeyCatalog.Purpose.SIGN,false);
        }
        if (!passed(id, contract.inboundKey() != null)) {
            throw Access.conflict("Complete a successful isolated test and obtain required destination acknowledgments.");
        }
        jdbc.sql("""
                UPDATE transfer_contract SET published_at=now(),next_run=CASE WHEN interval_minutes IS NULL THEN NULL
                    ELSE now() + interval_minutes * interval '1 minute' END WHERE registration_id=:id AND version=:version
                """).param("id",id.registrationId()).param("version",id.version()).update();
        jdbc.sql("UPDATE file_registration SET active_version=:version WHERE id=:id")
                .param("id",id.registrationId()).param("version",id.version()).update();
        events.audit(actor.getName(),"CONTRACT_PUBLISHED",source.id(),id.registrationId(),"Version " + id.version() + " activated.");
        return get(id);
    }

    @Transactional
    public void pause(Authentication actor, UUID registration) {
        var source = access.ownRegistration(actor,registration);
        jdbc.sql("UPDATE file_registration SET active_version=NULL WHERE id=:id").param("id",registration).update();
        events.audit(actor.getName(),"CONTRACT_PAUSED",source.id(),registration,"New intake paused.");
    }

    @Transactional
    public Contract resume(Authentication actor, Id id) {
        var source = access.ownRegistration(actor,id.registrationId());
        lock(id.registrationId());
        var contract = get(id);
        if (contract.publishedAt() == null) throw Access.conflict("Publish the version before resuming intake.");
        keys.usable(contract.inboundKey(),source.id(),KeyCatalog.Purpose.INBOUND,false);
        keys.usable(contract.senderKey(),source.id(),KeyCatalog.Purpose.VERIFY,false);
        for (Route route : contract.routes()) {
            keys.usable(route.encryptionKey(),endpoints.get(route.endpointId()).participantId(),KeyCatalog.Purpose.OUTBOUND,false);
            keys.usable(route.signingKey(),source.id(),KeyCatalog.Purpose.SIGN,false);
        }
        jdbc.sql("UPDATE file_registration SET active_version=:version WHERE id=:id AND active_version IS NULL")
                .param("id",id.registrationId()).param("version",id.version()).update();
        events.audit(actor.getName(),"CONTRACT_RESUMED",source.id(),id.registrationId(),"Intake resumed.");
        return contract;
    }

    private boolean passed(Id id, boolean encryptedIntake) {
        return jdbc.sql("""
                SELECT EXISTS(
                  SELECT 1 FROM file_run r WHERE r.registration_id=:id AND r.version=:version AND r.mode='TEST'
                  AND r.state='READY' AND r.expires_at>now() AND (NOT :encrypted OR r.request_key LIKE 'inbound:%')
                  AND EXISTS(SELECT 1 FROM delivery WHERE run_id=r.id)
                  AND NOT EXISTS(
                    SELECT 1 FROM delivery d JOIN endpoint e ON e.id=d.endpoint_id
                    JOIN participant p ON p.id=e.participant_id WHERE d.run_id=r.id
                    AND (d.state<>'DELIVERED' OR (p.type='External' AND d.acknowledged_at IS NULL))
                  )
                )
                """).param("id",id.registrationId()).param("version",id.version()).param("encrypted",encryptedIntake)
                .query(Boolean.class).single();
    }

    static void requireApprovals(Contract contract) {
        if (contract.routes().stream().anyMatch(route -> route.approvedBy() == null)) {
            throw Access.conflict("Awaiting destination owner approval.");
        }
    }

    private VersionHead lock(UUID id) {
        return jdbc.sql("SELECT current_version,direction FROM file_registration WHERE id=:id FOR UPDATE")
                .param("id",id).query(VersionHead.class).optional().orElseThrow(Access::notFound);
    }

    List<Id> due() {
        return jdbc.sql("""
                WITH due AS (
                  SELECT c.registration_id,c.version FROM transfer_contract c JOIN file_registration f
                    ON f.id=c.registration_id AND f.active_version=c.version
                  WHERE c.next_run<=now() ORDER BY c.next_run LIMIT 2 FOR UPDATE OF c SKIP LOCKED
                )
                UPDATE transfer_contract c SET next_run=now() + c.interval_minutes * interval '1 minute'
                FROM due WHERE c.registration_id=due.registration_id AND c.version=due.version
                RETURNING c.registration_id,c.version
                """).query(Id.class).list();
    }
}
