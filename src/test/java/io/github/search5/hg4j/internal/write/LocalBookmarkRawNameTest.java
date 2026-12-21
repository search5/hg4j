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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * When a local bookmark operation meets a file with a non-UTF-8 name line ({@code n\xe9w}). Observed on real hg 7.2 (local command): the name is
 * decoded (default ISO-8859-1) and found as {@code néw}, and operations that change the file (creating another name, moving, deleting, renaming) rewrite
 * every line as UTF-8. A request to delete a missing name is rejected and the file is left as is.
 */
class LocalBookmarkRawNameTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] RAW = {'n', (byte) 0xe9, 'w'};
    private static final byte[] UTF8 = "néw".getBytes(StandardCharsets.UTF_8);

    private record Fx(Path dir, Path repo, byte[] n0, byte[] n1) {}

    private static Fx fx() throws Exception {
        Path dir = SafeFiles.newTempDir("n2lbm-");
        Path repo = dir.resolve("r");
        assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
        for (int i = 0; i < 2; i++) {
            Files.writeString(repo.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "c" + i, "-d", i + " 0").rc()).isZero();
        }
        String[] n = TestHg.run(repo, "-R", repo.toString(), "log", "-T", "{node}\\n", "-r", "0:1").out().trim().split("\n");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes((n[0] + " ").getBytes(StandardCharsets.US_ASCII));
        o.writeBytes(RAW);
        o.write('\n');
        Files.write(repo.resolve(".hg/bookmarks"), o.toByteArray());
        return new Fx(dir, repo, HEX.parseHex(n[0]), HEX.parseHex(n[1]));
    }

    private static byte[] line(byte[] node, byte[] name) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes((HEX.formatHex(node) + " ").getBytes(StandardCharsets.US_ASCII));
        o.writeBytes(name);
        o.write('\n');
        return o.toByteArray();
    }

    private static OpenRepo open(Fx f) throws Exception {
        return OpenRepo.open(f.repo(), HgEnvironment.builder().build());
    }

    @Test
    void movingByTheUtf8NameFindsTheStoredRawNameAndRewritesTheFileAsUtf8() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx();
        try {
            BookmarkWriter.place(open(f), null, 0, false, UTF8, f.n1(), true);
            assertThat(Files.readAllBytes(f.repo().resolve(".hg/bookmarks"))).isEqualTo(line(f.n1(), UTF8));
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
    }

    @Test
    void creatingAnotherNameRewritesTheRawLineAsUtf8() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx();
        try {
            BookmarkWriter.place(open(f), null, 0, false, "other".getBytes(StandardCharsets.US_ASCII), f.n1(), false);
            ByteArrayOutputStream want = new ByteArrayOutputStream();
            want.writeBytes(line(f.n0(), UTF8));
            want.writeBytes(line(f.n1(), "other".getBytes(StandardCharsets.US_ASCII)));
            assertThat(Files.readAllBytes(f.repo().resolve(".hg/bookmarks"))).isEqualTo(want.toByteArray());
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
    }

    @Test
    void deletingAndRenamingByTheUtf8NameWork() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx();
        try {
            BookmarkWriter.delete(open(f), null, 0, List.of(UTF8));
            assertThat(Files.readAllBytes(f.repo().resolve(".hg/bookmarks"))).isEmpty();
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
        Fx g = fx();
        try {
            BookmarkWriter.rename(open(g), null, 0, UTF8, "x".getBytes(StandardCharsets.US_ASCII), false);
            assertThat(Files.readAllBytes(g.repo().resolve(".hg/bookmarks"))).isEqualTo(line(g.n0(), "x".getBytes(StandardCharsets.US_ASCII)));
        } finally {
            SafeFiles.deleteTree(g.dir());
        }
    }

    @Test
    void deletingAMissingNameFailsAndLeavesTheRawLineAlone() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx();
        try {
            byte[] before = Files.readAllBytes(f.repo().resolve(".hg/bookmarks"));
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> BookmarkWriter.delete(open(f), null, 0, List.of("nope".getBytes(StandardCharsets.US_ASCII)))).isInstanceOf(Exception.class);
            assertThat(Files.readAllBytes(f.repo().resolve(".hg/bookmarks"))).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
    }
}
