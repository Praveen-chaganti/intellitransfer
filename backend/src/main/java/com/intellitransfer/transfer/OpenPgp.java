package com.intellitransfer.transfer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.HexFormat;

import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openpgp.*;
import org.bouncycastle.openpgp.jcajce.JcaPGPObjectFactory;
import org.bouncycastle.openpgp.operator.jcajce.*;
import org.springframework.stereotype.Component;

@Component
class OpenPgp {
    private static final BouncyCastleProvider PROVIDER = new BouncyCastleProvider();
    private static final int BUFFER = 65536;
    private final SecureRandom random = new SecureRandom();

    record Certificate(String fingerprint, PGPPublicKey key, Instant expiry) {}
    record Private(PGPPublicKey publicKey, PGPPrivateKey key) {}

    Certificate certificate(String armor, boolean encryption) throws IOException, PGPException {
        var rings = new PGPPublicKeyRingCollection(PGPUtil.getDecoderStream(bytes(armor)), new JcaKeyFingerprintCalculator());
        if (rings.size() != 1) throw new PGPException("Provide one OpenPGP certificate.");
        PGPPublicKeyRing ring = rings.getKeyRings().next();
        PGPPublicKey primary = ring.getPublicKey();
        if (primary.hasRevocation()) throw new PGPException("OpenPGP certificate has a revocation packet.");
        for (var keys = ring.getPublicKeys(); keys.hasNext(); ) {
            var key = keys.next();
            if (key.hasRevocation() || !encryption && !key.isMasterKey() || encryption && !key.isEncryptionKey()) continue;
            if (!encryption && !signingAlgorithm(key.getAlgorithm())) continue;
            if (key.getBitStrength() < 2048 && (key.getAlgorithm() == 1 || key.getAlgorithm() == 2 || key.getAlgorithm() == 3)) continue;
            if (!key.isMasterKey() && !bound(primary, key)) continue;
            if (encryption && key.isMasterKey() && ring.size() > 1) continue;
            Instant expiry = earlier(expiry(primary), expiry(key));
            if (expiry == null || expiry.isAfter(Instant.now())) {
                return new Certificate(HexFormat.of().withUpperCase().formatHex(primary.getFingerprint()), key, expiry);
            }
        }
        throw new PGPException("No valid key matches the selected purpose.");
    }

    Private privateKey(String armor, char[] passphrase, Certificate certificate) throws IOException, PGPException {
        var secrets = new PGPSecretKeyRingCollection(PGPUtil.getDecoderStream(bytes(armor)), new JcaKeyFingerprintCalculator());
        PGPSecretKey secret = secrets.getSecretKey(certificate.key().getKeyID());
        if (secret == null || !Arrays.equals(certificate.key().getFingerprint(), secret.getPublicKey().getFingerprint())) {
            throw new PGPException("Private key does not match the approved certificate.");
        }
        PGPPrivateKey key = secret.extractPrivateKey(new JcePBESecretKeyDecryptorBuilder().setProvider(PROVIDER).build(passphrase));
        if (key == null) throw new PGPException("The selected key has no private material.");
        return new Private(secret.getPublicKey(), key);
    }

