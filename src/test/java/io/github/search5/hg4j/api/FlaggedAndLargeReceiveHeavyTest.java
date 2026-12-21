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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Receives a bundle whose single filelog mixes a censored revision, an LFS pointer revision (flagged entry) and a revision
 * larger than 32 MiB; the resulting repository must read back the same as one that real hg built from the same bundle.
 */
@Tag("heavy")
class FlaggedAndLargeReceiveHeavyTest {
    private static final String[] CONF = {"--config", "extensions.lfs=", "--config", "extensions.censor=",
        "--config", "censor.policy=ignore", "--config", "lfs.url=null://"};

    private static String hg(Path cwd, boolean check, String... args) throws Exception {
        List<String> all = new ArrayList<>(List.of(CONF));
        all.addAll(List.of(args));
        TestHg.Out o = TestHg.run(cwd, all.toArray(String[]::new));
        if (check) {
            assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
        }
        return o.rc() + "\n" + o.out();
    }

    @Test
    void censoredAndLfsRevisionsMixedWithALargeOneReadLikeHgsResult() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("flaglarge");
        try {
            Path src = dir.resolve("src");
            hg(dir, true, "init", src.toString());
            Files.writeString(src.resolve("f"), "secret value to be censored, long enough for a tombstone to fit in its place "
                    + "x".repeat(200) + "\n");
            hg(src, true, "commit", "-qAm", "one", "-d", "0 0");
            Files.writeString(src.resolve("f"), "plain " + "z".repeat(100) + "\n");
            hg(src, true, "commit", "-qm", "plain", "-d", "1 0");
            // once the repository requires lfs, hg 7.2's censor dies with "cannot register multiple processors", so censor before that
            TestHg.Out censored = TestHg.run(src, "--config", "extensions.censor=", "censor", "-r", "0", "-t", "removed", "f");
            assertThat(censored.rc()).as(censored.out()).isZero();
            Files.writeString(src.resolve("f"), "lfs content " + "y".repeat(100) + "\n");
            hg(src, true, "--config", "lfs.track=all()", "commit", "-qm", "two", "-d", "2 0");
            byte[] big = new byte[33 << 20];
            new Random(11).nextBytes(big);
            big[0] = 'r';
            Files.write(src.resolve("f"), big);
            hg(src, true, "--config", "lfs.track=none()", "commit", "-qm", "three", "-d", "3 0");
            big[big.length / 2]++;
            Files.write(src.resolve("f"), big);
            hg(src, true, "--config", "lfs.track=none()", "commit", "-qm", "four", "-d", "4 0");
            Path bundle = dir.resolve("all.hg");
            hg(src, true, "bundle", "-q", "-a", "-t", "none-v2", "--config", "experimental.changegroup3=yes", bundle.toString());

            Path byHg = dir.resolve("byhg");
            Path byLib = dir.resolve("bylib");
            hg(dir, true, "init", byHg.toString());
            hg(dir, true, "init", byLib.toString());
            hg(byHg, true, "unbundle", "-q", bundle.toString());
            OpenOptions options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg h = Hg.open(byLib, options)) {
                h.unbundle().setSource(bundle).call();
            }
            assertThat(hg(byLib, false, "verify")).isEqualTo(hg(byHg, false, "verify"));
            assertThat(hg(byLib, true, "debugindex", "f")).isEqualTo(hg(byHg, true, "debugindex", "f"));
            for (String rev : List.of("0", "1", "2")) {
                assertThat(hg(byLib, false, "debugdata", "f", rev)).as("rev " + rev)
                        .isEqualTo(hg(byHg, false, "debugdata", "f", rev));
            }
            for (String rev : List.of("3", "4")) {
                hg(byLib, true, "cat", "-r", rev, "-o", dir.resolve("got" + rev).toString(), byLib.resolve("f").toString());
                hg(byHg, true, "cat", "-r", rev, "-o", dir.resolve("want" + rev).toString(), byHg.resolve("f").toString());
                assertThat(Files.mismatch(dir.resolve("got" + rev), dir.resolve("want" + rev))).as("rev " + rev).isEqualTo(-1);
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
