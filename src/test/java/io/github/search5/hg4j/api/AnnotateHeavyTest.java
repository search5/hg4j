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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.model.AnnotatedFile;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * annotate on large inputs (S11 AN-15, AN-16; {@code -Xmx256m}): builds a 10,000-line file with 1,001 changesets (each changes 5 lines, inserts 1 line, and
 * deletes one line every third changeset) and resolves the origin of every line. Each line's text carries the revision number that created it, so every origin can be checked directly
 * against the text. Also covers the default limits: files up to 1,250,000 lines work and larger ones fail with RESOURCE, as does any file over 32 MiB.
 * A real hg needed 5.5 seconds for the same input.
 */
@Tag("heavy")
class AnnotateHeavyTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static final HgUser U = new HgUser("a");

    private static byte[] join(List<String> lines) {
        return (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void tenThousandLinesAndAThousandChangesets() throws Exception {
        Path work = SafeFiles.newTempDir("annotate-heavy");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            Random rnd = new Random(7);
            List<String> lines = new ArrayList<>();
            for (int i = 0; i < 10_000; i++) {
                lines.add("t0_" + i + " line with some padding text to make it longer");
            }
            NodeId prev = null;
            for (int c = 0; c <= 1000; c++) {
                if (c > 0) {
                    for (int k = 0; k < 5; k++) {
                        lines.set(rnd.nextInt(lines.size()), "t" + c + "_c" + k + " changed " + rnd.nextInt(1_000_000));
                    }
                    lines.add(rnd.nextInt(lines.size()), "t" + c + "_i inserted");
                    if (c % 3 == 0) {
                        lines.remove(rnd.nextInt(lines.size()));
                    }
                }
                prev = hg.commit().setParent(prev == null ? new ParentSpec.Root() : new ParentSpec.Node(prev)).setUser(U).setMessage("c" + c)
                        .addChange(new FileChange.Put("f", FileContent.of(join(lines)), null)).call().node();
            }
            for (int pass = 0; pass < 2; pass++) {
                long t0 = System.nanoTime();
                AnnotatedFile f = hg.annotate().setRevision(prev).setPath("f").call();
                long ms = (System.nanoTime() - t0) / 1_000_000;
                System.out.println("annotate 10,000 줄 x 1,001 changeset: " + ms + " ms (pass " + pass + ")");
                assertThat(f.lineCount()).isEqualTo(lines.size());
                for (int i = 0; i < f.lineCount(); i++) {
                    String text = new String(f.lineBytes(i), StandardCharsets.UTF_8);
                    int rev = Integer.parseInt(text.substring(1, text.indexOf('_')));
                    assertThat(f.origin(i).rev()).as("줄 %d", i).isEqualTo(rev);
                }
                assertThat(ms).as("-Xmx256m 에서도 hg(5.5 초)의 2배 이내").isLessThan(11_000);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void defaultLimitsAreExactAtTheBoundary() throws Exception {
        Path work = SafeFiles.newTempDir("annotate-limit");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            byte[] atLines = new byte[1_250_000];
            Arrays.fill(atLines, (byte) '\n');
            byte[] overLines = new byte[1_250_001];
            Arrays.fill(overLines, (byte) '\n');
            byte[] atBytes = new byte[32 << 20];
            Arrays.fill(atBytes, (byte) 'x');
            byte[] overBytes = new byte[(32 << 20) + 1];
            Arrays.fill(overBytes, (byte) 'x');
            NodeId r = hg.commit().setParent(new ParentSpec.Root()).setUser(U).setMessage("m")
                    .addChange(new FileChange.Put("at-lines", FileContent.of(atLines), null))
                    .addChange(new FileChange.Put("over-lines", FileContent.of(overLines), null)).call().node();
            AnnotatedFile ok = hg.annotate().setRevision(r).setPath("at-lines").call();
            assertThat(ok.lineCount()).isEqualTo(1_250_000);
            assertThat(ok.origin(1_249_999).node()).isEqualTo(r);
            assertThatThrownBy(() -> hg.annotate().setRevision(r).setPath("over-lines").call())
                    .isInstanceOfSatisfying(HgLimitException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
            NodeId r2 = hg.commit().setParent(new ParentSpec.Node(r)).setUser(U).setMessage("m")
                    .addChange(new FileChange.Put("at-bytes", FileContent.of(atBytes), null)).call().node();
            assertThat(hg.annotate().setRevision(r2).setPath("at-bytes").call().lineCount()).isEqualTo(1);
            NodeId r3 = hg.commit().setParent(new ParentSpec.Node(r2)).setUser(U).setMessage("m")
                    .addChange(new FileChange.Put("over-bytes", FileContent.of(overBytes), null)).call().node();
            assertThatThrownBy(() -> hg.annotate().setRevision(r3).setPath("over-bytes").call())
                    .isInstanceOfSatisfying(HgLimitException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
