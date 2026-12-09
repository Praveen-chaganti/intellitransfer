package com.intellitransfer.transfer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import com.intellitransfer.schema.FileSchema;
import com.intellitransfer.schema.SchemaEngine;
import com.intellitransfer.security.Access;
import org.bouncycastle.openpgp.PGPException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class Transfers {
    private static final Logger LOG = LoggerFactory.getLogger(Transfers.class);
    private final Semaphore intake = new Semaphore(4);
    private final TransferLedger ledger;
    private final Contracts contracts;
    private final Access access;
    private final EndpointCatalog endpoints;
    private final SchemaEngine schemas;
    private final Storage storage;
    private final KeyCatalog keys;
    private final OpenPgp pgp;
    private final Connectors connectors;
    private final MalwareScanner scanner;
    private final Events events;
    private final JdbcClient jdbc;

    Transfers(TransferLedger ledger, Contracts contracts, Access access, EndpointCatalog endpoints,
              SchemaEngine schemas, Storage storage, KeyCatalog keys, OpenPgp pgp, Connectors connectors,
              MalwareScanner scanner, Events events, JdbcClient jdbc) {
        this.ledger = ledger;
        this.contracts = contracts;
        this.access = access;
        this.endpoints = endpoints;
        this.schemas = schemas;
        this.storage = storage;
        this.keys = keys;
        this.pgp = pgp;
        this.connectors = connectors;
        this.scanner = scanner;
        this.events = events;
        this.jdbc = jdbc;
    }

    record Challenge(UUID id, UUID registrationId, int version, String sha256, OffsetDateTime expiresAt) {}
    record ChallengeFile(UUID id, String filename, String payload) {}
    record IntakeResult(UUID id, String state) {}

    IntakeResult push(Authentication actor, UUID registration, String filename, String idempotency, InputStream input)
            throws IOException {
        var owner = access.registration(registration);
        if (!access.canPush(actor,owner)) throw Access.notFound();
        var contract = contracts.active(registration);
        if (idempotency != null && !idempotency.matches("[A-Za-z0-9._-]{1,120}")) {
            throw Access.invalid("Invalid idempotency key.");
        }
        return accept(contract,owner,input,filename,false,idempotency == null ? null : "push:" + idempotency,
                null,actor.getName(),false);
    }

    TransferLedger.RunView synthetic(Authentication actor, Contracts.Id id) throws IOException {
        var owner = access.ownRegistration(actor,id.registrationId());
        var contract = contracts.get(id);
        Contracts.requireApprovals(contract);
        byte[] sample = sample(contract);
        var accepted = accept(contract,owner,new ByteArrayInputStream(sample),testFilename(contract.schema()),true,
                "generated:" + UUID.randomUUID(),null,actor.getName(),true);
        return ledger.view(ledger.run(accepted.id()));
    }

    ChallengeFile issue(Authentication actor, Contracts.Id id) throws IOException {
        var owner = access.ownRegistration(actor,id.registrationId());
        var contract = contracts.get(id);
        Contracts.requireApprovals(contract);
        if (contract.inboundKey() == null) throw Access.invalid("This contract has no inbound encryption key.");
        keys.usable(contract.inboundKey(),owner.id(),KeyCatalog.Purpose.INBOUND,true);
        byte[] sample = sample(contract);
        String digest = Storage.digest(new ByteArrayInputStream(sample),storage.maxBytes);
        UUID challenge = UUID.randomUUID();
        jdbc.sql("INSERT INTO test_challenge(id,registration_id,version,sha256) VALUES(:id,:registration,:version,:sha)")
                .param("id",challenge).param("registration",id.registrationId()).param("version",id.version()).param("sha",digest).update();
        events.audit(actor.getName(),"TEST_CHALLENGE_CREATED",owner.id(),challenge,"Synthetic inbound challenge issued.");
        return new ChallengeFile(challenge,testFilename(contract.schema()),Base64.getEncoder().encodeToString(sample));
    }

    IntakeResult inboundTest(Authentication actor, UUID id, InputStream input) throws IOException {
        Challenge challenge = jdbc.sql("SELECT * FROM test_challenge WHERE id=:id AND expires_at>now()")
                .param("id",id).query(Challenge.class).optional().orElseThrow(Access::notFound);
        var owner = access.registration(challenge.registrationId());
        if (!access.canPush(actor,owner)) throw Access.notFound();
        var contract = contracts.get(new Contracts.Id(challenge.registrationId(),challenge.version()));
        Contracts.requireApprovals(contract);
        return accept(contract,owner,input,testFilename(contract.schema()),true,"inbound:" + id,
                challenge.sha256(),actor.getName(),false);
    }

    IntakeResult pull(Authentication actor, UUID registration) throws Exception {
        var owner = access.ownRegistration(actor,registration);
        return pull(contracts.active(registration),owner,actor.getName());
    }

    void scheduledPull(Contracts.Id id) {
        var owner = access.registration(id.registrationId());
        try {
            pull(contracts.get(id),owner,"scheduler");
        } catch (Exception exception) {
            String period = OffsetDateTime.now().withSecond(0).withNano(0).toString();
            events.notify(owner.id(),"PULL:" + id.registrationId() + ":" + period,"Scheduled file did not arrive or could not be retrieved.");
            events.audit("scheduler","PULL_FAILED",owner.id(),id.registrationId(),"Scheduled file could not be retrieved.");
        }
    }

    private IntakeResult pull(Contracts.Contract contract, Access.Scope owner, String actor) throws Exception {
        if (contract.sourceEndpoint() == null) throw Access.invalid("No pull source is configured.");
        Path temporary = Storage.temporary();
        try {
            try {
                connectors.pull(endpoints.get(contract.sourceEndpoint()),contract.sourceName(),temporary);
            } catch (Exception error) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"The source did not return the configured file.");
            }
            try (var stream = Files.newInputStream(temporary)) {
                return accept(contract,owner,stream,contract.sourceName(),false,null,null,actor,false);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private IntakeResult accept(Contracts.Contract contract, Access.Scope owner, InputStream input, String filename,
                                boolean test, String requestKey, String expectedSha, String actor, boolean generated)
            throws IOException {
        try {
            Connectors.requireFilename(filename);
            if (filename.length()>180) throw new IllegalArgumentException("Use a filename of at most 180 characters.");
        }
        catch (IllegalArgumentException error) { throw Access.invalid(error.getMessage()); }
        Contracts.requireApprovals(contract);
        if (!intake.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Intake is busy. Try again.");
        Path original = null;
        Path plaintext = null;
        String blob = null;
        boolean committed = false;
        try {
            original = Storage.temporary();
            String sha = Storage.copy(input,original,storage.maxBytes);
            String issue = null;
            Path payload = original;
            if (contract.inboundKey() != null && !generated) {
                var recipient = keys.usable(contract.inboundKey(),owner.id(),KeyCatalog.Purpose.INBOUND,test);
                var sender = keys.usable(contract.senderKey(),owner.id(),KeyCatalog.Purpose.VERIFY,test);
                plaintext = Storage.temporary();
                try {
                    decrypt(original,plaintext,recipient,sender,test);
                    payload = plaintext;
                } catch (PGPException | IOException error) {
                    issue = "OpenPGP decryption or signature validation failed.";
                }
                if (issue == null) sha = Storage.digest(payload);
            }
            // A partner cannot place arbitrary files (even in quarantine) in the isolated test environment.
            if (expectedSha != null && (issue != null || !expectedSha.equals(sha))) {
                events.audit(actor,"TEST_CHALLENGE_REJECTED",owner.id(),contract.registrationId(),"Payload did not match the synthetic challenge.");
                throw Access.invalid("Decrypted test content did not match the issued synthetic challenge.");
            }
            if (issue == null) issue = validate(contract,payload,test);
            blob = storage.save(issue == null ? payload : original);
            var run = ledger.persist(contract,owner.id(),test,requestKey,filename,sha,blob,issue,actor);
            committed = blob.equals(run.blob());
            return new IntakeResult(run.id(),run.state());
        } catch (Storage.TooLarge limit) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,limit.getMessage());
        } finally {
            try {
                if (!committed && blob != null) remove(blob);
                delete(plaintext);
                delete(original);
            } finally {
                intake.release();
            }
        }
    }

    private void decrypt(Path encrypted, Path plaintext, KeyCatalog.Key recipient, KeyCatalog.Key sender, boolean test)
            throws IOException, PGPException {
        try {
            decryptWith(encrypted,plaintext,recipient,sender);
            return;
        } catch (PGPException | IOException failure) {
            if (test) throw failure;
            var priorRecipient = keys.previousActive(recipient);
            var priorSender = keys.previousActive(sender);
            if (priorRecipient == null && priorSender == null) throw failure;
            if (priorRecipient != null) {
                try { decryptWith(encrypted,plaintext,priorRecipient,sender); return; }
                catch (PGPException | IOException rejected) { if (priorSender == null) throw rejected; }
            }
            try {
                decryptWith(encrypted,plaintext,recipient,priorSender);
            } catch (PGPException | IOException rejected) {
                if (priorRecipient == null) throw rejected;
                decryptWith(encrypted,plaintext,priorRecipient,priorSender);
            }
        }
    }

    private void decryptWith(Path encrypted, Path plaintext, KeyCatalog.Key recipient, KeyCatalog.Key sender)
            throws IOException, PGPException {
        try (var input = Files.newInputStream(encrypted); var out = Files.newOutputStream(plaintext)) {
            pgp.decrypt(input,out,keys.loadPrivate(recipient,keys.certificate(recipient)),
                    sender == null ? null : keys.certificate(sender),storage.maxBytes);
        }
    }

    private String validate(Contracts.Contract contract, Path path, boolean test) {
        try {
            if (!scanner.clean(path)) return "Malware was detected.";
        } catch (IOException error) {
            return "Malware scanner did not clear this file.";
        }
        boolean enforceDlp = !test && contract.denySensitive() && contract.routes().stream()
                .anyMatch(route -> access.participant(endpoints.get(route.endpointId()).participantId()).type().equals("External"));
        try (var data = Files.newInputStream(path)) {
            schemas.validate(data,contract.schema(),enforceDlp);
            return null;
        } catch (IllegalArgumentException error) {
            return error.getMessage();
        } catch (IOException error) {
            return "The payload does not match the approved file format.";
        }
    }

    void deliverOne() {
        TransferLedger.Delivery delivery = ledger.claim();
        if (delivery == null) return;
        var run = ledger.run(delivery.runId());
        var owner = access.registration(run.registrationId());
        Path payload = null;
        boolean attemptingNetwork = false;
        try {
            var contract = contracts.get(new Contracts.Id(run.registrationId(),run.version()));
            var endpoint = endpoints.get(delivery.endpointId());
            var route = contract.routes().stream().filter(x -> x.endpointId().equals(endpoint.id())).findFirst().orElseThrow();
            var recipient = keys.usable(route.encryptionKey(),endpoint.participantId(),KeyCatalog.Purpose.OUTBOUND,run.test());
            var signer = keys.usable(route.signingKey(),owner.id(),KeyCatalog.Purpose.SIGN,run.test());
            payload = Storage.temporary();
            String digest = prepare(delivery,run,payload,recipient,signer);
            if (digest == null) return;
            String object = TransferLedger.objectName(delivery,run,recipient != null);
            attemptingNetwork = true;
            connectors.send(endpoint,run.test(),object,digest,payload,delivery.id());
            ledger.finish(delivery,owner.id(),"DELIVERED",null,0);
        } catch (Connectors.Conflict conflict) {
            ledger.finish(delivery,owner.id(),"DEAD_LETTER",conflict.getMessage(),0);
        } catch (Exception error) {
            String detail = error instanceof ResponseStatusException ? "The configured key is unavailable or expired."
                    : attemptingNetwork ? "Destination did not confirm delivery." : "Delivery preparation failed.";
            if (delivery.attempt() < 5) {
                ledger.finish(delivery,owner.id(),"RETRY",detail,10 << (delivery.attempt() - 1));
            } else {
                ledger.finish(delivery,owner.id(),attemptingNetwork ? "RECONCILE" : "DEAD_LETTER",detail,0);
            }
            LOG.warn("Delivery {} attempt {} failed ({})",delivery.id(),delivery.attempt(),error.getClass().getSimpleName());
        } finally {
            delete(payload);
        }
    }

    private String prepare(TransferLedger.Delivery delivery, TransferLedger.Run run, Path payload,
                           KeyCatalog.Key recipient, KeyCatalog.Key signer) throws IOException, PGPException {
        if (recipient == null) {
            storage.load(run.blob(),payload);
            String digest = Storage.digest(payload);
            if (!digest.equals(run.sha256())) throw new IOException("Canonical file integrity validation failed.");
            if (delivery.digest() == null && !ledger.artifact(delivery,null,digest)) return null;
            return digest;
        }
        if (delivery.artifact() != null) {
            storage.load(delivery.artifact(),payload);
            if (!Storage.digest(payload).equals(delivery.digest())) throw new IOException("Encrypted artifact integrity validation failed.");
            return delivery.digest();
        }
        Path canonical = Storage.temporary();
        try {
            storage.load(run.blob(),canonical);
            if (!Storage.digest(canonical).equals(run.sha256())) throw new IOException("Canonical file integrity validation failed.");
            try (var input = Files.newInputStream(canonical); var out = Files.newOutputStream(payload)) {
                pgp.encrypt(input,out,keys.certificate(recipient),
                        signer == null ? null : keys.loadPrivate(signer,keys.certificate(signer)));
            }
            String digest = Storage.digest(payload);
            String artifact = storage.save(payload);
            if (ledger.artifact(delivery,artifact,digest)) return digest;
            remove(artifact);
            return null;
        } finally {
            delete(canonical);
        }
    }

    void reconcile(Authentication actor, UUID id) {
        var delivery = ledger.delivery(id);
        var run = ledger.run(delivery.runId());
        var scope = access.readRegistration(actor,run.registrationId());
        if (!access.owns(actor,scope) && !access.has(actor,"OPERATOR")) throw Access.forbidden();
        if (!delivery.state().equals("RECONCILE") || delivery.digest() == null) {
            throw Access.conflict("This delivery does not require reconciliation.");
        }
        String name = delivery.objectName();
        if (name == null) {
            var contract = contracts.get(new Contracts.Id(run.registrationId(),run.version()));
            boolean encrypted = contract.routes().stream().anyMatch(r -> r.endpointId().equals(delivery.endpointId()) && r.encryptionKey()!=null);
            name = TransferLedger.objectName(delivery,run,encrypted);
        }
        Connectors.Presence remote;
        try {
            remote = connectors.inspect(endpoints.get(delivery.endpointId()),run.test(),name,delivery.digest());
        } catch (Exception error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"Remote receipt could not be established.");
        }
        switch (remote) {
            case MATCH -> ledger.reconciled(actor,delivery,"DELIVERED");
            case MISSING -> ledger.replay(actor,id,true);
            case CONFLICT -> ledger.reconciled(actor,delivery,"DEAD_LETTER");
        }
    }

    void maintain() {
        keys.remindOwners();
        for (var run : ledger.expired()) {
            try {
                for (String artifact : ledger.artifacts(run.id())) storage.remove(artifact);
                storage.remove(run.blob());
                ledger.expired(run.id());
            } catch (Exception error) {
                LOG.warn("Could not expire blobs for run {} ({})",run.id(),error.getClass().getSimpleName());
            }
        }
        jdbc.sql("DELETE FROM test_challenge WHERE expires_at<now()").update();
    }

    private byte[] sample(Contracts.Contract contract) throws IOException {
        try { return schemas.synthetic(contract.schema()); }
        catch (IllegalArgumentException error) { throw Access.invalid(error.getMessage()); }
    }

    private void remove(String key) {
        try { storage.remove(key); }
        catch (Exception error) { LOG.warn("Temporary blob cleanup failed ({})",error.getClass().getSimpleName()); }
    }

    private static void delete(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); }
        catch (IOException ignored) { LOG.warn("Temporary processing file cleanup failed."); }
    }

    private static String testFilename(FileSchema schema) {
        String extension = switch (schema.format()) {
            case CSV -> ".csv";
            case JSON -> ".json";
            case XML -> ".xml";
            case FIXED -> ".txt";
        };
        return "synthetic" + extension;
    }
}
