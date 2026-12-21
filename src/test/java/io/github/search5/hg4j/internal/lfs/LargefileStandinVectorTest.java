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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The six reference {@code standin} vectors of S09 G-2a (normal, relative, absolute, inside the repository,
 * uppercase, empty text). As the replayer does, each case creates a repository with a real hg, adds the
 * {@code largefiles} requirement and the object, and then checks that a read never hands out a file from outside the
 * repository.
 */
class LargefileStandinVectorTest {
    private static final byte[] SECRET = "outside-the-repository\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] GOOD = "large content\n".getBytes(StandardCharsets.UTF_8);
    private Path base;
    private String sha1;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available(), "실제 hg 가 없다");
        base = SafeFiles.newTempDir("s09-standin-");
        sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(GOOD));
        Files.createDirectories(base.resolve("outside"));
        Files.write(base.resolve("outside/key"), SECRET);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (base != null) {
            SafeFiles.deleteTree(base);
        }
    }

    private Path make(String name, String standinText) throws Exception {
        Path repo = base.resolve(name);
        assertThat(TestHg.run(base, "--config", "format.use-persistent-nodemap=false", "init", repo.toString()).rc()).isZero();
        Files.createDirectories(repo.resolve(".hglf"));
        Files.writeString(repo.resolve(".hglf/big"), standinText, StandardCharsets.ISO_8859_1);
        TestHg.Out c = TestHg.run(repo, "-R", repo.toString(), "--cwd", repo.toString(), "commit", "-qAm", name, "-d", "0 0");
        assertThat(c.rc()).as(c.out()).isZero();
        Files.writeString(repo.resolve(".hg/store/requires"), "largefiles\n", StandardCharsets.ISO_8859_1,
                java.nio.file.StandardOpenOption.APPEND);
        Files.createDirectories(repo.resolve(".hg/largefiles"));
        Files.write(repo.resolve(".hg/largefiles").resolve(sha1), GOOD);
        return repo;
    }

    private byte[] cat(Path repo) throws Exception {
        try (Hg hg = Hg.open(repo)) {
            return hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath("big").call();
        }
    }

    @Test
    void wellFormedStandinGivesTheObject() throws Exception {
        assertThat(cat(make("good", sha1 + "\n"))).isEqualTo(GOOD);
    }

    @Test
    void malformedStandinsNeverLeakOutsideFiles() throws Exception {
        String key = base.resolve("outside/key").toString();
        List<String[]> cases = List.of(new String[] {"relative", "../../../outside/key\n"}, new String[] {"absolute", key + "\n"},
                new String[] {"inside", "../requires\n"}, new String[] {"uppercase", sha1.toUpperCase() + "\n"},
                new String[] {"empty", ""});
        for (String[] c : cases) {
            Path repo = make(c[0], c[1]);
            assertThatThrownBy(() -> cat(repo)).as(c[0]).isInstanceOf(HgException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("outside-the-repository"));
        }
    }

    @Test
    void archiveOfAMalformedStandinFailsAndDoesNotCarryOutsideFiles() throws Exception {
        Path repo = make("relative", "../../../outside/key\n");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Hg hg = Hg.open(repo)) {
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Rev(0)).setFormat(ArchiveFormat.TAR)
                    .setOutput(out).call()).isInstanceOf(HgException.class);
        }
        assertThat(new String(out.toByteArray(), StandardCharsets.ISO_8859_1)).doesNotContain("outside-the-repository");
    }

    @Test
    void standinItselfIsStillReadableAsAFile() throws Exception {
        Path repo = make("good", sha1 + "\n");
        try (Hg hg = Hg.open(repo)) {
            byte[] standin = hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath(".hglf/big").call();
            assertThat(standin).isEqualTo((sha1 + "\n").getBytes(StandardCharsets.ISO_8859_1));
        }
    }
}
