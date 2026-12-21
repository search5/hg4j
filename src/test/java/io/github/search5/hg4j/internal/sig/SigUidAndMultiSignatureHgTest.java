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
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * S12 V-8b (a user id that is not UTF-8) and B-7 (several signatures on one line each report their own fingerprint),
 * checked against real hg.
 */
class SigUidAndMultiSignatureHgTest {
    private static String latinKey(SigLab lab, Path home) throws Exception {
        byte[] params = ("%no-protection\nKey-Type: eddsa\nKey-Curve: ed25519\nKey-Usage: sign\nName-Real: café key\n"
                + "Name-Email: latin@example.test\nExpire-Date: 0\n%commit\n").getBytes(StandardCharsets.ISO_8859_1);
        SigLab.Result r = lab.gpgFull(home, params, "--gen-key");
        assertThat(r.rc()).as(r.err()).isZero();
        String colons = new String(lab.gpg(home, null, "--with-colons", "--list-keys"), StandardCharsets.ISO_8859_1);
        return colons.lines().filter(l -> l.startsWith("fpr:")).findFirst().orElseThrow().split(":")[9];
    }

    @Test
    void aNonUtf8UserIdIsJudgedLikeAnyOther() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/gpg")));
        try (SigLab lab = new SigLab()) {
            Path home = lab.newHome();
            String fpr = latinKey(lab, home);
            byte[] pub = lab.exportPub(home, fpr);
            assertThat(new String(pub, StandardCharsets.ISO_8859_1)).contains("café key");
            Path r = lab.newRepo("latin");
            lab.writeLocal(r, lab.node0 + " 0 " + SigLab.b64(lab.detachSign(home, fpr, lab.node0, false)) + "\n");
            List<SignatureEntry> es = lab.lib(r, Instant.now(), List.of(pub));
            assertThat(es).hasSize(1);
            assertThat(es.get(0).status()).isEqualTo(SignatureEntry.Status.GOOD);
            assertThat(es.get(0).fingerprint()).isEqualTo(fpr);
            assertThat(es.get(0).userId()).startsWith("caf").endsWith("<latin@example.test>");
        }
    }

    @Test
    void everySignatureOfALineCarriesItsOwnFingerprint() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/gpg")));
        try (SigLab lab = new SigLab()) {
            Path home = lab.newHome();
            String a = lab.genKey(home, "KeyA <a@example.test>", "ed25519", "0");
            String b = lab.genKey(home, "KeyB <b@example.test>", "ed25519", "0");
            ByteArrayOutputStream both = new ByteArrayOutputStream();
            both.write(lab.detachSign(home, a, lab.node0, false));
            both.write(lab.detachSign(home, b, lab.node0, false));
            String cert = Files.readString(home.resolve("openpgp-revocs.d").resolve(b + ".rev"))
                    .replace(":-----BEGIN", "-----BEGIN");
            lab.gpg(home, cert.getBytes(StandardCharsets.UTF_8), "--import");
            Path r = lab.newRepo("multi");
            lab.writeLocal(r, lab.node0 + " 0 " + SigLab.b64(both.toByteArray()) + "\n");
            List<SignatureEntry> es = lab.lib(r, Instant.now(), List.of(lab.exportPub(home, a), lab.exportPub(home, b)));
            assertThat(es).extracting(SignatureEntry::status)
                    .containsExactly(SignatureEntry.Status.GOOD, SignatureEntry.Status.REVOKED);
            assertThat(es).extracting(SignatureEntry::fingerprint).containsExactly(a, b);
            assertThat(es).extracting(SignatureEntry::userId)
                    .containsExactly("KeyA <a@example.test>", "KeyB <b@example.test>");
        }
    }
}
