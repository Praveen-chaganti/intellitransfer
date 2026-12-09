package com.intellitransfer.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.Date;

import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.junit.jupiter.api.Test;

class OpenPgpTest {
    private static final BouncyCastleProvider BC = new BouncyCastleProvider();
    private final OpenPgp pgp = new OpenPgp();

    @Test
    void streamsAProtectedSignedPayloadAndRejectsTampering() throws Exception {
        var material = key();
        var recipient = pgp.certificate(material.publicArmor(),true);
        var signer = pgp.certificate(material.publicArmor(),false);
        assertThat(recipient.key().isMasterKey()).isFalse();
        var encryption = pgp.privateKey(material.secretArmor(),new char[0],recipient);
        var signing = pgp.privateKey(material.secretArmor(),new char[0],signer);

        byte[] input = "id,amount\n401,12.75\n".repeat(6000).getBytes(StandardCharsets.UTF_8);
        var encrypted = new ByteArrayOutputStream();
        pgp.encrypt(new ByteArrayInputStream(input),encrypted,recipient,signing);
        byte[] ciphertext = encrypted.toByteArray();
        var decrypted = new ByteArrayOutputStream();
        pgp.decrypt(new ByteArrayInputStream(ciphertext),decrypted,encryption,signer,input.length);
        assertThat(decrypted.toByteArray()).containsExactly(input);
        assertThatThrownBy(() -> pgp.decrypt(new ByteArrayInputStream(ciphertext),new ByteArrayOutputStream(),
                encryption,signer,24)).hasMessageContaining("upload limit");
        ciphertext[ciphertext.length-3] ^= 1;
        assertThatThrownBy(() -> pgp.decrypt(new ByteArrayInputStream(ciphertext),new ByteArrayOutputStream(),
                encryption,signer,input.length)).isInstanceOf(Exception.class);
    }

    @Test
    void rejectsUnsignedDataWhenASignatureIsRequired() throws Exception {
        var material = key();
        var recipient = pgp.certificate(material.publicArmor(),true);
        var sender = pgp.certificate(material.publicArmor(),false);
        var encrypted = new ByteArrayOutputStream();
        pgp.encrypt(new ByteArrayInputStream(new byte[32]),encrypted,recipient,null);
        var decryption = pgp.privateKey(material.secretArmor(),new char[0],recipient);
        assertThatThrownBy(() -> pgp.decrypt(new ByteArrayInputStream(encrypted.toByteArray()),new ByteArrayOutputStream(),
                decryption,sender,1024)).hasMessageContaining("sender signature is required");
    }

    private record Material(String publicArmor, String secretArmor) {}

    private static Material key() throws Exception {
        var rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        var primary = new JcaPGPKeyPair(PublicKeyAlgorithmTags.RSA_SIGN,rsa.generateKeyPair(),new Date());
        var subkey = new JcaPGPKeyPair(PublicKeyAlgorithmTags.RSA_ENCRYPT,rsa.generateKeyPair(),new Date());
        var calculator = new JcaPGPDigestCalculatorProviderBuilder().setProvider(BC).build().get(HashAlgorithmTags.SHA1);
        var signer = new JcaPGPContentSignerBuilder(PublicKeyAlgorithmTags.RSA_SIGN,HashAlgorithmTags.SHA256).setProvider(BC);
        var generator = new PGPKeyRingGenerator(PGPSignature.POSITIVE_CERTIFICATION,primary,"Synthetic QA",
                calculator,null,null,signer,null);
        generator.addSubKey(subkey);
        var publicArmor = new ByteArrayOutputStream();
        var secretArmor = new ByteArrayOutputStream();
        try (var out = new ArmoredOutputStream(publicArmor)) { generator.generatePublicKeyRing().encode(out); }
        try (var out = new ArmoredOutputStream(secretArmor)) { generator.generateSecretKeyRing().encode(out); }
        return new Material(publicArmor.toString(StandardCharsets.US_ASCII),secretArmor.toString(StandardCharsets.US_ASCII));
    }
}
