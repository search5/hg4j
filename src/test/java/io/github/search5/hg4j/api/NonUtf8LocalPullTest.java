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

import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S08 local pull with S16 E-1, E-5 and E-8: a file name that is not UTF-8 is received byte for byte (compared through real hg {@code verify} and a hex comparison of the file list),
 * and a bookmark name that is not UTF-8 is decoded with the receiving repository's {@code ui.fallbackencoding} and stored as UTF-8.
 */
class NonUtf8LocalPullTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options(boolean allowLocal) {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allowLocalSources(allowLocal).build()).build());
    }

    private static RepoPath raw(int... b) {
        byte[] x = new byte[b.length];
        for (int i = 0; i < b.length; i++) {
            x[i] = (byte) b[i];
        }
        return RepoPath.ofBytes(x);
    }

    private static String commitSource(Path src) throws Exception {
        try (Hg hg = Hg.init().setDirectory(src).setOptions(options(false)).call()) {
            var one = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("one").setDate(WHEN)
                    .addChange(new FileChange.Put(raw(0xff, 'a'), FileContent.of("ff\n".getBytes(StandardCharsets.UTF_8)), null))
                    .addChange(new FileChange.Put(raw('d', 0xc3, 0x28, '/', 'x'), FileContent.of("bad\n".getBytes(StandardCharsets.UTF_8)), null))
                    .addChange(new FileChange.Put(RepoPath.of("lé.t"), FileContent.of("utf\n".getBytes(StandardCharsets.UTF_8)), null)).call();
            return one.node().toHex();
        }
    }

    @Test
    void 비_UTF_8_파일_이름은_바이트_그대로_받는다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nu8pull");
        try {
            Path src = work.resolve("src");
            Path dst = work.resolve("dst");
            commitSource(src);
            assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
            try (Hg hg = Hg.open(dst, options(true))) {
                assertThat(hg.pull().setSource(src.toString()).call().newNodes()).hasSize(1);
            }
            TestHg.Out v = TestHg.run(dst, "verify");
            assertThat(v.rc()).as(v.out()).isZero();
            String want = TestHg.run(src, "log", "-r", "0", "-T", "{join(files, '|')|hex}").out().trim();
            assertThat(TestHg.run(dst, "log", "-r", "0", "-T", "{join(files, '|')|hex}").out().trim()).isEqualTo(want);
            assertThat(want).contains("ff61"); // 0xff followed by 'a', unchanged
            assertThat(TestHg.run(dst, "cat", "-r", "0", "lé.t").out()).isEqualTo("utf\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** The receiving repository's ui.fallbackencoding is used to decode a non-UTF-8 bookmark name from the source (the default is ISO-8859-1). */
    @Test
    void 비_UTF_8_bookmark_이름은_받는_저장소의_fallbackencoding_으로_푼다() throws Exception {
        assumeTrue(TestHg.available());
        for (String[] c : new String[][] {{"", "néw"}, {"[ui]\nfallbackencoding = cp1251\n", "nйw"}}) {
            Path work = SafeFiles.newTempDir("nu8pullbm");
            try {
                Path src = work.resolve("src");
                Path dst = work.resolve("dst");
                String node = commitSource(src);
                Files.write(src.resolve(".hg/bookmarks"), concat((node + " ").getBytes(StandardCharsets.US_ASCII),
                        new byte[] {'n', (byte) 0xe9, 'w', '\n'}));
                assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
                Files.writeString(dst.resolve(".hg/hgrc"), c[0]);
                try (Hg hg = Hg.open(dst, options(true))) {
                    hg.pull().setSource(src.toString()).call();
                }
                assertThat(Files.readString(dst.resolve(".hg/bookmarks"), StandardCharsets.UTF_8)).isEqualTo(node + " " + c[1] + "\n");
                TestHg.Out v = TestHg.run(dst, "verify", "-q");
                assertThat(v.rc()).as(v.out()).isZero();
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