    void encrypt(InputStream source, OutputStream target, Certificate recipient, Private signer)
            throws IOException, PGPException {
        var cipher = new PGPEncryptedDataGenerator(new JcePGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256)
                .setWithIntegrityPacket(true).setSecureRandom(random).setProvider(PROVIDER));
        cipher.addMethod(new JcePublicKeyKeyEncryptionMethodGenerator(recipient.key()).setProvider(PROVIDER).setSecureRandom(random));
        try (OutputStream encrypted = cipher.open(target, new byte[BUFFER])) {
            PGPSignatureGenerator signature = null;
            if (signer != null) {
                signature = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(
                        signer.publicKey().getAlgorithm(), HashAlgorithmTags.SHA256).setProvider(PROVIDER), signer.publicKey());
                signature.init(PGPSignature.BINARY_DOCUMENT, signer.key());
                signature.generateOnePassVersion(false).encode(encrypted);
            }
            var literal = new PGPLiteralDataGenerator();
            try (OutputStream payload = literal.open(encrypted, PGPLiteralData.BINARY, "payload", new Date(0), new byte[BUFFER])) {
                byte[] buffer = new byte[BUFFER];
                for (int read; (read = source.read(buffer)) != -1; ) {
                    payload.write(buffer, 0, read);
                    if (signature != null) signature.update(buffer, 0, read);
                }
            }
            if (signature != null) signature.generate().encode(encrypted);
        }
    }

    void decrypt(InputStream source, OutputStream target, Private recipient, Certificate sender, long maxBytes)
            throws IOException, PGPException {
        var packets = packets(PGPUtil.getDecoderStream(source));
        Object first = packets.nextObject();
        if (first instanceof PGPMarker) first = packets.nextObject();
        if (!(first instanceof PGPEncryptedDataList list)) throw new PGPException("Expected an encrypted OpenPGP file.");
        PGPPublicKeyEncryptedData selected = null;
        for (var encrypted = list.getEncryptedDataObjects(); encrypted.hasNext(); ) {
            if (encrypted.next() instanceof PGPPublicKeyEncryptedData packet
                    && packet.getKeyIdentifier().matches(recipient.publicKey().getKeyIdentifier())) {
                selected = packet;
                break;
            }
        }
        if (selected == null || !selected.isIntegrityProtected() && !selected.isAEAD()) {
            throw new PGPException("Encrypted packet is missing the expected recipient or integrity protection.");
        }
        try (InputStream decrypted = selected.getDataStream(new JcePublicKeyDataDecryptorFactoryBuilder()
                .setProvider(PROVIDER).build(recipient.key()))) {
            var inner = packets(decrypted);
            Object packet = inner.nextObject();
            if (packet instanceof PGPCompressedData compressed) {
                inner = packets(compressed.getDataStream());
                packet = inner.nextObject();
            }
            PGPOnePassSignature signature = null;
            boolean signed = packet instanceof PGPOnePassSignatureList;
            if (packet instanceof PGPOnePassSignatureList signatures) {
                if (signatures.size() != 1) throw new PGPException("Expected one OpenPGP signer.");
                if (sender != null) {
                    signature = signatures.get(0);
                    if (!signature.getKeyIdentifier().matches(sender.key().getKeyIdentifier())
                            || !strongHash(signature.getHashAlgorithm())) throw new PGPException("Unexpected OpenPGP signer or hash.");
                    signature.init(new JcaPGPContentVerifierBuilderProvider().setProvider(PROVIDER), sender.key());
                }
                packet = inner.nextObject();
            } else if (sender != null) throw new PGPException("The sender signature is required.");
            if (!(packet instanceof PGPLiteralData literal)) throw new PGPException("Expected an OpenPGP data payload.");
            InputStream payload = literal.getInputStream();
            byte[] buffer = new byte[BUFFER];
            long size = 0;
            for (int read; (read = payload.read(buffer)) != -1; ) {
                size += read;
                if (size > maxBytes) throw new IOException("Decrypted file exceeds the upload limit.");
                target.write(buffer, 0, read);
                if (signature != null) signature.update(buffer, 0, read);
            }
            if (signed) {
                if (!(inner.nextObject() instanceof PGPSignatureList signatures) || signatures.size() != 1
                        || signature != null && !signature.verify(signatures.get(0))) {
                    throw new PGPException("Invalid OpenPGP signature.");
                }
            }
            if (inner.nextObject() != null) throw new PGPException("Unexpected trailing OpenPGP packets.");
            if (!selected.isAEAD() && !selected.verify()) throw new PGPException("OpenPGP integrity verification failed.");
            if (selected.isAEAD() && decrypted.read() != -1) throw new PGPException("Unexpected trailing encrypted data.");
        }
    }

    private static boolean strongHash(int hash) {
        return hash == HashAlgorithmTags.SHA256 || hash == HashAlgorithmTags.SHA384 || hash == HashAlgorithmTags.SHA512
                || hash == HashAlgorithmTags.SHA224;
    }

    private static boolean signingAlgorithm(int algorithm) {
        return switch (algorithm) { case 1, 3, 17, 19, 22, 27, 28 -> true; default -> false; };
    }

    private static boolean bound(PGPPublicKey primary, PGPPublicKey subkey) throws PGPException {
        var signatures = subkey.getSignaturesOfType(PGPSignature.SUBKEY_BINDING);
        while (signatures.hasNext()) {
            var signature = signatures.next();
            if (!strongHash(signature.getHashAlgorithm())) continue;
            signature.init(new JcaPGPContentVerifierBuilderProvider().setProvider(PROVIDER), primary);
            if (signature.verifyCertification(primary, subkey)) return true;
        }
        return false;
    }

    private static Instant expiry(PGPPublicKey key) {
        return key.getValidSeconds() == 0 ? null : key.getCreationTime().toInstant().plusSeconds(key.getValidSeconds());
    }

    private static Instant earlier(Instant first, Instant second) {
        if (first == null) return second;
        if (second == null) return first;
        return first.isBefore(second) ? first : second;
    }

    private static JcaPGPObjectFactory packets(InputStream input) { return new JcaPGPObjectFactory(input); }
    private static InputStream bytes(String armor) { return new ByteArrayInputStream(armor.getBytes(StandardCharsets.UTF_8)); }
}
