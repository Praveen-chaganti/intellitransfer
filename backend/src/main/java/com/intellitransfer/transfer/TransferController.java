package com.intellitransfer.transfer;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.intellitransfer.security.Access;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class TransferController {
    private final EndpointCatalog endpoints;
    private final KeyCatalog keys;
    private final Contracts contracts;
    private final Transfers transfers;
    private final TransferLedger ledger;
    private final Events events;
    private final MalwareScanner scanner;
    private final SenderGuide senderGuide;
    private final boolean local;
    private final boolean ai;
    private final long maxBytes;

    TransferController(EndpointCatalog endpoints, KeyCatalog keys, Contracts contracts, Transfers transfers,
                       TransferLedger ledger, Events events, MalwareScanner scanner, Storage storage, SenderGuide senderGuide,
                       @Value("${intellitransfer.local}") boolean local, @Value("${intellitransfer.ai-key}") String aiKey) {
        this.endpoints = endpoints;
        this.keys = keys;
        this.contracts = contracts;
        this.transfers = transfers;
        this.ledger = ledger;
        this.events = events;
        this.scanner = scanner;
        this.senderGuide = senderGuide;
        this.local = local;
        this.ai = !aiKey.isBlank();
        this.maxBytes = storage.maxBytes;
    }

    @GetMapping("/settings")
    Settings settings() { return new Settings(local,scanner.enabled(),ai,maxBytes); }

    @GetMapping("/drafts/{registration}/sender-guide")
    SenderGuide.Guide senderGuide(Authentication actor, @PathVariable UUID registration) {
        return senderGuide.preview(actor, registration);
    }

    @PostMapping("/drafts/{registration}/sender-guide/notify")
    Map<String,Boolean> notifySender(Authentication actor, @PathVariable UUID registration, @RequestBody SenderNotification request) {
        senderGuide.notify(actor, registration, request.version(), request.recipient());
        return ok();
    }

    @GetMapping("/endpoints")
    List<EndpointCatalog.View> endpoints(Authentication actor) { return endpoints.list(actor); }

    @PostMapping("/endpoints")
    EndpointCatalog.View createEndpoint(Authentication actor, @RequestBody EndpointCatalog.NewEndpoint request) {
        return endpoints.create(actor,request);
    }

    @GetMapping("/keys")
    List<KeyCatalog.KeyView> keys(Authentication actor) { return keys.list(actor); }

    @PostMapping("/keys")
    KeyCatalog.KeyView registerKey(Authentication actor, @RequestBody KeyCatalog.NewKey request) { return keys.register(actor,request); }

    @GetMapping(value="/keys/{key}/certificate", produces=MediaType.TEXT_PLAIN_VALUE)
    String certificate(Authentication actor, @PathVariable UUID key) { return keys.publicCertificate(actor,key); }

    @PostMapping("/keys/{key}/activate")
    KeyCatalog.KeyView activateKey(Authentication actor, @PathVariable UUID key) { return keys.state(actor,key,"ACTIVE"); }

    @PostMapping("/keys/{key}/revoke")
    KeyCatalog.KeyView revokeKey(Authentication actor, @PathVariable UUID key) { return keys.state(actor,key,"REVOKED"); }

    @GetMapping("/drafts/{id}/versions/{version}/contract")
    Contracts.Contract contract(Authentication actor, @PathVariable UUID id, @PathVariable int version) {
        return contracts.get(actor,new Contracts.Id(id,version));
    }

    @PostMapping("/drafts/{id}/versions/{version}/contract")
    Contracts.Contract configure(Authentication actor, @PathVariable UUID id, @PathVariable int version,
                                 @RequestBody Contracts.Setup request) throws IOException {
        return contracts.configure(actor,new Contracts.Id(id,version),request);
    }

    @GetMapping("/route-approvals")
    List<Contracts.Approval> approvals(Authentication actor) { return contracts.approvals(actor); }

    @PostMapping("/drafts/{id}/versions/{version}/approve/{endpoint}")
    Map<String,Boolean> approve(Authentication actor, @PathVariable UUID id, @PathVariable int version,
                               @PathVariable UUID endpoint) {
        contracts.approve(actor,new Contracts.Id(id,version),endpoint);
        return ok();
    }

    @PostMapping("/drafts/{id}/versions/{version}/publish")
    Contracts.Contract publish(Authentication actor, @PathVariable UUID id, @PathVariable int version) {
        return contracts.publish(actor,new Contracts.Id(id,version));
    }

    @PostMapping("/drafts/{id}/pause")
    Map<String,Boolean> pause(Authentication actor, @PathVariable UUID id) {
        contracts.pause(actor,id);
        return ok();
    }

    @PostMapping("/drafts/{id}/versions/{version}/resume")
    Contracts.Contract resume(Authentication actor, @PathVariable UUID id, @PathVariable int version) {
        return contracts.resume(actor,new Contracts.Id(id,version));
    }

    @PostMapping("/drafts/{id}/versions/{version}/test")
    TransferLedger.RunView test(Authentication actor, @PathVariable UUID id, @PathVariable int version) throws IOException {
        return transfers.synthetic(actor,new Contracts.Id(id,version));
    }

    @PostMapping("/drafts/{id}/versions/{version}/challenge")
    Transfers.ChallengeFile challenge(Authentication actor, @PathVariable UUID id, @PathVariable int version) throws IOException {
        return transfers.issue(actor,new Contracts.Id(id,version));
    }

    @PostMapping(value="/test-intake/{challenge}", consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    Transfers.IntakeResult inboundTest(Authentication actor, @PathVariable UUID challenge, HttpServletRequest request) throws IOException {
        return transfers.inboundTest(actor,challenge,request.getInputStream());
    }

    @GetMapping("/test-receipts")
    List<TransferLedger.Receipt> receipts(Authentication actor) { return ledger.receipts(actor); }

    @PostMapping("/delivery/{id}/acknowledge")
    Map<String,Boolean> acknowledge(Authentication actor, @PathVariable UUID id, @RequestBody Acknowledgment acknowledgment) {
        ledger.acknowledge(actor,id,acknowledgment.sha256());
        return ok();
    }

    @GetMapping("/transfers")
    List<TransferLedger.RunView> transfers(Authentication actor, @RequestParam(defaultValue="false") boolean test) {
        return ledger.list(actor,test);
    }

    @PostMapping(value="/ingest/{registration}", consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    Transfers.IntakeResult ingest(Authentication actor, @PathVariable UUID registration,
                                  @RequestHeader("X-Filename") String filename,
                                  @RequestHeader(value="Idempotency-Key", required=false) String idempotency,
                                  HttpServletRequest request) throws IOException {
        return transfers.push(actor,registration,filename,idempotency,request.getInputStream());
    }

    @PostMapping("/drafts/{id}/pull")
    Transfers.IntakeResult pull(Authentication actor, @PathVariable UUID id) throws Exception { return transfers.pull(actor,id); }

    @PostMapping("/delivery/{id}/replay")
    Map<String,Boolean> replay(Authentication actor, @PathVariable UUID id) {
        ledger.replay(actor,id,false);
        return ok();
    }

    @PostMapping("/delivery/{id}/reconcile")
    Map<String,Boolean> reconcile(Authentication actor, @PathVariable UUID id) {
        transfers.reconcile(actor,id);
        return ok();
    }

    @GetMapping("/notifications")
    List<Events.Notice> notices(Authentication actor) { return events.notices(actor); }

    @PostMapping("/notifications/{id}/read")
    Map<String,Boolean> readNotice(Authentication actor, @PathVariable UUID id) {
        events.acknowledge(actor,id);
        return ok();
    }

    @GetMapping("/audit")
    List<Events.Audit> audit(Authentication actor) { return events.audit(actor); }

    private static Map<String,Boolean> ok() { return Map.of("ok",true); }

    record Settings(boolean local, boolean malwareScanning, boolean ai, long maxBytes) {}
    record Acknowledgment(String sha256) {}
    record SenderNotification(int version, String recipient) {}
}
