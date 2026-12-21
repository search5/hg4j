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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.model.SignatureEntry;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.PGPUserAttributeSubpacketVectorGenerator;
import org.junit.jupiter.api.Test;

/**
 * Compares unusual key and signature shapes against the {@code sigs} command of a real hg backed by gpg: a NUL and a
 * very long user id, a photo attribute, a key without a user id, an expiring user id certification, a signature without
 * a creation time, the same key id in two keyrings, and keys of several MiB. The keys are built with BouncyCastle and
 * hg supplies the expected verdicts.
 */
class SigKeyShapesHgTest {
    private record Case(String name, byte[] key, byte[] signature) {}

    private static byte[] cat(byte[]... parts) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.write(p);
        }
        return o.toByteArray();
    }

    private static byte[] photoKey(KeyForge.Forged f, int bytes) throws Exception {
        PGPUserAttributeSubpacketVectorGenerator a = new PGPUserAttributeSubpacketVectorGenerator();
        a.setImageAttribute(1, new byte[bytes]);
        var attribute = a.generate();
        PGPSignatureGenerator g = new PGPSignatureGenerator(KeyForge.signer(), f.master().getPublicKey());
        g.init(PGPSignature.POSITIVE_CERTIFICATION, f.master().getPrivateKey());
        PGPPublicKeyRing ring = new PGPPublicKeyRing(f.pub(), new org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator());
        PGPPublicKey pub = PGPPublicKey.addCertification(ring.getPublicKey(), attribute,
                g.generateCertification(attribute, ring.getPublicKey()));
        return KeyForge.withExtraCert(ring, pub);
    }

    /** Builds a key whose user id certification carries a signature expiration time (subpacket 3). */
    private static byte[] expiredUidKey(org.bouncycastle.openpgp.PGPKeyPair master, String uid) throws Exception {
        PGPSignatureSubpacketGenerator h = new PGPSignatureSubpacketGenerator();
        h.setKeyFlags(false, org.bouncycastle.bcpg.sig.KeyFlags.CERTIFY_OTHER | org.bouncycastle.bcpg.sig.KeyFlags.SIGN_DATA);
        h.setSignatureCreationTime(false, KeyForge.CREATED);
        h.setSignatureExpirationTime(false, 3600);
        PGPSignatureGenerator g = new PGPSignatureGenerator(KeyForge.signer(), master.getPublicKey());
        g.init(PGPSignature.POSITIVE_CERTIFICATION, master.getPrivateKey());
        g.setHashedSubpackets(h.generate());
        PGPPublicKey pub = PGPPublicKey.addCertification(master.getPublicKey(), uid, g.generateCertification(uid, master.getPublicKey()));
        return new PGPPublicKeyRing(List.of(pub)).getEncoded();
    }

    /**
     * Signs with a version 4 EdDSA signature that has no creation-time subpacket. The library generator always adds
     * one, so the hashed area is assembled by hand without it.
     */
    private static byte[] signWithoutTime(org.bouncycastle.openpgp.PGPKeyPair k, byte[] text) throws Exception {
        long id = k.getPublicKey().getKeyID();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        head.write(new byte[] {4, 0, 22, 8, 0, 0});
        byte[] h = head.toByteArray();
        var signer = KeyForge.signer().build(PGPSignature.BINARY_DOCUMENT, k.getPrivateKey());
        var out = signer.getOutputStream();
        out.write(text);
        out.write(h);
        out.write(new byte[] {4, (byte) 0xff, 0, 0, 0, (byte) h.length});
        out.close();
        byte[] raw = signer.getSignature();
        byte[] digest = signer.getDigest();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(h);
        body.write(new byte[] {0, 10, 9, 16});
        for (int s = 56; s >= 0; s -= 8) {
            body.write((int) (id >>> s));
        }
        body.write(digest, 0, 2);
        for (int half = 0; half < 2; half++) {
            java.math.BigInteger v = new java.math.BigInteger(1, java.util.Arrays.copyOfRange(raw, half * 32, half * 32 + 32));
            body.write(v.bitLength() >> 8);
            body.write(v.bitLength() & 0xff);
            byte[] b = v.toByteArray();
            int from = b[0] == 0 ? 1 : 0;
            body.write(b, from, b.length - from);
        }
        byte[] b = body.toByteArray();
        return cat(new byte[] {(byte) 0xc2, (byte) b.length}, b);
    }

    /**
     * Same key id in two keyrings: a ring that attaches another party's signing key as a subkey (a cross-certification
     * cannot be built) is listed first, yet the signature is still judged by the fingerprint and user id of its
     * original owner.
     */
    @Test
    void aKeyAttachedToAnotherRingDoesNotTakeOverItsSignatures() throws Exception {
        KeyForge.Forged victim = KeyForge.ring("victim <v@example.test>", KeyForge.Sub.NONE);
        KeyForge.Forged other = KeyForge.ring("other <e@example.test>", KeyForge.Sub.NONE);
        PGPSignatureSubpacketGenerator flags = new PGPSignatureSubpacketGenerator();
        flags.setKeyFlags(false, org.bouncycastle.bcpg.sig.KeyFlags.SIGN_DATA);
        other.gen().addSubKey(victim.master(), flags.generate(), null);
        byte[] attached = other.gen().generatePublicKeyRing().getEncoded();
        byte[] text = ("0".repeat(40) + "\n").getBytes(StandardCharsets.US_ASCII);
        byte[] signature = KeyForge.sign(victim.signing(), PGPSignature.BINARY_DOCUMENT, text);
        for (List<byte[]> keys : List.of(List.of(attached, victim.pub()), List.of(victim.pub(), attached))) {
            var results = SigVerifier.verify(PublicKeys.load(keys, w -> {}), signature, text, Instant.now());
            assertThat(results).hasSize(1);
            assertThat(results.get(0).status()).isEqualTo(SigStatus.GOOD);
            assertThat(results.get(0).fingerprint()).isEqualTo(victim.masterFingerprint());
        }
    }

    @Test
    void unusualKeysAreJudgedLikeRealHg() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/gpg")) && Files.isExecutable(Path.of("/usr/bin/hg")));
        try (SigLab lab = new SigLab()) {
            byte[] text = (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII);
            List<Case> cases = new ArrayList<>();
            for (var shape : List.of(new String[] {"nul-uid", "a\0b <n@example.test>"}, new String[] {"long-uid-1900", "u".repeat(1900)},
                    new String[] {"long-uid-5000", "u".repeat(5000)}, new String[] {"empty-uid", ""})) {
                KeyForge.Forged f = KeyForge.ring(shape[1], KeyForge.Sub.NONE);
                cases.add(new Case(shape[0], f.pub(), KeyForge.sign(f.signing(), PGPSignature.BINARY_DOCUMENT, text)));
            }
            KeyForge.Forged photo = KeyForge.ring("photo <p@example.test>", KeyForge.Sub.NONE);
            cases.add(new Case("photo", photoKey(photo, 3000), KeyForge.sign(photo.signing(), PGPSignature.BINARY_DOCUMENT, text)));
            cases.add(new Case("photo-3mib", photoKey(photo, 3 << 20), KeyForge.sign(photo.signing(), PGPSignature.BINARY_DOCUMENT, text)));
            var master = KeyForge.pair();
            ByteArrayOutputStream bare = new ByteArrayOutputStream();
            new PGPPublicKeyRing(List.of(master.getPublicKey())).encode(bare);
            cases.add(new Case("no-uid", bare.toByteArray(), KeyForge.sign(master.getPrivateKey(), PGPSignature.BINARY_DOCUMENT, text)));
            var old = KeyForge.pair();
            cases.add(new Case("expired-uid-cert", expiredUidKey(old, "old <o@example.test>"),
                    KeyForge.sign(old.getPrivateKey(), PGPSignature.BINARY_DOCUMENT, text)));
            KeyForge.Forged plain = KeyForge.ring("plain <q@example.test>", KeyForge.Sub.NONE);
            cases.add(new Case("no-creation-time", plain.pub(), signWithoutTime(plain.master(), text)));

            List<String> report = new ArrayList<>();
            for (Case c : cases) {
                Path keyHome = lab.newHome();
                SigLab.Result imported = lab.gpgFull(keyHome, c.key(), "--import");
                Path r = lab.newRepo("k-" + c.name());
                lab.writeLocal(r, lab.node0 + " 0 " + SigLab.b64(c.signature()) + "\n");
                SigLab.HgSigs hg = lab.hgSigs(r, keyHome);
                List<SignatureEntry> es = lab.lib(r, Instant.now(), List.of(c.key()));
                String uid = es.isEmpty() || es.get(0).userId() == null ? "-" : es.get(0).userId();
                // gpg discards a very long user id (it accepts up to 2038 bytes) and cannot use the key, and this
                // server does not read a key whose photo attribute exceeds 2 MiB, so those two cases are excluded from
                // the comparison with hg.
                if (!c.name().equals("long-uid-5000") && !c.name().equals("photo-3mib")) {
                    assertThat(SigLab.valid(es)).as(c.name() + " " + hg.out()).isEqualTo(hg.valid());
                } else {
                    assertThat(SigLab.valid(es)).as(c.name()).isEqualTo(c.name().equals("photo-3mib") ? 0 : 1);
                }
                report.add(c.name() + " | gpg import rc=" + imported.rc() + " | hg rc=" + hg.rc() + " valid=" + hg.valid() + " "
                        + hg.out().strip().replace('\n', ' ').replaceAll("(.)\\1{20,}", "$1...") + " | ours "
                        + es.stream().map(e -> e.status().name()).toList() + " uid=" + uid.replaceAll("(.)\\1{20,}", "$1..."));
                // A negative evaluation time must still produce a status without throwing.
                assertThat(lab.lib(r, Instant.ofEpochSecond(-1), List.of(c.key()))).hasSameSizeAs(es);
            }
            System.out.println(String.join("\n", report));
        }
    }
}
