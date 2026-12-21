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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SignatureEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** S12 section 11 item 2: compares key defects (a subkey without cross-certification, no self-signature, a forged revocation, a designated revoker) against gpg and real hg (no expected answer). */
@Tag("serial")
@SuppressWarnings("deprecation") // test tool
class S12KeyDefectsHgTest {
    /** The expected status taken from what real gpg and hg showed (gpg's ERRSIG maps to UNKNOWN_KEY or UNSUPPORTED, REVKEYSIG to REVOKED). */
    private static final Map<String, String> EXPECTED = new LinkedHashMap<>();

    static {
        EXPECTED.put("sub-with-backsig", "GOOD");
        EXPECTED.put("sub-no-backsig", "UNKNOWN_KEY");
        EXPECTED.put("sub-bad-backsig", "UNKNOWN_KEY");
        EXPECTED.put("sub-no-sign-flag", "UNKNOWN_KEY");
        EXPECTED.put("master-only", "GOOD");
        EXPECTED.put("master-text-type-1", "GOOD");
        for (String t : new String[] {"2", "10", "13", "18", "1f", "20", "28", "30", "40"}) {
            EXPECTED.put("master-type-" + t, "UNSUPPORTED");
        }
        EXPECTED.put("no-self-signature", "UNKNOWN_KEY");
        EXPECTED.put("forged-revocation-claims-issuer", "GOOD");
        EXPECTED.put("foreign-revocation", "GOOD");
        EXPECTED.put("self-revocation", "REVOKED");
        EXPECTED.put("designated-revoker-not-yet-revoking", "GOOD");
        EXPECTED.put("designated-revoker-revokes", "REVOKED");
        EXPECTED.put("designated-revoker-revokes-revoker-key-absent", "GOOD");
    }

    private record Scenario(String name, List<byte[]> keys, byte[] sig) {}

    @Test
    void keyDefectsAgainstGpgAndHg() throws Exception {
        assumeThat(TestHg.available() && Files.isExecutable(Path.of("/usr/bin/gpg"))).isTrue();
        try (SigLab lab = new SigLab()) {
            byte[] text = (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII);
            List<Scenario> all = new ArrayList<>();
            var ctl = KeyForge.ring("ctl <ctl@example.test>", KeyForge.Sub.WITH_BACKSIG);
            all.add(new Scenario("sub-with-backsig", List.of(ctl.pub()), KeyForge.sign(ctl.signing(), 0, text)));
            var nob = KeyForge.ring("nob <nob@example.test>", KeyForge.Sub.NO_BACKSIG);
            all.add(new Scenario("sub-no-backsig", List.of(nob.pub()), KeyForge.sign(nob.signing(), 0, text)));
            var bad = KeyForge.ring("bad <bad@example.test>", KeyForge.Sub.BAD_BACKSIG);
            all.add(new Scenario("sub-bad-backsig", List.of(bad.pub()), KeyForge.sign(bad.signing(), 0, text)));
            var nof = KeyForge.ring("nof <nof@example.test>", KeyForge.Sub.NO_SIGN_FLAG);
            all.add(new Scenario("sub-no-sign-flag", List.of(nof.pub()), KeyForge.sign(nof.signing(), 0, text)));
            var plain = KeyForge.ring("plain <plain@example.test>", KeyForge.Sub.NONE);
            all.add(new Scenario("master-only", List.of(plain.pub()), KeyForge.sign(plain.signing(), 0, text)));
            all.add(new Scenario("master-text-type-1", List.of(plain.pub()), KeyForge.sign(plain.signing(), 1, text)));
            for (int type : new int[] {2, 0x10, 0x13, 0x18, 0x1f, 0x20, 0x28, 0x30, 0x40}) {
                all.add(new Scenario("master-type-" + Integer.toHexString(type), List.of(plain.pub()), KeyForge.sign(plain.signing(), type, text)));
            }
            // a primary key without a self-signature
            var bare = KeyForge.ring("bare <bare@example.test>", KeyForge.Sub.NONE);
            all.add(new Scenario("no-self-signature", List.of(KeyForge.bareKeyWithUid(bare.master(), "bare <bare@example.test>")),
                    KeyForge.sign(bare.signing(), 0, text)));
            // a forged revocation: another key signed it but the issuer is written as the primary key
            var victim = KeyForge.ring("victim <v@example.test>", KeyForge.Sub.NONE);
            var other = KeyForge.ring("other <o@example.test>", KeyForge.Sub.NONE);
            all.add(new Scenario("forged-revocation-claims-issuer", List.of(revoke(victim, other, true)),
                    KeyForge.sign(victim.signing(), 0, text)));
            all.add(new Scenario("foreign-revocation", List.of(revoke(victim, other, false)), KeyForge.sign(victim.signing(), 0, text)));
            all.add(new Scenario("self-revocation", List.of(revoke(victim, victim, true)), KeyForge.sign(victim.signing(), 0, text)));
            // a designated revoker
            var target = KeyForge.ring("target <t@example.test>", KeyForge.Sub.NONE);
            var revoker = KeyForge.ring("revoker <r@example.test>", KeyForge.Sub.NONE);
            byte[] designated = designate(target, revoker);
            all.add(new Scenario("designated-revoker-not-yet-revoking", List.of(designated, revoker.pub()),
                    KeyForge.sign(target.signing(), 0, text)));
            byte[] revoked = revokeBy(designated, target, revoker);
            all.add(new Scenario("designated-revoker-revokes", List.of(revoked, revoker.pub()), KeyForge.sign(target.signing(), 0, text)));
            all.add(new Scenario("designated-revoker-revokes-revoker-key-absent", List.of(revoked), KeyForge.sign(target.signing(), 0, text)));

            List<String> report = new ArrayList<>();
            for (Scenario s : all) {
                Path home = lab.newHome();
                lab.importKeys(home, s.keys().toArray(byte[][]::new));
                Path sigFile = lab.root.resolve("sig-" + report.size());
                Files.write(sigFile, s.sig());
                var g = lab.gpgFull(home, text, "--status-fd", "1", "--verify", sigFile.toString(), "-");
                String status = new String(g.out(), StandardCharsets.ISO_8859_1).lines().filter(l -> l.startsWith("[GNUPG:] "))
                        .map(l -> l.split(" ")[1]).filter(k -> !k.equals("NEWSIG") && !k.equals("KEY_CONSIDERED")).reduce((a, b) -> a + "," + b)
                        .orElse("-");
                Path r = lab.newRepo("c" + report.size());
                lab.writeLocal(r, lab.node0 + " 0 " + SigLab.b64(s.sig()) + "\n");
                var hg = lab.hgSigs(r, home);
                List<SignatureEntry> mine = lab.lib(r, Instant.now(), s.keys());
                assertThat(SigLab.valid(mine) > 0).as(s.name() + ": hg 와 유효 여부").isEqualTo(hg.valid() > 0);
                assertThat(mine).hasSize(1);
                assertThat(mine.stream().map(x -> x.status().name()).toList()).as(s.name()).allMatch(x -> x.startsWith(EXPECTED.get(s.name())));
                report.add(String.format("%-44s gpg=%s hg valid=%d rc=%d | lib %s", s.name(), status, hg.valid(), hg.rc(),
                        mine.stream().map(x -> x.status().name() + (x.userId() == null ? "" : "(" + x.userId() + ")")).toList()));
            }
            Files.writeString(Path.of(System.getProperty("user.dir"), "build", "s12-keydefects.txt"), String.join("\n", report) + "\n");
            assertThat(report).isNotEmpty();
        }
    }

