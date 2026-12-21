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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S13 O-11b (c): a damaged bundle (cut, changed length fields, negative or huge lengths) is refused with a declared kind, neither INTERNAL nor IO. */
class CorruptBundleNeverInternalTest {
    private static Path makeBundle(Path root, String spec) throws Exception {
        Path src = root.resolve("src-" + spec.replace(';', '_').replace('=', '_'));
        try (Hg hg = Hg.init().setDirectory(src).call()) {
            io.github.search5.hg4j.NodeId n1 = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@example.org>"))
                    .setMessage("one").addChange(new FileChange.Put("a/b.txt", FileContent.of("hello\nworld\n".getBytes()), null))
                    .addChange(new FileChange.Put("c", FileContent.of("x".repeat(300).getBytes()), null)).call().node();
            hg.commit().setParent(new ParentSpec.Node(n1)).setUser(new HgUser("t <t@example.org>")).setMessage("two")
                    .addChange(new FileChange.Put("a/b.txt", FileContent.of("hello\nthere\nworld\n".getBytes()), null))
                    .addChange(new FileChange.Put("d", FileContent.of(new byte[] {0, 1, 2}), null)).call();
            Path out = root.resolve("b-" + src.getFileName() + ".hg");
            hg.bundle().setOutput(out).setSpec(BundleSpec.parse(spec)).setAll(true).call();
            return out;
        }
    }

    /** Runs one unbundle of the bytes into a fresh repository; returns null on success, else the exception. */
    private static Throwable run(Path root, int n, byte[] bytes) throws Exception {
        Path f = root.resolve("m" + n + ".hg");
        Files.write(f, bytes);
        Path dst = root.resolve("d" + n);
        try (Hg hg = Hg.init().setDirectory(dst).call()) {
            try {
                hg.unbundle().setSource(f).call();
                return null;
            } catch (Throwable t) {
                return t;
            }
        } finally {
            SafeFiles.deleteTree(dst);
            Files.deleteIfExists(f);
        }
    }

    private static void check(String spec) throws Exception {
        Path root = SafeFiles.newTempDir("corrupt");
        try {
            byte[] good = Files.readAllBytes(makeBundle(root, spec));
            assertThat(run(root, 0, good)).as("the intact bundle").isNull();
            Map<String, Integer> seen = new TreeMap<>();
            List<String> bad = new ArrayList<>();
            int n = 1;
            List<byte[]> variants = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (int cut = 0; cut < good.length; cut++) {
                variants.add(java.util.Arrays.copyOf(good, cut));
                names.add("cut@" + cut);
            }
            for (int i = 0; i < good.length; i++) {
                for (int v : new int[] {0xFF, 0x80, 0x7F, 0x00}) {
                    byte[] m = good.clone();
                    m[i] = (byte) v;
                    variants.add(m);
                    names.add("set@" + i + "=" + v);
                }
            }
            for (int k = 0; k < variants.size(); k++) {
                Throwable t = run(root, n++, variants.get(k));
                String key = t == null ? "ok" : t.getClass().getSimpleName() + (t instanceof HgException h ? ":" + h.kind() : "");
                seen.merge(key, 1, Integer::sum);
                boolean declared = t == null || (t instanceof HgException h && h.kind() != HgErrorKind.INTERNAL
                        && h.kind() != HgErrorKind.IO);
                if (!declared && bad.size() < 15) {
                    bad.add(names.get(k) + " -> " + t + (t.getCause() != null ? " / cause " + t.getCause() : ""));
                }
            }
            System.out.println("CORRUPT-BUNDLE " + spec + " " + seen);
            assertThat(bad).as("not a declared refusal: " + seen).isEmpty();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void uncompressedVersion2() throws Exception {
        check("none-v2");
    }

    @Test
    void uncompressedVersion1() throws Exception {
        check("none-v1");
    }

    @Test
    void gzipVersion2() throws Exception {
        check("gzip-v2");
    }

    @Test
    void gzipVersion1() throws Exception {
        check("gzip-v1");
    }

    @Test
    void bzip2Version1() throws Exception {
        check("bzip2-v1");
    }

    @Test
    void zstdVersion2() throws Exception {
        check("zstd-v2");
    }
}
