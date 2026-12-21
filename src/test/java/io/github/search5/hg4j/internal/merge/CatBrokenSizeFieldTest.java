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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgInternalException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S11 C-1a: even when the size field of the index is wrong (including negative), cat does not fail with an internal error; it returns the same content or rejects. */
class CatBrokenSizeFieldTest {
    private static final int[] SIZES = {0, -1, -5, Integer.MIN_VALUE, 0x7ffffff0, 5};

    private static void sh(Path dir, String script) throws Exception {
        String prelude = "export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8\nhg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n";
        Process p = new ProcessBuilder("bash", "-c", prelude + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
    }

    @Test
    void 크기_칸이_틀려도_cat_은_내부_오류가_아니다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("c1a");
        try {
            Path r = Files.createDirectories(work.resolve("r"));
            sh(r, "hg init .\nfor i in $(seq 0 11); do echo \"line $i\"; done > a\nhg commit -A -m base -d '0 0'\n"
                    + "echo more >> a\nhg commit -m two -d '0 0'\n");
            NodeId tip = NodeId.fromHex(new String(new ProcessBuilder("bash", "-c",
                    "HGRCPATH= /usr/bin/hg log -r 1 -T '{node}'").directory(r.toFile()).start().getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip());
            byte[] healthy;
            try (Hg hg = Hg.open(r)) {
                healthy = hg.cat().setRevision(tip).setPath("a").call();
            }
            Path index = r.resolve(".hg/store/data/a.i");
            for (int size : SIZES) {
                byte[] b = Files.readAllBytes(index);
                int pos = 64 + ByteBuffer.wrap(b, 8, 4).getInt();
                ByteBuffer.wrap(b, pos + 12, 4).putInt(size);
                Files.write(index, b);
                try (Hg hg = Hg.open(r)) {
                    assertThat(hg.cat().setRevision(tip).setPath("a").call()).as("size %d", size).isEqualTo(healthy);
                } catch (HgInternalException e) {
                    throw new AssertionError("size " + size + " 내부 오류", e);
                } catch (HgException expected) {
                    assertThat(expected.getMessage()).as("size %d", size).isNotBlank();
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
