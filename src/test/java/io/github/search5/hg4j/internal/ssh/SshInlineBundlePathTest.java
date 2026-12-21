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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Shapes of the path value of {@code get_cached_bundle_inline} (read-rule gap R3b1-06; V09, S03 H-28, H-31, S05 W-37).
 * Observed on real hg 7.2 and Rust 7.2.4 by putting a file in {@code .hg/bundle-cache} and sending the same path. A
 * name that resolves to a file inside the cache directory ({@code x.hg}, {@code ./x.hg}, {@code sub/y.hg}, {@code
 * sub//y.hg}, {@code sub/../x.hg}) is answered with the file itself, and the {@code pretransmit-inline-clone-bundle}
 * hook receives the name exactly as sent in {@code HG_CLONEBUNDLEPATH}. For a missing name or one that points outside,
 * hg runs the hook first and then fails, but this server follows the specification (H-28) and rejects without running
 * the hook when the path check fails or the file is missing (stricter).
 */
class SshInlineBundlePathTest {
    private static Path work;
    private static Hg hg;
    private static byte[] bundle;

    @BeforeAll
    static void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("v09i");
        TestHg.run(work, "init", "r");
        Path r = work.resolve("r");
        Files.writeString(r.resolve("a"), "a\n");
        TestHg.run(r, "add", "a");
        TestHg.run(r, "commit", "-m", "c1", "-d", "0 0");
        Files.createDirectories(r.resolve(".hg/bundle-cache/sub"));
        TestHg.run(r, "bundle", "-q", "-t", "none-v1", "--base", "null", ".hg/bundle-cache/x.hg");
        bundle = Files.readAllBytes(r.resolve(".hg/bundle-cache/x.hg"));
        Files.copy(r.resolve(".hg/bundle-cache/x.hg"), r.resolve(".hg/bundle-cache/sub/y.hg"));
        Files.writeString(r.resolve(".hg/hgrc"), "[web]\nallow-push = *\npush_ssl = false\n[hooks]\npretransmit-inline-clone-bundle = echo \"HOOK path=[$HG_CLONEBUNDLEPATH]\"\n");
        hg = Hg.open(r, OpenOptions.defaults());
    }

    @AfterAll
    static void tearDown() throws IOException {
        if (hg != null) {
            hg.close();
        }
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private record Result(byte[] out, String err) {}

    private static Result get(String path) throws IOException {
        HgSshServer s = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
        byte[] p = path.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        s.handle(new ByteArrayInputStream(("get_cached_bundle_inline\npath " + p.length + "\n" + path).getBytes(StandardCharsets.UTF_8)), out, err, false);
        return new Result(out.toByteArray(), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void namesThatResolveInsideTheCacheAreServedAndThePathGoesToTheHookAsSent() throws IOException {
        for (String path : new String[] {"x.hg", "./x.hg", "sub/y.hg", "sub//y.hg", "sub/../x.hg"}) {
            Result r = get(path);
            assertThat(r.out()).as(path).isNotEmpty();
            assertThat(new String(r.out(), StandardCharsets.ISO_8859_1)).as(path).contains("HG10UN");
            assertThat(r.out().length).as(path).isGreaterThan(bundle.length);
            assertThat(r.err()).as(path).isEqualTo("HOOK path=[" + path + "]\n");
        }
    }

    @Test
    void anotherCaseOfACachedNameIsTheSameFileOnlyWhereTheFileSystemSaysSo() throws IOException {
        boolean folds = java.nio.file.Files.exists(work.resolve("r/.HG")) || java.nio.file.Files.exists(work.resolve("R"));
        assertThat(get("X.HG").out().length > 0).isEqualTo(folds);
    }

    @Test
    void namesThatEscapeOrAreMissingOrDirectoriesAreRefusedWithoutTheHookAndWithoutServerPaths() throws IOException {
        for (String path : new String[] {"a\nb", "%2e%2e/x", ".", "x".repeat(300), "/x.hg", "../x.hg", "x.hg/", "sub\\x.hg", " x.hg", "", "sub", "a b.hg",
                "é.hg", "x.hg\u0000y", "sub/../../r/x.hg"}) {
            Result r = get(path);
            assertThat(r.out()).as(path).isEmpty();
            assertThat(r.err()).as(path).doesNotContain("HOOK").doesNotContain(work.toString()).doesNotContain("Exception").startsWith("abort: ");
        }
    }

    /** S05 W-37c: a non-ASCII name is also sent over SSH, and reaches the hook environment byte for byte. */
    @Test
    void aNonAsciiNameIsServedOverSshAndReachesTheHookByteForByte() throws IOException {
        String name = "b\u00e9\ud55c.hg";
        Files.copy(work.resolve("r/.hg/bundle-cache/x.hg"), work.resolve("r/.hg/bundle-cache").resolve(name));
        HgSshServer s = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
        byte[] p = name.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream in = new ByteArrayOutputStream();
        in.write(("get_cached_bundle_inline\npath " + p.length + "\n").getBytes(StandardCharsets.US_ASCII));
        in.write(p);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        s.handle(new ByteArrayInputStream(in.toByteArray()), out, err, false);
        assertThat(new String(out.toByteArray(), StandardCharsets.ISO_8859_1)).contains("HG10UN");
        assertThat(err.toByteArray()).containsExactly(("HOOK path=[" + name + "]\n").getBytes(StandardCharsets.UTF_8));
    }
}
