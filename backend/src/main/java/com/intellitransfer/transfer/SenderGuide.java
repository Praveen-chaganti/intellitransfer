package com.intellitransfer.transfer;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import com.intellitransfer.security.Access;
import com.intellitransfer.schema.FileSchema;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class SenderGuide {
    record Guide(int version, String body, String recipient, boolean canNotify, boolean test, boolean attachesCertificate, String status) {}
    private record Contact(String fileName, String contactEmail) {}
    private record Message(Guide guide, String certificate, UUID participant) {}
    private static final String CERTIFICATE_NAME = "intellitransfer-public-key.asc";

    private final Access access;
    private final Contracts contracts;
    private final KeyCatalog keys;
    private final JdbcClient jdbc;
    private final Events events;
    private final ObjectProvider<JavaMailSender> mail;
    private final boolean local;
    private final String origin;
    private final String issuer;
    private final String audience;
    private final String from;
    private final String testRecipient;
    private final long maxBytes;

    SenderGuide(Access access, Contracts contracts, KeyCatalog keys, Storage storage, JdbcClient jdbc, Events events,
                ObjectProvider<JavaMailSender> mail, @Value("${intellitransfer.local}") boolean local,
                @Value("${intellitransfer.partner-api-origin}") String origin, @Value("${intellitransfer.issuer}") String issuer,
                @Value("${intellitransfer.audience}") String audience, @Value("${intellitransfer.sender-email-from}") String from,
                @Value("${intellitransfer.sender-email-test-recipient}") String testRecipient) {
        this.access = access;
        this.contracts = contracts;
        this.keys = keys;
        this.jdbc = jdbc;
        this.events = events;
        this.mail = mail;
        this.local = local;
        this.origin = checkedOrigin(origin);
        this.issuer = issuer;
        this.audience = audience;
        this.from = from;
        this.testRecipient = testRecipient;
        maxBytes = storage.maxBytes;
    }

    Guide preview(Authentication actor, UUID registration) {
        return prepare(actor, registration).guide();
    }

    void notify(Authentication actor, UUID registration, int version, String expectedRecipient) {
        var prepared = prepare(actor, registration);
        var guide = prepared.guide();
        if (version != guide.version()) throw Access.conflict("The active version changed. Review the current sender instructions.");
        if (!guide.canNotify()) throw Access.conflict(guide.status());
        if (!Objects.equals(guide.recipient(), expectedRecipient)) throw Access.conflict("The sender contact changed. Review the current sender instructions.");
        try {
            var sender = mail.getObject();
            var mime = sender.createMimeMessage();
            var message = new MimeMessageHelper(mime, guide.attachesCertificate(), StandardCharsets.UTF_8.name());
            message.setFrom(from);
            message.setTo(guide.recipient());
            message.setSubject((guide.test() ? "[Local test] " : "") + "IntelliTransfer file submission instructions");
            message.setText(guide.body());
            if (guide.attachesCertificate()) {
                message.addAttachment(CERTIFICATE_NAME, new ByteArrayResource(prepared.certificate().getBytes(StandardCharsets.UTF_8)),
                        "application/octet-stream");
            }
            sender.send(mime);
        } catch (MessagingException | MailException error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The mail relay did not confirm acceptance of the sender email.");
        }
        events.audit(actor.getName(), "SENDER_INSTRUCTIONS_EMAILED", prepared.participant(), registration,
                (guide.test() ? "Local test email" : "Sender email") + " submitted for version " + version + ".");
    }

    private Message prepare(Authentication actor, UUID registration) {
        var source = access.ownRegistration(actor, registration);
        var contract = contracts.active(registration);
        var recipientKey = keys.usable(contract.inboundKey(), source.id(), KeyCatalog.Purpose.INBOUND, false);
        keys.usable(contract.senderKey(), source.id(), KeyCatalog.Purpose.VERIFY, false);
        var contact = jdbc.sql("""
                SELECT v.name AS file_name, p.contact_email
                FROM file_registration_version v JOIN participant p ON p.id=:participant
                WHERE v.registration_id=:registration AND v.version=:version
                """).param("participant", source.id()).param("registration", registration)
                .param("version", contract.version()).query(Contact.class).single();
        String recipient = local ? testRecipient : contact.contactEmail();
        String blocker = blocker(source, recipient);
        String url = (origin.isEmpty() ? "https://<partner-api-host>" : origin) + "/api/ingest/" + registration;
        var guide = new Guide(contract.version(), body(contract, contact.fileName(), url, recipientKey),
                mailbox(recipient) ? recipient : null, blocker.isEmpty(), local, recipientKey != null,
                local && blocker.isEmpty() ? "Local test email. It uses the demo certificate and delivers to the configured test inbox." : blocker);
        return new Message(guide, recipientKey == null ? null : recipientKey.certificate(), source.id());
    }

    private String blocker(Access.Scope source, String recipient) {
        if (!local && origin.isEmpty()) return "Configure the partner-facing HTTPS API origin before notifying the sender.";
        if (!local && (source.intakeSubject() == null || source.intakeSubject().isBlank())) {
            return "Bind the sender's OIDC service identity to the source participant.";
        }
        if (!mailbox(recipient)) return local ? "Configure a local email test inbox." : "Set the source participant's sender contact email.";
        if (mail.getIfAvailable() == null || !mailbox(from)) return "Configure the SMTP relay and sender address.";
        return "";
    }

    private String body(Contracts.Contract contract, String fileName, String url, KeyCatalog.Key encryption) {
        String wireName = switch (contract.schema().format()) {
            case CSV -> "payments.csv";
            case JSON -> "payments.json";
            case XML -> "payments.xml";
            case FIXED -> "payments.txt";
        } + (encryption == null ? "" : ".pgp");
        String encryptionInstructions = encryption == null ? "" : """
                Encrypt the file to the attached public OpenPGP certificate (%s).
                Verify its fingerprint through our agreed channel: %s
                Certificate expiration: %s UTC.
                """.formatted(CERTIFICATE_NAME, encryption.fingerprint(), encryption.expiresAt().withOffsetSameInstant(ZoneOffset.UTC).toLocalDate());
        String signing = contract.senderKey() == null ? "" : "Sign the file with your registered OpenPGP key before encryption.\n";
        String preview = local ? "LOCAL TEST ONLY. Use your production instructions and certificate for a real submission.\n\n" : "";
        return preview + """
                Hello,

                Submit %s (version %d) directly through the intake API.

                POST %s
                OIDC issuer: %s
                API audience: %s
                Obtain a bearer access token for your registered service identity through our agreed secure channel.

                Use the agreed %s format. The upload limit is %,d bytes.
                %s%s
                Send the file bytes as the request body with these headers:
                Authorization: Bearer <access token>
                Content-Type: application/octet-stream
                X-Filename: %s (replace with your actual upload filename)
                Idempotency-Key: <unique value for the file; reuse it when retrying the same bytes>

                Keep the run ID from the response. READY means intake accepted and queued the file.
                If the file is quarantined, contact us with the run ID.
                """.formatted(fileName, contract.version(), url, issuer.isBlank() ? "<provided during onboarding>" : issuer,
                audience.isBlank() ? "<provided during onboarding>" : audience,
                contract.schema().format() == FileSchema.Format.FIXED ? "fixed-width" : contract.schema().format(),
                maxBytes, signing, encryptionInstructions, wireName);
    }

    private static boolean mailbox(String value) {
        if (value == null || value.isBlank() || value.contains("\r") || value.contains("\n")) return false;
        try {
            var parsed = new InternetAddress(value, true);
            parsed.validate();
            return value.equals(parsed.getAddress());
        } catch (AddressException error) {
            return false;
        }
    }

    private static String checkedOrigin(String configured) {
        if (configured.isBlank()) return "";
        URI uri = URI.create(configured.strip());
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || host.isEmpty() || host.equals("localhost")
                || host.endsWith(".localhost") || host.startsWith("127.") || host.equals("[::1]")
                || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getPath().isEmpty() || uri.getPath().equals("/")) || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Set the partner API origin to a partner-reachable HTTPS origin.");
        }
        return "https://" + uri.getRawAuthority();
    }
}
