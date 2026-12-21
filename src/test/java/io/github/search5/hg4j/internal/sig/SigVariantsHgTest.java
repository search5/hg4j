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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SignatureEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Checks that the verdicts for rare key and hash combinations that gpg can produce match the validity reported by real
 * hg, and that non-UTF-8 bytes in signature lines survive a round trip through the repository.
 */
class SigVariantsHgTest {
    private record Variant(String name, String algo, List<String> gen, List<String> sign) {}

    private static Variant v(String name, String algo, String gen, String sign) {
        return new Variant(name, algo, gen.isEmpty() ? List.of() : List.of(gen.split(" ")), sign.isEmpty() ? List.of() : List.of(sign.split(" ")));
    }

    @Test
    void rareKeyAndHashCombinationsAreJudgedAsHgJudgesThem() throws Exception {
        assumeThat(TestHg.available() && Files.isExecutable(Path.of("/usr/bin/gpg"))).isTrue();
        List<Variant> all = List.of(
                v("rsa8192", "rsa8192", "--enable-large-rsa", ""),
                v("nistp384-sha3-256", "nistp384", "", "--digest-algo SHA3-256"),
                v("nistp192", "nistp192", "", ""),
                v("dsa2048-v5", "dsa2048/v5", "--compliance=gnupg", "--compliance=gnupg"),
                v("brainpoolP256r1-v5", "brainpoolP256r1/v5", "--compliance=gnupg", "--compliance=gnupg"),
                v("rsa2048-md5", "rsa2048", "", "--allow-weak-digest-algos --digest-algo MD5"),
                v("rsa2048-v5-md5", "rsa2048/v5", "--compliance=gnupg", "--compliance=gnupg --allow-weak-digest-algos --digest-algo MD5"),
                v("ed448-sha1", "ed448", "--compliance=gnupg", "--compliance=gnupg --digest-algo SHA1"));
        List<String> report = new ArrayList<>();
        List<String> differing = new ArrayList<>();
        try (SigLab lab = new SigLab()) {
            int n = 0;
            for (Variant x : all) {
                Path home = lab.newHome();
                String fpr;
                byte[] sig;
                try {
                    fpr = lab.genKey(home, "k" + n + " <k@example.test>", x.algo(), "never", x.gen().toArray(String[]::new));
                    sig = lab.detachSign(home, fpr, lab.node0, false, x.sign().toArray(String[]::new));
                } catch (IllegalStateException ex) {
                    report.add(x.name() + ": gpg 가 만들지 못함");
                    continue;
                }
                Path r = lab.newRepo("v" + n++);
                lab.writeLocal(r, lab.node0 + " 0 " + SigLab.b64(sig) + "\n");
                boolean hg = lab.hgSigs(r, home).valid() == 1;
                List<SignatureEntry> mine = lab.lib(r, Instant.now(), List.of(lab.exportPub(home, fpr)));
                assertThat(mine).as(x.name()).hasSize(1);
                report.add(x.name() + ": hg=" + hg + " lib=" + mine.get(0).status());
                if (hg != mine.get(0).status().isValid()) {
                    differing.add(x.name() + " hg=" + hg + " lib=" + mine.get(0).status());
                }
            }
        }
        Files.write(Path.of(System.getProperty("user.dir"), "build", "s12-variants.txt"), report, StandardCharsets.UTF_8);
        assertThat(differing).as(report.toString()).isEmpty();
    }

    /**
     * R-14 (7911): non-UTF-8 bytes and NUL in a committed {@code .hgsigs} are kept byte for byte by {@code sigLinesAt}.
     */
    @Test
    void nonUtf8FieldsOfACommittedHgsigsSurviveSigLinesAt() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("raw");
            Files.write(r.resolve(".hgsigs"), new byte[] {(byte) 0xff, 0, '\t', (byte) 0xe9, ' ', (byte) 0xc0, (byte) 0xaf, 0, ' ', 'x', '\n'});
            lab.hgOut(r, null, "commit", "-A", "-m", "s", "-u", "u");
            try (Hg hg = Hg.open(r); var c = hg.sigLinesAt().setRevision(new RevisionSelector.Any("tip")).call()) {
                List<SigLine> lines = new ArrayList<>();
                c.forEach(lines::add);
                assertThat(lines).singleElement().satisfies(l -> {
                    assertThat(l.nodeField().getBytes(StandardCharsets.ISO_8859_1)).containsExactly(0xff, 0, '\t', 0xe9);
                    assertThat(l.versionField().getBytes(StandardCharsets.ISO_8859_1)).containsExactly(0xc0, 0xaf, 0);
                });
            }
        }
    }

    /** When the local signature file is a symlink, its target is read, as hg does. */
    @Test
    void aSymlinkLocalsigsIsFollowedAsHgFollowsIt() throws Exception {
        assumeThat(TestHg.available() && Files.isExecutable(Path.of("/usr/bin/gpg"))).isTrue();
        try (SigLab lab = new SigLab()) {
            Path home = lab.newHome();
            String fpr = lab.genKey(home, "l <l@example.test>", "ed25519", "never");
            byte[] sig = lab.detachSign(home, fpr, lab.node0, false);
            Path r = lab.newRepo("ls");
            Path target = lab.root.resolve("elsewhere");
            Files.writeString(target, lab.node0 + " 0 " + SigLab.b64(sig) + "\n");
            Files.createSymbolicLink(r.resolve(".hg/localsigs"), target);
            long hg = lab.hgSigs(r, home).valid();
            assertThat(SigLab.valid(lab.lib(r, Instant.now(), List.of(lab.exportPub(home, fpr))))).isEqualTo(hg);
        }
    }
}
