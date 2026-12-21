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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S05 W-14b, W-14c: how a name pointing at an invisible changeset shadows later candidates of the same text. Expected values
 * are observations of standard hg 7.2 {@code serve --stdio} {@code lookup}: a global tag pointing at a secret changeset shadows a branch,
 * yet bookmark and hex-prefix resolution of the tag continue; a local tag pointing at a secret changeset does not shadow a branch.
 */
class LookupHiddenNameShadowHgTest {
    private static String lookup(WireServer server, String key) throws Exception {
        WireRequest r = WireRequest.of("lookup", WireRequest.Transport.SSH);
        r.arg("key", key.getBytes(StandardCharsets.UTF_8));
        try (WireResponse resp = server.execute(r)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            resp.writeTo(b);
            return b.toString(StandardCharsets.UTF_8);
        }
    }

    /** W-14: the key is a name made of exactly the bytes sent. A bookmark with a non-UTF-8 name is found too (observed on hg 7.2). */
    @Test
    void aBookmarkNameThatIsNotUtf8IsFoundByItsBytes() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("rawname-");
        try {
            Path repo = work.resolve("r");
            Files.createDirectories(repo);
            run(repo, "init");
            commit(repo, "a");
            String root = node(repo, "0");
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            line.writeBytes((root + " u").getBytes(StandardCharsets.US_ASCII));
            line.write(0xff);
            line.write('\n');
            Files.write(repo.resolve(".hg/bookmarks"), line.toByteArray());
            WireServer server = new WireServer(WireReplay.open(repo), new WireOptions());
            WireRequest r = WireRequest.of("lookup", WireRequest.Transport.SSH);
            r.arg("key", new byte[] {'u', (byte) 0xff});
            try (WireResponse resp = server.execute(r)) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                resp.writeTo(b);
                assertThat(b.toString(StandardCharsets.US_ASCII)).isEqualTo("1 " + root + "\n");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void run(Path repo, String... args) throws Exception {
        assertThat(TestHg.run(repo, args).rc()).as(String.join(" ", args)).isZero();
    }

    private static String node(Path repo, String rev) throws Exception {
        return TestHg.run(repo, "log", "-r", rev, "-T", "{node}").out().trim();
    }

    private static void commit(Path repo, String file) throws Exception {
        Files.writeString(repo.resolve(file), file + "\n");
        run(repo, "commit", "-Am", file, "-u", "t", "-d", "0 0");
    }

    @Test
    void namesPointingAtASecretChangesetShadowLikeObservedHg() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("shadow-");
        try {
            Path repo = work.resolve("r");
            Files.createDirectories(repo);
            run(repo, "init");
            commit(repo, "a");
            run(repo, "branch", "br1");
            commit(repo, "b");
            run(repo, "update", "-r", "0");
            run(repo, "branch", "br2");
            commit(repo, "c");
            run(repo, "update", "-r", "0");
            commit(repo, "s");
            run(repo, "phase", "-f", "-s", "-r", ".");
            String root = node(repo, "0");
            String br2 = node(repo, "2");
            String secret = node(repo, "3");
            String prefix1 = root.substring(0, 8);
            String prefix2 = root.substring(0, 9);
            run(repo, "update", "-C", "-r", "1");
            Files.writeString(repo.resolve(".hgtags"), secret + " br1\n" + secret + " " + prefix2 + "\n");
            run(repo, "commit", "-Am", "tags", "-u", "t", "-d", "0 0");
            String br1 = node(repo, "4");
            Files.writeString(repo.resolve(".hg/bookmarks"), secret + " " + prefix1 + "\n");
            Files.writeString(repo.resolve(".hg/localtags"), secret + " br2\n", StandardOpenOption.CREATE);

            OpenRepo open = WireReplay.open(repo);
            WireServer server = new WireServer(open, new WireOptions());
            assertThat(br1).isNotEmpty();
            // A global tag pointing at a secret changeset shadows the branch of the same name
            assertThat(lookup(server, "br1")).isEqualTo("0 unknown revision 'br1'\n");
            // A local tag does not shadow it
            assertThat(lookup(server, "br2")).isEqualTo("1 " + br2 + "\n");
            // Hex-prefix resolution continues (bookmark, global tag)
            assertThat(lookup(server, prefix1)).isEqualTo("1 " + root + "\n");
            assertThat(lookup(server, prefix2)).isEqualTo("1 " + root + "\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A bookmark pointing at a secret changeset shadows the branch of the same name (observed on hg 7.2 {@code serve --stdio} {@code lookup}). */
    @Test
    void aBookmarkPointingAtASecretChangesetShadowsTheBranchOfTheSameName() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("bmshadow-");
        try {
            Path repo = work.resolve("r");
            Files.createDirectories(repo);
            run(repo, "init");
            commit(repo, "a");
            run(repo, "branch", "bm1");
            commit(repo, "b");
            run(repo, "update", "-r", "0");
            commit(repo, "s");
            run(repo, "phase", "-f", "-s", "-r", ".");
            String secret = node(repo, "2");
            String visible = node(repo, "1");
            Files.writeString(repo.resolve(".hg/bookmarks"), secret + " bm1\n");
            WireServer server = new WireServer(WireReplay.open(repo), new WireOptions());
            assertThat(lookup(server, "bm1")).isEqualTo("0 unknown revision 'bm1'\n");
            assertThat(visible).isNotEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
