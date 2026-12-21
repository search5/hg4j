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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SignatureEntry;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** S12 M-1, M-2: reads a 384 MiB {@code .hg/localsigs} (mostly absent nodes, a valid line every 1000 lines, and a single 8 MiB line) with {@code -Xmx256m}. */
@Tag("heavy")
class SigHeavyTest {
    @Test
    void bigLocalsigsIsReadByStreaming() throws Exception {
        RepoBundle bundle = Vectors.bundle("S12", "repos.tar.xz");
        Path root = bundle.freshCopy("armored");
        try {
            Path repo = root.resolve("armored");
            RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
            PublicKeys keys = VerifyVectorTest.keys(List.of("ed25519", "rsa3072", "p256", "uids", "subed", "expkey", "revcomp",
                    "revsuper"), new ArrayList<>());
            // take one valid line from the first line of .hgsigs
            List<SigLine> lines = new ArrayList<>();
            ByteArrayOutputStream content = new ByteArrayOutputStream();
            io.github.search5.hg4j.internal.query.Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE).cat(st.tipRev(io.github.search5.hg4j.HgScope.VISIBLE), ".hgsigs".getBytes(StandardCharsets.US_ASCII),
                    content);
            SigLineParser p = new SigLineParser(SigFileKind.HGSIGS, lines::add);
            p.write(content.toByteArray(), 0, content.size());
            p.finish();
            SigLine g = lines.get(0);
            String sig64 = Base64.getEncoder().encodeToString(g.signature());
            byte[] good = (g.nodeField() + " 0 " + sig64 + "\n").getBytes(StandardCharsets.US_ASCII);
            StringBuilder block = new StringBuilder();
            for (int i = 0; i < 999; i++) {
                block.append(String.format("%040x 0 %s\n", i + 1, sig64));
            }
            byte[] junk = block.toString().getBytes(StandardCharsets.US_ASCII);
            long limit = 384L << 20;
            long blocks = 0;
            Path local = repo.resolve(".hg").resolve("localsigs");
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(local), 1 << 20)) {
                long written = 0;
                while (written < limit) {
                    out.write(junk);
                    out.write(good);
                    written += junk.length + good.length;
                    blocks++;
                }
                byte[] x = new byte[1 << 20];
                java.util.Arrays.fill(x, (byte) 'x');
                for (int i = 0; i < 8; i++) {
                    out.write(x);
                }
                out.write('\n');
                out.write(good);
            }
            List<SignatureEntry> valid = SigReader.valid(st, false, keys, Instant.ofEpochSecond(1780272000), null);
            // a valid line from .hgsigs + one per block + one after the long line
            long fromHead = SigReader.valid(st, false, keys, Instant.ofEpochSecond(1780272000), null).stream()
                    .filter(e -> e.source().kind() == SigFileKind.HGSIGS).count();
            assertThat(valid.size() - fromHead).isEqualTo(blocks + 1);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
