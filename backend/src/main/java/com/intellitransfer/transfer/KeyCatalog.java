package com.intellitransfer.transfer;

import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intellitransfer.security.Access;
import org.bouncycastle.openpgp.PGPException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class KeyCatalog {
    enum Purpose { INBOUND, OUTBOUND, SIGN, VERIFY }

    record Key(UUID id, UUID participantId, String name, Purpose purpose, String certificate, String fingerprint,
               String privateRef, OffsetDateTime expiresAt, String state) {
        boolean needsPrivate() { return purpose == Purpose.INBOUND || purpose == Purpose.SIGN; }
        boolean encryption() { return purpose == Purpose.INBOUND || purpose == Purpose.OUTBOUND; }
        KeyView view() { return new KeyView(id, participantId, name, purpose, fingerprint, expiresAt, state); }
    }
    record KeyView(UUID id, UUID participantId, String name, Purpose purpose, String fingerprint, OffsetDateTime expiresAt, String state) {}
    record NewKey(UUID participantId, String name, Purpose purpose, String certificate, String fingerprint,
                  String privateRef, OffsetDateTime expiresAt) {}
    private final JdbcClient jdbc;
    private final Access access;
    private final Events events;
    private final OpenPgp pgp;
    private final Secrets secrets;
    private final ObjectMapper json;

    KeyCatalog(JdbcClient jdbc, Access access, Events events, OpenPgp pgp, Secrets secrets, ObjectMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.events = events;
        this.pgp = pgp;
        this.secrets = secrets;
        this.json = json;
    }

    List<KeyView> list(Authentication actor) {
        access.requireAny(actor, "OWNER","ADMIN","OPERATOR","VIEWER");
        return jdbc.sql("""
                SELECT k.* FROM pgp_key k JOIN participant p ON p.id=k.participant_id
                WHERE :all OR p.owner_subject=:actor OR (k.purpose='OUTBOUND' AND k.state<>'REVOKED')
                ORDER BY k.created_at DESC LIMIT 500
                """).param("all",access.has(actor,"ADMIN") || access.has(actor,"OPERATOR"))
                .param("actor",actor.getName()).query(Key.class).list().stream().map(Key::view).toList();
    }

    Key find(UUID id) {
        return jdbc.sql("SELECT * FROM pgp_key WHERE id=:id").param("id",id).query(Key.class).optional()
                .orElseThrow(Access::notFound);
    }

    String publicCertificate(Authentication actor, UUID id) {
        Key key = find(id);
        if (!access.canRead(actor, access.participant(key.participantId()))) throw Access.notFound();
        return key.certificate();
    }

    @Transactional
    public KeyView register(Authentication actor, NewKey input) {
        if (input.participantId() == null || input.purpose() == null || input.name() == null || input.name().isBlank()
                || input.name().length() > 160 || input.certificate() == null || input.certificate().length() > 65536
                || input.fingerprint() == null) throw Access.invalid("Provide a key name, purpose, certificate and verified fingerprint.");
        access.requireOwn(actor, access.participant(input.participantId()));
        var key = new Key(UUID.randomUUID(),input.participantId(),input.name(),input.purpose(),input.certificate(),
                input.fingerprint(),input.privateRef(),input.expiresAt(),"CANDIDATE");
        if (key.needsPrivate()) access.requireAny(actor, "ADMIN");
        try {
            var certificate = pgp.certificate(key.certificate(), key.encryption());
            if (!certificate.fingerprint().equalsIgnoreCase(key.fingerprint().replace(" ", ""))) {
                throw new IllegalArgumentException("Fingerprint does not match the certificate.");
            }
            var expiry = key.expiresAt() == null ? certificate.expiry() : key.expiresAt().toInstant();
            if (certificate.expiry() != null && (expiry == null || expiry.isAfter(certificate.expiry()))) {
                expiry = certificate.expiry();
            }
            if (expiry == null || !expiry.isAfter(Instant.now())) {
                throw new IllegalArgumentException("An unexpired key with an explicit expiration date is required.");
            }
            if (key.needsPrivate()) loadPrivate(key, certificate);
            else if (key.privateRef() != null && !key.privateRef().isBlank()) {
                throw new IllegalArgumentException("Recipient and verifier records only accept public certificates.");
            }
            Key created = jdbc.sql("""
                    INSERT INTO pgp_key(id,participant_id,name,purpose,certificate,fingerprint,private_ref,expires_at)
                    VALUES(:id,:participant,:name,:purpose,:certificate,:fingerprint,:secret,:expires) RETURNING *
                    """).param("id",key.id()).param("participant",key.participantId()).param("name",key.name())
                    .param("purpose",key.purpose().name()).param("certificate",key.certificate())
                    .param("fingerprint",certificate.fingerprint()).param("secret",key.privateRef())
                    .param("expires",OffsetDateTime.ofInstant(expiry,ZoneOffset.UTC)).query(Key.class).single();
            events.audit(actor.getName(),"KEY_REGISTERED",key.participantId(), key.id(), key.purpose().name());
            return created.view();
        } catch (DataIntegrityViolationException error) {
            throw Access.conflict("This certificate is already registered for the selected purpose.");
        } catch (IOException | PGPException | IllegalArgumentException | IllegalStateException error) {
            throw Access.invalid("Key could not be verified. Check the material, fingerprint, expiration and secret reference.");
        }
    }

    @Transactional
    public KeyView state(Authentication actor, UUID id, String state) {
        Key existing = find(id);
        access.requireOwn(actor, access.participant(existing.participantId()));
        // Serialize rotation for the participant, including keys with different IDs.
        jdbc.sql("SELECT id FROM participant WHERE id=:id FOR UPDATE").param("id",existing.participantId()).query(UUID.class).single();
        Key key = find(id);
        switch (state) {
            case "ACTIVE" -> {
                if (!key.state().equals("CANDIDATE")) throw Access.conflict("Only a candidate key can be activated.");
                usable(id,key.participantId(),key.purpose(),true);
                if (!tested(key)) throw Access.conflict("Complete an isolated test that validates this key first.");
                jdbc.sql("""
                        UPDATE pgp_key SET state='RETIRING' WHERE participant_id=:participant
                        AND purpose=:purpose AND state='ACTIVE'
                        """).param("participant",key.participantId()).param("purpose",key.purpose().name()).update();
            }
            case "REVOKED" -> {
                if (key.state().equals("REVOKED")) return key.view();
            }
            default -> throw Access.invalid("Unknown key action.");
        }
        Key updated = jdbc.sql("UPDATE pgp_key SET state=:state WHERE id=:id RETURNING *")
                .param("state",state).param("id",id).query(Key.class).single();
        events.audit(actor.getName(),"KEY_" + state,key.participantId(),id,key.purpose().name());
        return updated.view();
    }

    private boolean tested(Key key) {
        String condition = switch (key.purpose()) {
            case OUTBOUND -> "rt.encryption_key=:key AND d.acknowledged_at IS NOT NULL";
            case SIGN -> "rt.signing_key=:key AND d.acknowledged_at IS NOT NULL";
            case INBOUND -> "c.inbound_key=:key AND r.request_key LIKE 'inbound:%'";
            case VERIFY -> "c.sender_key=:key AND r.request_key LIKE 'inbound:%'";
        };
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM file_run r
                JOIN transfer_contract c ON c.registration_id=r.registration_id AND c.version=r.version
                JOIN delivery d ON d.run_id=r.id
                JOIN contract_route rt ON rt.registration_id=r.registration_id AND rt.version=r.version AND rt.endpoint_id=d.endpoint_id
                WHERE r.mode='TEST' AND r.state='READY' AND d.state='DELIVERED' AND
                """ + condition + ")").param("key",key.id()).query(Boolean.class).single();
    }

    Key usable(UUID id, UUID participant, Purpose purpose, boolean test) {
        if (id == null) return null;
        Key key = find(id);
        if (!key.participantId().equals(participant) || key.purpose() != purpose) throw Access.invalid("Key does not belong to this route and purpose.");
        if (key.state().equals("REVOKED")) {
            throw Access.conflict("OpenPGP key " + key.name() + " was revoked. Select a replacement key.");
        }
        if (key.expiresAt() == null || !key.expiresAt().isAfter(OffsetDateTime.now())) {
            throw Access.conflict("OpenPGP key " + key.name() + " has expired. Select a current key.");
        }
        if (!test && key.state().equals("CANDIDATE")) {
            throw Access.conflict("OpenPGP key " + key.name()
                    + " is pending activation. Complete its isolated test, then activate it under File setup → Connections → PGP keys.");
        }
        return key;
    }

    Key previousActive(Key selected) {
        if (selected == null || !selected.state().equals("ACTIVE")) return null;
        return jdbc.sql("""
                SELECT * FROM pgp_key WHERE participant_id=:participant AND purpose=:purpose
                AND state='RETIRING' AND expires_at>now()
                ORDER BY created_at DESC,id DESC LIMIT 1
                """).param("participant",selected.participantId()).param("purpose",selected.purpose().name())
                .query(Key.class).optional().orElse(null);
    }

    OpenPgp.Certificate certificate(Key key) throws IOException, PGPException {
        return pgp.certificate(key.certificate(),key.encryption());
    }

    OpenPgp.Private loadPrivate(Key key, OpenPgp.Certificate certificate) throws IOException, PGPException {
        var secret = json.readTree(secrets.get(key.privateRef()));
        char[] passphrase = secret.path("passphrase").asText("").toCharArray();
        try {
            return pgp.privateKey(secret.path("armor").asText(), passphrase, certificate);
        } finally {
            Arrays.fill(passphrase,'\0');
        }
    }

    void remindOwners() {
        for (Key key : jdbc.sql("""
                SELECT * FROM pgp_key WHERE state IN ('ACTIVE','RETIRING') AND expires_at <= now() + interval '30 days'
                """).query(Key.class).list()) {
            boolean expired = key.expiresAt().isBefore(OffsetDateTime.now());
            events.notify(key.participantId(),"KEY:" + key.id() + ":" + expired,
                    (expired ? "Key expired: " : "Key expires within 30 days: ") + key.name());
        }
    }
}
