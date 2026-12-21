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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SignatureEntry;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S14 C-27 (U-S10-6) and S12 F-1 (12402): in-memory commits on a repository with an active bookmark, and where a share keeps {@code localsigs}. Runs against a real hg when one is available. */
class ActiveBookmarkAndShareSigsHgTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private static NodeId commit(Hg h, ParentSpec parent, String file, String bookmark, BookmarkExpectation expected) throws Exception {
        var c = h.commit().setParent(parent).setUser(USER).setMessage(file).setDate(WHEN)
                .addChange(new FileChange.Put(file, FileContent.of(file.getBytes(StandardCharsets.UTF_8)), null));
        if (bookmark != null) {
            c.setBookmark(bookmark, expected);
        }
        return c.call().node();
    }

    @Test
    void 메모리_커밋은_활성_bookmark_를_보지도_쓰지도_않는다(@TempDir Path dir) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        hg(dir, "init", ".");
        Files.writeString(dir.resolve("a"), "a\n");
        hg(dir, "commit", "-A", "-m", "a", "-u", "t", "-d", "0 0");
        hg(dir, "bookmark", "act");
        NodeId base = NodeId.fromHex(hg(dir, "log", "-r", ".", "-T", "{node}"));
        Path current = dir.resolve(".hg/bookmarks.current");
        String bookmarks = Files.readString(dir.resolve(".hg/bookmarks"));
        try (Hg h = Hg.open(dir)) {
            commit(h, new ParentSpec.Node(base), "b", null, null);
            commit(h, new ParentSpec.Branch(new io.github.search5.hg4j.BranchName("default")), "c", null, null);
            assertThat(Files.readString(dir.resolve(".hg/bookmarks"))).isEqualTo(bookmarks);
            assertThat(Files.readString(current)).isEqualTo("act");
            // A commit that names the active bookmark explicitly moves that bookmark and leaves the active-bookmark file unchanged
            NodeId moved = commit(h, new ParentSpec.Bookmark("act"), "d", "act", new BookmarkExpectation.At(base));
            assertThat(Files.readString(dir.resolve(".hg/bookmarks"))).isEqualTo(moved + " act\n");
            assertThat(Files.readString(current)).isEqualTo("act");
        }
        assertThat(hg(dir, "log", "-r", "act", "-T", "{desc}")).isEqualTo("d");
    }

    private static List<Integer> localLines(Path repo) throws Exception {
        List<Integer> lines = new ArrayList<>();
        try (Hg h = Hg.open(repo); var c = h.signatures().setListing(SignaturesCommand.Listing.ALL_ENTRIES).call()) {
            for (SignatureEntry e : c) {
                assertThat(e.source().kind()).isEqualTo(SigFileKind.LOCALSIGS);
                lines.add(e.line());
            }
        }
        return lines;
    }

    @Test
    void share_의_localsigs_는_share_자신의_것이다(@TempDir Path work) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path src = Files.createDirectory(work.resolve("src"));
        hg(src, "init", ".");
        Files.writeString(src.resolve("a"), "a\n");
        hg(src, "commit", "-A", "-m", "a", "-u", "t", "-d", "0 0");
        String node = hg(src, "log", "-r", "0", "-T", "{node}");
        Path share = work.resolve("share");
        hg(work, "--config", "extensions.share=", "share", "-U", src.toString(), share.toString());
        Files.writeString(src.resolve(".hg/localsigs"), node + " 0 AAAA\n");
        assertThat(localLines(share)).isEmpty();
        Files.writeString(share.resolve(".hg/localsigs"), node + " 0 AAAA\n" + node + " 0 BBBB\n");
        assertThat(localLines(share)).containsExactlyInAnyOrder(1, 2);
        assertThat(localLines(src)).containsExactly(1);
    }
}
