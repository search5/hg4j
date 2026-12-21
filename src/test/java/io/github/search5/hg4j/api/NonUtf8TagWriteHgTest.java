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

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Compares with real hg 7.2 the writes that move and remove tags in a {@code .hgtags} containing names that are not UTF-8. */
class NonUtf8TagWriteHgTest {
    private static final HgUser USER = new HgUser("u");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 1, 0, ZoneOffset.UTC);
    private static final String[] COMMON = {"--encoding", "utf-8"};

    private static String hg(Path repo, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of(COMMON));
        a.addAll(List.of(args));
        TestHg.Out o = TestHg.run(repo, a.toArray(String[]::new));
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    /** A repository with tag commits carrying the latin-1 bytes {@code caf\xe9} and {@code other}. */
    private static Path repository(Path dir, String hgrc) throws Exception {
        Path repo = dir.resolve("r");
        hg(dir, "init", repo.toString());
        Files.writeString(repo.resolve("a"), "1\n");
        hg(repo, "ci", "-qAm", "c0", "-u", "u", "-d", "1 0");
        Files.writeString(repo.resolve("a"), "2\n");
        hg(repo, "ci", "-qm", "c1", "-u", "u", "-d", "1 0");
        String node = hg(repo, "log", "-r", "0", "-T", "{node}").strip();
        Files.write(repo.resolve(".hgtags"), (node + " café\n" + node + " other\n").getBytes(StandardCharsets.ISO_8859_1));
        hg(repo, "ci", "-qAm", "tags", "-u", "u", "-d", "1 0");
        Files.writeString(repo.resolve(".hg").resolve("hgrc"), hgrc);
        return repo;
    }

    private static byte[] tagFileAtTip(Path repo) throws IOException, InterruptedException {
        return TestHg.runBinary("hg", repo, "cat", "-r", "tip", ".hgtags").out();
    }

    private static void compare(String name, boolean remove, String fallback) throws Exception {
        Path dir = SafeFiles.newTempDir("nonutf8tag-");
        try {
            String rc = fallback.isEmpty() ? "" : "[ui]\nfallbackencoding = " + fallback + "\n";
            Path theirs = repository(Files.createDirectory(dir.resolve("hg")), rc);
            Path ours = repository(Files.createDirectory(dir.resolve("ours")), rc);
            NodeId target = NodeId.fromHex(hg(ours, "log", "-r", "1", "-T", "{node}").strip());
            try (Hg lib = Hg.open(ours)) {
                var cmd = lib.tag().setParent(new io.github.search5.hg4j.write.ParentSpec.Rev(2)).setNames(List.of(name)).setUser(USER).setDate(WHEN);
                if (remove) {
                    cmd.setRemove(true);
                } else {
                    cmd.setTarget(target).setForce(true);
                }
                cmd.call();
            }
            byte[] want;
            if (remove) {
                // hg 7.2 dies with a KeyError on this removal (an hg bug, not followed): the usual two-line form of a removal is expected instead.
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                b.write(tagFileAtTip(theirs));
                String node = hg(theirs, "log", "-r", "0", "-T", "{node}").strip();
                b.write((node + " " + name + "\n" + "0".repeat(40) + " " + name + "\n").getBytes(StandardCharsets.UTF_8));
                want = b.toByteArray();
            } else {
                List<String> a = new ArrayList<>(List.of("tag", "-d", "1 0", "-u", "u", "-f", "-r", "1", name));
                if (!fallback.isEmpty()) {
                    a.addAll(0, List.of("--config", "ui.fallbackencoding=" + fallback));
                }
                hg(theirs, a.toArray(String[]::new));
                want = tagFileAtTip(theirs);
            }
            assertThat(new String(tagFileAtTip(ours), StandardCharsets.ISO_8859_1))
                    .isEqualTo(new String(want, StandardCharsets.ISO_8859_1));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void movingATagStoredInLatin1WritesTheSameBytesAsHg() throws Exception {
        assumeTrue(TestHg.available());
        compare("café", false, "");
    }

    @Test
    void removingATagStoredInLatin1AppendsTheRemovalLines() throws Exception {
        assumeTrue(TestHg.available());
        compare("café", true, "");
    }

    @Test
    void theConfiguredFallbackEncodingNamesTheStoredTag() throws Exception {
        assumeTrue(TestHg.available());
        String name = new String("café".getBytes(StandardCharsets.ISO_8859_1), Charset.forName("windows-1251"));
        compare(name, false, "cp1251");
    }
}
