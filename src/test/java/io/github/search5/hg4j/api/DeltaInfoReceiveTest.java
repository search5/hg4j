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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The receive path (unbundle) preserves the header info bits (0x0004, 0x0008) of a delta-info-revlog repository and the 0x0800 flag of revisions whose text starts with {@code \1\n} (S01 F-24a, GAP-A 5005).
 * The input bundle is made by a real hg 7.2, and the resulting repository is checked with a real hg {@code verify} and {@code debugrename} (skipped when hg is not available).
 */
class DeltaInfoReceiveTest {
    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()));
    }

    private static void ok(TestHg.Out o) {
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static List<Integer> flagsOf(Path index) throws Exception {
        byte[] b = Files.readAllBytes(index);
        boolean inline = (ByteBuffer.wrap(b).getInt(0) & 0x10000) != 0;
        List<Integer> out = new ArrayList<>();
        int off = 0;
        while (off + 64 <= b.length) {
            out.add(((b[off + 6] & 0xff) << 8) | (b[off + 7] & 0xff));
            off += 64 + (inline ? ByteBuffer.wrap(b).getInt(off + 8) : 0);
        }
        return out;
    }

    private void receive(String bundleType) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path work = SafeFiles.newTempDir("deltainfo-recv");
        try {
            Path src = work.resolve("src");
            ok(TestHg.run(work, "init", src.toString()));
            Files.write(src.resolve("esc"), "\1\nhello\n".getBytes(StandardCharsets.ISO_8859_1));
            Files.writeString(src.resolve("f"), "a\nb\n");
            ok(TestHg.run(src, "commit", "-Aqm", "1", "-d", "1700000000 0"));
            ok(TestHg.run(src, "copy", "f", "g"));
            Files.write(src.resolve("esc"), "\1\nhello 2\n".getBytes(StandardCharsets.ISO_8859_1));
            ok(TestHg.run(src, "commit", "-qm", "2", "-d", "1700000001 0"));
            Path bundle = work.resolve("b.hg");
            ok(TestHg.run(src, "bundle", "--all", "-t", bundleType, bundle.toString()));
            Path dst = work.resolve("dst");
            ok(TestHg.run(work, "init", dst.toString(), "--config", "format.use-delta-info-flags=yes"));
            try (Hg h = open(dst)) {
                h.unbundle().setSource(bundle).call();
            }
            Path store = dst.resolve(".hg/store");
            assertThat(ByteBuffer.wrap(Files.readAllBytes(store.resolve("data/esc.i"))).getInt(0) >>> 16 & 0xc).as("filelog 헤더의 정보 비트").isEqualTo(0xc);
            assertThat(ByteBuffer.wrap(Files.readAllBytes(store.resolve("00manifest.i"))).getInt(0) >>> 16 & 0x8).as("manifest 헤더의 정보 비트").isEqualTo(0x8);
            assertThat(flagsOf(store.resolve("data/esc.i"))).as("\\1\\n 머리 개정마다 0x0800").allMatch(f -> (f & 0x0800) != 0).hasSize(2);
            assertThat(flagsOf(store.resolve("data/f.i"))).allMatch(f -> (f & 0x0800) == 0);
            ok(TestHg.run(dst, "verify"));
            assertThat(TestHg.run(dst, "debugrename", "-r", "1", "g").out()).contains("g renamed from f");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 받기는_bundle2_로_받아도_정보_비트와_0x0800_을_지킨다() throws Exception {
        receive("gzip-v2");
    }

    @Test
    void 받기는_bundle1_로_받아도_정보_비트와_0x0800_을_지킨다() throws Exception {
        receive("gzip-v1");
    }
}