    /** A public key with a revocation signature added. With claimMaster the issuer key id is written as the primary key (the signature is the revoker's). */
    private static byte[] revoke(KeyForge.Forged victim, KeyForge.Forged revoker, boolean claimMaster) throws Exception {
        PGPPublicKeyRing ring = new PGPPublicKeyRing(victim.pub(), new BcKeyFingerprintCalculator());
        PGPPublicKey master = ring.getPublicKey();
        PGPSignatureGenerator g = new PGPSignatureGenerator(KeyForge.signer());
        g.init(PGPSignature.KEY_REVOCATION, revoker.master().getPrivateKey());
        PGPSignatureSubpacketGenerator h = new PGPSignatureSubpacketGenerator();
        if (claimMaster) {
            h.setIssuerKeyID(false, master.getKeyID());
        }
        g.setHashedSubpackets(h.generate());
        PGPSignature rev = g.generateCertification(master);
        return PGPPublicKeyRing.insertPublicKey(ring, PGPPublicKey.addCertification(master, rev)).getEncoded();
    }

    /** Adds to the primary key of target a direct-key signature that names revoker as a designated revoker. */
    private static byte[] designate(KeyForge.Forged target, KeyForge.Forged revoker) throws Exception {
        PGPPublicKeyRing ring = new PGPPublicKeyRing(target.pub(), new BcKeyFingerprintCalculator());
        PGPPublicKey master = ring.getPublicKey();
        PGPSignatureGenerator g = new PGPSignatureGenerator(KeyForge.signer());
        g.init(PGPSignature.DIRECT_KEY, target.master().getPrivateKey());
        PGPSignatureSubpacketGenerator h = new PGPSignatureSubpacketGenerator();
        h.setKeyFlags(false, KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
        h.addRevocationKey(false, revoker.master().getPublicKey().getAlgorithm(), revoker.master().getPublicKey().getFingerprint());
        g.setHashedSubpackets(h.generate());
        PGPSignature direct = g.generateCertification(master);
        return PGPPublicKeyRing.insertPublicKey(ring, PGPPublicKey.addCertification(master, direct)).getEncoded();
    }

    private static byte[] revokeBy(byte[] designated, KeyForge.Forged target, KeyForge.Forged revoker) throws Exception {
        PGPPublicKeyRing ring = new PGPPublicKeyRing(designated, new BcKeyFingerprintCalculator());
        PGPPublicKey master = ring.getPublicKey();
        PGPSignatureGenerator g = new PGPSignatureGenerator(KeyForge.signer());
        g.init(PGPSignature.KEY_REVOCATION, revoker.master().getPrivateKey());
        PGPSignature rev = g.generateCertification(master);
        return PGPPublicKeyRing.insertPublicKey(ring, PGPPublicKey.addCertification(master, rev)).getEncoded();
    }

    @SuppressWarnings("unused")
    private static Map<String, String> unused() {
        return new LinkedHashMap<>();
    }
}
