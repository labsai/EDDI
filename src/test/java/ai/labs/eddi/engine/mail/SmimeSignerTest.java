/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cms.CMSException;
import org.bouncycastle.cms.SignerInformation;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder;
import org.bouncycastle.mail.smime.SMIMESigned;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S/MIME clear-signing of a rendered message, verified with Bouncy Castle's own
 * {@link SMIMESigned} — independent of {@link SmimeSigner#verify}.
 */
public class SmimeSignerTest {

    private static final String ADDRESS = "agent@contoso.com";

    public static byte[] rendered(String text) {
        return PlainTextMailRenderer.render(new OutboundMail(new MailAddress(ADDRESS, "Agent"), List.of(new MailAddress("alice@partner.com", null)),
                List.of(), "Re: Offer", text, "<eddi.0000@contoso.com>", "<orig@partner.com>", List.of("<orig@partner.com>"),
                OutboundMail.Kind.AUTO_REPLIED, Instant.parse("2026-11-21T10:00:00Z"))).mime();
    }

    static MimeMessage parse(byte[] raw) throws Exception {
        return new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(raw));
    }

    /**
     * Verifies with Bouncy Castle directly; returns whether every signer verifies.
     */
    public static boolean bouncyCastleVerifies(byte[] raw) throws Exception {
        MimeMessage message = parse(raw);
        SMIMESigned signed = new SMIMESigned((MimeMultipart) message.getContent());
        Collection<SignerInformation> signers = signed.getSignerInfos().getSigners();
        if (signers.isEmpty()) {
            return false;
        }
        for (SignerInformation signer : signers) {
            @SuppressWarnings("unchecked")
            Collection<X509CertificateHolder> certificates = signed.getCertificates().getMatches(signer.getSID());
            try {
                if (!signer.verify(new JcaSimpleSignerInfoVerifierBuilder().build(certificates.iterator().next()))) {
                    return false;
                }
            } catch (CMSException e) {
                // A digest mismatch is thrown, not returned.
                return false;
            }
        }
        return true;
    }

    @Nested
    class Signing {

        @Test
        void producesMultipartSignedSha256ThatBouncyCastleVerifies() throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS));
            byte[] signed = SmimeSigner.sign(rendered("Here is the offer.\nPrices in EUR, incl. Umlaute: äöü."), issued.identity());

            MimeMessage message = parse(signed);
            assertTrue(message.isMimeType("multipart/signed"), message.getContentType());
            String contentType = message.getContentType().toLowerCase();
            assertTrue(contentType.contains("application/pkcs7-signature"), contentType);
            assertTrue(contentType.contains("micalg=sha-256"), contentType);
            assertTrue(bouncyCastleVerifies(signed));
        }

        @Test
        void keepsTheMessageHeadersAndTheText() throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS));
            byte[] original = rendered("Hello Alice");
            MimeMessage before = parse(original);
            MimeMessage after = parse(SmimeSigner.sign(original, issued.identity()));

            assertEquals(before.getMessageID(), after.getMessageID());
            assertEquals(before.getHeader("In-Reply-To")[0], after.getHeader("In-Reply-To")[0]);
            assertEquals(before.getHeader("Auto-Submitted")[0], after.getHeader("Auto-Submitted")[0]);
            assertEquals(before.getSubject(), after.getSubject());
            assertEquals(before.getFrom()[0].toString(), after.getFrom()[0].toString());
            MimeMultipart parts = (MimeMultipart) after.getContent();
            assertEquals(2, parts.getCount());
            assertTrue(parts.getBodyPart(0).isMimeType("text/plain"));
            assertTrue(parts.getBodyPart(0).getContent().toString().contains("Hello Alice"));
        }

        @Test
        void signsWithAnEcKeyToo() throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS).ec());
            byte[] signed = SmimeSigner.sign(rendered("EC signed"), issued.identity());
            assertTrue(bouncyCastleVerifies(signed));
            assertEquals(SmimeSigner.Verification.VERIFIED, SmimeSigner.verify(signed).verification());
        }

        @Test
        @DisplayName("P-256 keeps SHA-256; P-384 signs with SHA-384 and P-521 with SHA-512, the micalg says so, and the CMS verifies")
        void digestFollowsTheCurve() throws Exception {
            assertDigest("secp256r1", "sha-256", "2.16.840.1.101.3.4.2.1", "1.2.840.10045.4.3.2");
            assertDigest("secp384r1", "sha-384", "2.16.840.1.101.3.4.2.2", "1.2.840.10045.4.3.3");
            assertDigest("secp521r1", "sha-512", "2.16.840.1.101.3.4.2.3", "1.2.840.10045.4.3.4");
        }

        private void assertDigest(String curve, String micalg, String digestOid, String signatureOid) throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS).ec(), SmimeTestCertificates.ecKey(curve));
            byte[] signed = SmimeSigner.sign(rendered("EC signed on " + curve), issued.identity());

            String contentType = parse(signed).getContentType().toLowerCase();
            assertTrue(contentType.contains("micalg=" + micalg), curve + ": " + contentType);
            SignerInformation signer = new SMIMESigned((MimeMultipart) parse(signed).getContent()).getSignerInfos().getSigners().iterator()
                    .next();
            assertEquals(digestOid, signer.getDigestAlgOID(), curve + " digest");
            assertEquals(signatureOid, signer.getEncryptionAlgOID(), curve + " signature algorithm");
            assertTrue(bouncyCastleVerifies(signed), curve);
            assertEquals(SmimeSigner.Verification.VERIFIED, SmimeSigner.verify(signed).verification(), curve);
        }

        @Test
        @DisplayName("RSA stays SHA256withRSA whatever its size")
        void rsaStaysSha256() throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS), SmimeTestCertificates.rsaKey(3072));
            byte[] signed = SmimeSigner.sign(rendered("RSA 3072"), issued.identity());
            assertTrue(parse(signed).getContentType().toLowerCase().contains("micalg=sha-256"));
            assertTrue(bouncyCastleVerifies(signed));
            assertEquals("SHA256withRSA", SmimeSigner.algorithmFor(issued.identity()));
        }

        @Test
        @DisplayName("format=flowed trailing spaces are quoted-printable inside the signed part: a relay that strips them breaks nothing")
        void trailingSpacesSurviveARelayThatStripsThem() throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS));
            String paragraph = "Thank you for your request. We have checked the stock levels in all three warehouses and can confirm "
                    + "that the full quantity ships on Monday, with delivery expected two working days later.";
            byte[] original = rendered(paragraph + "\n\nRegards");
            String unsigned = new String(original, StandardCharsets.ISO_8859_1);
            // The precondition the test depends on: the flowed body has soft-wrapped lines
            // ending in a space, sent 7bit.
            assertTrue(unsigned.contains(" \r\n"), "the fixture must soft-wrap");
            assertTrue(unsigned.toLowerCase().contains("content-transfer-encoding: 7bit"), unsigned);

            byte[] signed = SmimeSigner.sign(original, issued.identity());
            String text = new String(signed, StandardCharsets.ISO_8859_1);
            MimeBodyPart content = (MimeBodyPart) ((MimeMultipart) parse(signed).getContent()).getBodyPart(0);
            assertEquals("quoted-printable", content.getEncoding());
            String signedPart;
            try (var raw = content.getRawInputStream()) {
                signedPart = new String(raw.readAllBytes(), StandardCharsets.ISO_8859_1);
            }
            assertFalse(signedPart.contains(" \r\n") || signedPart.contains("\t\r\n") || signedPart.endsWith(" "),
                    "no raw trailing whitespace in the signed part");
            assertTrue(signedPart.contains("=20\r\n"), "the trailing spaces are encoded");

            byte[] relayed = text.replaceAll("[ \t]+\r\n", "\r\n").getBytes(StandardCharsets.ISO_8859_1);
            assertTrue(bouncyCastleVerifies(relayed), "the signature survives a whitespace-stripping relay");
            assertEquals(SmimeSigner.Verification.VERIFIED, SmimeSigner.verify(relayed).verification());
            MimeMultipart parts = (MimeMultipart) parse(relayed).getContent();
            assertTrue(parts.getBodyPart(0).isMimeType("text/plain"));
            assertTrue(parts.getBodyPart(0).getContentType().toLowerCase().contains("format=flowed"), parts.getBodyPart(0).getContentType());
            assertEquals(parse(original).getContent().toString(), parts.getBodyPart(0).getContent().toString(), "the recipient reads the same text");
        }

        @Test
        @DisplayName("the signature does not advertise SMIMECapabilities: EDDI cannot read mail encrypted to it")
        void advertisesNoEncryptionCapabilities() throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS));
            SMIMESigned signed = new SMIMESigned((MimeMultipart) parse(SmimeSigner.sign(rendered("caps"), issued.identity())).getContent());
            SignerInformation signer = signed.getSignerInfos().getSigners().iterator().next();
            assertNull(signer.getSignedAttributes().get(new ASN1ObjectIdentifier("1.2.840.113549.1.9.15")), "no SMIMECapabilities attribute");
        }

        @Test
        void carriesTheCertificateChain() throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS));
            MimeMessage message = parse(SmimeSigner.sign(rendered("chain"), issued.identity()));
            SMIMESigned signed = new SMIMESigned((MimeMultipart) message.getContent());
            assertEquals(2, signed.getCertificates().getMatches(null).size());
        }
    }

    @Nested
    class Verifying {

        @Test
        void readsItsOwnSignatureAndTheSignerAddress() throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS));
            var result = SmimeSigner.verify(SmimeSigner.sign(rendered("x"), issued.identity()));
            assertEquals(SmimeSigner.Verification.VERIFIED, result.verification());
            assertEquals(List.of(ADDRESS), result.signerAddresses());
            assertEquals(issued.chain(), result.certificates(), "the signer's certificate first, then the rest of the chain");
        }

        @Test
        void anUnsignedMessageIsNotSigned() {
            assertEquals(SmimeSigner.Verification.NOT_SIGNED, SmimeSigner.verify(rendered("plain")).verification());
        }

        @Test
        void aChangedBodyDoesNotVerify() throws Exception {
            var issued = SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(ADDRESS));
            String signed = new String(SmimeSigner.sign(rendered("Pay 100 EUR to account A"), issued.identity()), StandardCharsets.ISO_8859_1);
            assertTrue(signed.contains("Pay 100 EUR"));
            byte[] tampered = signed.replace("Pay 100 EUR", "Pay 900 EUR").getBytes(StandardCharsets.ISO_8859_1);

            assertFalse(bouncyCastleVerifies(tampered));
            assertEquals(SmimeSigner.Verification.INVALID, SmimeSigner.verify(tampered).verification());
        }
    }
}
