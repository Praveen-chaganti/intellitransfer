package com.intellitransfer.transfer;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.intellitransfer.security.Access;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class TransferLedger {
    record Run(UUID id, UUID registrationId, int version, String mode, String requestKey, String filename,
               String state, String sha256, String blob, String issue, OffsetDateTime createdAt, OffsetDateTime expiresAt) {
        boolean test() { return mode.equals("TEST"); }
    }
    record Delivery(UUID id, UUID runId, UUID endpointId, String state, int attempt, OffsetDateTime dueAt,
                    UUID lease, String artifact, String digest, String error, OffsetDateTime acknowledgedAt, String objectName) {}
    record DeliveryView(UUID id, String endpointName, String objectName, String state, int attempt, String error,
                        OffsetDateTime acknowledgedAt) {}
    record RunView(UUID id, UUID registrationId, int version, String mode, String filename, String state,
                   String sha256, String issue, OffsetDateTime createdAt, List<DeliveryView> deliveries) {}
    record Receipt(UUID id, String endpointName, String objectName, OffsetDateTime deliveredAt) {}

    private final JdbcClient jdbc;
    private final Access access;
    private final Events events;

    TransferLedger(JdbcClient jdbc, Access access, Events events) {
        this.jdbc = jdbc;
        this.access = access;
        this.events = events;
    }

    @Transactional
    public Run persist(Contracts.Contract contract, UUID participant, boolean test, String requestedKey,
                String filename, String sha, String blob, String issue, String actor) {
        UUID id = UUID.randomUUID();
        if (!test) {
            // Linearize acceptance with pause/publish. A payload prepared for an old version is never accepted afterward.
            var active = jdbc.sql("SELECT active_version FROM file_registration WHERE id=:id FOR SHARE")
                    .param("id",contract.registrationId()).query(Integer.class).optional();
            if (active.isEmpty() || active.get() != contract.version()) throw Access.conflict("The active version changed. Submit again.");
        }
        String mode = test ? "TEST" : "LIVE";
        String requestKey = requestedKey == null ? "sha256:" + sha : requestedKey;
        boolean ready = issue == null;
        var inserted = jdbc.sql("""
                INSERT INTO file_run(id,registration_id,version,mode,request_key,filename,state,sha256,blob,issue,expires_at)
                VALUES(:id,:registration,:version,:mode,:key,:name,:state,:sha,:blob,:issue,now() + :days * interval '1 day')
                ON CONFLICT(registration_id,version,mode,request_key) DO NOTHING RETURNING *
                """).param("id",id).param("registration",contract.registrationId()).param("version",contract.version())
                .param("mode",mode).param("key",requestKey).param("name",filename).param("state",ready ? "READY" : "QUARANTINED")
                .param("sha",sha).param("blob",blob).param("issue",issue).param("days",test ? 7 : contract.retentionDays())
                .query(Run.class).optional();
        if (inserted.isEmpty()) {
            Run existing = jdbc.sql("""
                    SELECT * FROM file_run WHERE registration_id=:registration AND version=:version AND mode=:mode AND request_key=:key
                    """).param("registration",contract.registrationId()).param("version",contract.version())
                    .param("mode",mode).param("key",requestKey).query(Run.class).single();
            if (!existing.sha256().equals(sha)) throw Access.conflict("This idempotency key was already used with a different payload.");
            return existing;
        }
        if (ready) {
            for (var route : contract.routes()) {
                UUID delivery = UUID.randomUUID();
                String objectName;
                try {
                    objectName = DestinationFilename.render(route.filenamePattern(), filename, delivery,
                            inserted.get().createdAt(), route.encryptionKey() != null);
                } catch (IllegalArgumentException error) {
                    throw Access.invalid("The destination filename cannot be generated from this input. " + error.getMessage());
                }
                jdbc.sql("INSERT INTO delivery(id,run_id,endpoint_id,object_name) VALUES(:id,:run,:endpoint,:name)")
                        .param("id",delivery).param("run",id).param("endpoint",route.endpointId()).param("name",objectName).update();
            }
        } else {
            events.notify(participant,"QUARANTINE:" + id,"File quarantined: " + issue);
        }
        events.audit(actor,ready ? "FILE_ACCEPTED" : "FILE_QUARANTINED",participant,id,mode + (ready ? " file queued." : " " + issue));
        return inserted.get();
    }

    List<RunView> list(Authentication actor, boolean test) {
        access.requireAny(actor,"ADMIN","OWNER","OPERATOR","VIEWER");
        boolean all = access.has(actor,"ADMIN") || access.has(actor,"OPERATOR");
        return jdbc.sql("""
                SELECT r.* FROM file_run r JOIN file_registration f ON f.id=r.registration_id
                JOIN participant p ON p.id=f.participant_id WHERE r.mode=:mode AND (:all OR p.owner_subject=:actor)
                ORDER BY r.created_at DESC,r.id LIMIT 100
                """).param("mode",test ? "TEST" : "LIVE").param("all",all).param("actor",actor.getName())
                .query(Run.class).list().stream().map(this::view).toList();
    }

    Run run(UUID id) {
        return jdbc.sql("SELECT * FROM file_run WHERE id=:id").param("id",id).query(Run.class).optional()
                .orElseThrow(Access::notFound);
    }

    Delivery delivery(UUID id) {
        return jdbc.sql("SELECT * FROM delivery WHERE id=:id").param("id",id).query(Delivery.class).optional()
                .orElseThrow(Access::notFound);
    }

    RunView view(Run run) {
        var deliveries = jdbc.sql("SELECT * FROM delivery WHERE run_id=:id ORDER BY endpoint_id")
                .param("id",run.id()).query(Delivery.class).list().stream().map(d -> {
                    boolean encrypted = d.objectName() == null && jdbc.sql("""
                            SELECT encryption_key IS NOT NULL FROM contract_route
                            WHERE registration_id=:registration AND version=:version AND endpoint_id=:endpoint
                            """).param("registration",run.registrationId()).param("version",run.version())
                            .param("endpoint",d.endpointId()).query(Boolean.class).single();
                    String name = jdbc.sql("SELECT name FROM endpoint WHERE id=:id").param("id",d.endpointId()).query(String.class).single();
                    return new DeliveryView(d.id(),name,objectName(d,run,encrypted),d.state(),d.attempt(),d.error(),d.acknowledgedAt());
                }).toList();
        return new RunView(run.id(),run.registrationId(),run.version(),run.mode(),run.filename(),run.state(),
                run.sha256(),run.issue(),run.createdAt(),deliveries);
    }

    List<Receipt> receipts(Authentication actor) {
        access.requireAny(actor,"OWNER","ADMIN","PARTNER");
        return jdbc.sql("""
                SELECT d.id,e.name AS endpoint_name,
                    COALESCE(d.object_name,
                        d.id::text || '-' || r.filename || CASE WHEN rt.encryption_key IS NULL THEN '' ELSE '.pgp' END) AS object_name,
                    d.due_at AS delivered_at
                FROM delivery d JOIN endpoint e ON e.id=d.endpoint_id JOIN participant p ON p.id=e.participant_id
                JOIN file_run r ON r.id=d.run_id
                JOIN contract_route rt ON rt.registration_id=r.registration_id AND rt.version=r.version AND rt.endpoint_id=d.endpoint_id
                WHERE d.state='DELIVERED' AND d.acknowledged_at IS NULL AND r.mode='TEST' AND r.expires_at>now()
                  AND (:admin OR (:owner AND p.owner_subject=:actor) OR (:partner AND p.intake_subject=:actor))
                ORDER BY d.due_at DESC LIMIT 100
                """).param("admin",access.has(actor,"ADMIN")).param("owner",access.has(actor,"OWNER"))
                .param("partner",access.has(actor,"PARTNER")).param("actor",actor.getName()).query(Receipt.class).list();
    }

    @Transactional
    public void acknowledge(Authentication actor, UUID id, String sha) {
        var delivery = delivery(id);
        UUID recipient = jdbc.sql("SELECT participant_id FROM endpoint WHERE id=:id")
                .param("id",delivery.endpointId()).query(UUID.class).single();
        if (!access.canPush(actor,access.participant(recipient))) throw Access.notFound();
        var run = run(delivery.runId());
        if (!run.test() || !delivery.state().equals("DELIVERED") || run.expiresAt().isBefore(OffsetDateTime.now())
                || sha == null || !sha.matches("(?i)[a-f0-9]{64}") || !sha.equalsIgnoreCase(run.sha256())) {
            throw Access.invalid("The acknowledgment needs the SHA-256 digest of the decrypted synthetic file.");
        }
        if (jdbc.sql("UPDATE delivery SET acknowledged_at=now() WHERE id=:id AND acknowledged_at IS NULL")
                .param("id",id).update() == 1) {
            events.audit(actor.getName(),"TEST_ACKNOWLEDGED",recipient,id,"Recipient confirmed the synthetic payload.");
        }
    }

    @Transactional
    public void replay(Authentication actor, UUID id, boolean afterReconcile) {
        Delivery delivery = delivery(id);
        Run run = run(delivery.runId());
        var scope = access.readRegistration(actor,run.registrationId());
        if (!access.owns(actor,scope) && !access.has(actor,"OPERATOR")) throw Access.forbidden();
        if (run.blob() == null || !run.expiresAt().isAfter(OffsetDateTime.now())) throw Access.conflict("The payload has expired.");
        String from = afterReconcile ? "RECONCILE" : "DEAD_LETTER";
        if (jdbc.sql("""
                UPDATE delivery SET state='RETRY',due_at=now(),attempt=0,lease=NULL,error=NULL WHERE id=:id AND state=:state
                """).param("id",id).param("state",from).update()==0) throw Access.conflict("Delivery is not in a replayable state.");
        events.audit(actor.getName(),"DELIVERY_REPLAYED",scope.id(),id,"Retry requested.");
    }

    @Transactional
    public void reconciled(Authentication actor, Delivery delivery, String state) {
        Run run = run(delivery.runId());
        var scope = access.readRegistration(actor,run.registrationId());
        if (!access.owns(actor,scope) && !access.has(actor,"OPERATOR")) throw Access.forbidden();
        if (jdbc.sql("""
                UPDATE delivery SET state=:state,error=NULL,due_at=now(),lease=NULL
                WHERE id=:id AND state='RECONCILE'
                """).param("state",state).param("id",delivery.id()).update()==0) throw Access.conflict("Delivery state changed.");
        events.audit(actor.getName(),"DELIVERY_RECONCILED",scope.id(),delivery.id(),state);
    }

    Delivery claim() {
        return jdbc.sql("""
                WITH claimed AS (
                  SELECT d.id FROM delivery d JOIN file_run r ON r.id=d.run_id
                  WHERE d.due_at<=now() AND r.expires_at>now() AND d.state IN ('QUEUED','SENDING','RETRY')
                  ORDER BY d.due_at,d.id LIMIT 1 FOR UPDATE OF d SKIP LOCKED
                )
                UPDATE delivery d SET state='SENDING',attempt=d.attempt+1,due_at=now() + interval '8 minutes',lease=:lease
                FROM claimed WHERE d.id=claimed.id RETURNING d.*
                """).param("lease",UUID.randomUUID()).query(Delivery.class).optional().orElse(null);
    }

    boolean artifact(Delivery delivery, String artifact, String digest) {
        return jdbc.sql("""
                UPDATE delivery SET artifact=:artifact,digest=:digest WHERE id=:id AND lease=:lease AND state='SENDING'
                """).param("artifact",artifact).param("digest",digest).param("id",delivery.id())
                .param("lease",delivery.lease()).update()==1;
    }

    @Transactional
    public void finish(Delivery delivery, UUID participant, String state, String detail, int seconds) {
        if (jdbc.sql("""
                UPDATE delivery SET state=:state,error=:detail,due_at=now() + :seconds * interval '1 second',lease=NULL
                WHERE id=:id AND lease=:lease AND state='SENDING'
                """).param("state",state).param("detail",detail).param("seconds",seconds).param("id",delivery.id())
                .param("lease",delivery.lease()).update()==0) return;
        events.audit("worker","DELIVERY_" + state,participant,delivery.id(),detail == null ? "Destination confirmed receipt." : detail);
        if (state.equals("DEAD_LETTER") || state.equals("RECONCILE")) {
            events.notify(participant,"DELIVERY:" + delivery.id() + ":" + delivery.lease(),detail);
        }
    }

    List<Run> expired() {
        jdbc.sql("""
                UPDATE delivery d SET state='DEAD_LETTER',error='Retention period expired.',lease=NULL
                FROM file_run r WHERE d.run_id=r.id AND r.expires_at <= now()
                AND (d.state IN ('QUEUED','RETRY','RECONCILE') OR (d.state='SENDING' AND d.due_at<=now()))
                """).update();
        return jdbc.sql("""
                SELECT r.* FROM file_run r WHERE r.expires_at <= now() AND r.blob IS NOT NULL
                AND NOT EXISTS(SELECT 1 FROM delivery d WHERE d.run_id=r.id AND d.state='SENDING')
                ORDER BY r.expires_at LIMIT 100
                """).query(Run.class).list();
    }

    List<String> artifacts(UUID run) {
        return jdbc.sql("SELECT artifact FROM delivery WHERE run_id=:run AND artifact IS NOT NULL")
                .param("run",run).query(String.class).list();
    }

    @Transactional
    public void expired(UUID run) {
        jdbc.sql("UPDATE delivery SET artifact=NULL WHERE run_id=:id AND artifact IS NOT NULL").param("id",run).update();
        jdbc.sql("UPDATE file_run SET blob=NULL WHERE id=:id").param("id",run).update();
    }

    static String objectName(Delivery delivery, Run run, boolean encrypted) {
        return delivery.objectName() == null
                ? DestinationFilename.render(null, run.filename(), delivery.id(), run.createdAt(), encrypted)
                : delivery.objectName();
    }
}
