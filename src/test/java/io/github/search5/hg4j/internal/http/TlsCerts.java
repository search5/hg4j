/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.internal.http;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Certificate;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.TBSCertificate;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;

/**
 * Test-only generator of throwaway certificates. It adds no new dependency: it uses only the ASN.1 classes already
 * present in bcprov and the JDK's signature support. A test builds a CA and server certificates itself, installs them
 * in the server (Tomcat or Jetty), and hands the CA's PEM file to the clients (this library's pull and a real hg).
 */
final class TlsCerts {
    private static long serial = 1000;

    private TlsCerts() {}

    /** A key pair together with its certificate. */
    record Identity(KeyPair keys, X509Certificate cert) {
        String pem() {
            return TlsCerts.pem(cert);
        }

        /** The SHA-256 of the DER-encoded certificate as lowercase hex. */
        String sha256() throws GeneralSecurityException {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
        }

        String sha512() throws GeneralSecurityException {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(cert.getEncoded()));
        }

        String sha1() throws GeneralSecurityException {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(cert.getEncoded()));
        }
    }

    static String pem(X509Certificate c) {
        try {
            return "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(c.getEncoded())
                    + "\n-----END CERTIFICATE-----\n";
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static Path writePem(Path file, Identity... ids) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Identity i : ids) {
            sb.append(i.pem());
        }
        Files.writeString(file, sb.toString(), StandardCharsets.US_ASCII);
        return file;
    }

    /** Creates a self-signed CA. */
    static Identity ca(String name) throws GeneralSecurityException, IOException {
        return make(name, null, List.of(), true, new Date(System.currentTimeMillis() - 3_600_000L), new Date(System.currentTimeMillis() + 86_400_000L));
    }

    /** Creates a server certificate signed by the CA; each entry of {@code sans} has the form {@code IP:127.0.0.1} or {@code DNS:name}. */
    static Identity server(Identity ca, String name, List<String> sans) throws GeneralSecurityException, IOException {
        return make(name, ca, sans, false, new Date(System.currentTimeMillis() - 3_600_000L), new Date(System.currentTimeMillis() + 86_400_000L));
    }

    /** Creates a CA-signed server certificate whose validity period has already ended. */
    static Identity expiredServer(Identity ca, String name, List<String> sans) throws GeneralSecurityException, IOException {
        return make(name, ca, sans, false, new Date(System.currentTimeMillis() - 7_200_000L), new Date(System.currentTimeMillis() - 3_600_000L));
    }

    private static synchronized Identity make(String name, Identity issuer, List<String> sans, boolean ca, Date from, Date to)
            throws GeneralSecurityException, IOException {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(256);
        KeyPair kp = kpg.generateKeyPair();
        V3TBSCertificateGenerator g = new V3TBSCertificateGenerator();
        g.setSerialNumber(new ASN1Integer(BigInteger.valueOf(serial++)));
        X500Name subject = new X500Name("CN=" + name);
        g.setIssuer(issuer == null ? subject : new X500Name(issuer.cert.getSubjectX500Principal().getName()));
        g.setStartDate(new Time(from));
        g.setEndDate(new Time(to));
        g.setSubject(subject);
        g.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(kp.getPublic().getEncoded()));
        AlgorithmIdentifier alg = new AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256);
        g.setSignature(alg);
        ExtensionsGenerator eg = new ExtensionsGenerator();
        eg.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
        if (ca) {
            eg.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
        } else {
            eg.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyAgreement));
            eg.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
            if (!sans.isEmpty()) {
                GeneralName[] names = new GeneralName[sans.size()];
                for (int i = 0; i < names.length; i++) {
                    String s = sans.get(i);
                    names[i] = s.startsWith("IP:") ? new GeneralName(GeneralName.iPAddress, s.substring(3))
                            : new GeneralName(GeneralName.dNSName, s.substring(4));
                }
                eg.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names));
            }
        }
        g.setExtensions(eg.generate());
        TBSCertificate tbs = g.generateTBSCertificate();
        Signature sig = Signature.getInstance("SHA256withECDSA");
        PrivateKey signer = issuer == null ? kp.getPrivate() : issuer.keys.getPrivate();
        sig.initSign(signer);
        sig.update(tbs.getEncoded(ASN1Encoding.DER));
        ASN1EncodableVector v = new ASN1EncodableVector();
        v.add(tbs);
        v.add(alg);
        v.add(new DERBitString(sig.sign()));
        byte[] der = Certificate.getInstance(new DERSequence(v)).getEncoded(ASN1Encoding.DER);
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
        return new Identity(kp, cert);
    }

    /** Writes the server key and its certificate chain to a PKCS12 file protected by the password {@code changeit}. */
    static Path keystore(Path file, Identity server, Identity... chain) throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        X509Certificate[] c = new X509Certificate[1 + chain.length];
        c[0] = server.cert;
        for (int i = 0; i < chain.length; i++) {
            c[i + 1] = chain[i].cert;
        }
        ks.setKeyEntry("server", server.keys.getPrivate(), "changeit".toCharArray(), c);
        try (var out = Files.newOutputStream(file)) {
            ks.store(out, "changeit".toCharArray());
        }
        return file;
    }
}
