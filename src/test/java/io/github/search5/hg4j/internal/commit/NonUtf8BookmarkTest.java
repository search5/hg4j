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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.BookmarkExpectation;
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
 * Bookmark names are normalized to UTF-8 when read (S16 E-9), so a latin-1 name is kept as its UTF-8 bytes. A commit or merge that
 * uses a bookmark named with the replacement character (U+FFFD) must not treat that stored name as its diverged counterpart and
 * remove it.
 */
class NonUtf8BookmarkTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static NodeId commit(Hg hg, NodeId parent, String file) throws Exception {
        return hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER)
                .setMessage(file).setDate(WHEN)
                .addChange(new FileChange.Put(file, FileContent.of(file.getBytes(StandardCharsets.UTF_8)), null)).call().node();
    }

    /** A {@code .hg/bookmarks} line for a diverged bookmark whose name starts with the latin-1 byte {@code e9}. */
    private static byte[] latinLine(NodeId node) {
        return (node.toHex() + " é@other\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String bookmarks(Path dir) throws Exception {
        return new String(Files.readAllBytes(dir.resolve(".hg/bookmarks")), StandardCharsets.ISO_8859_1);
    }

    @Test
    void 커밋과_병합의_bookmark_는_latin_1_갈라진_이름을_지우지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("nu8bm");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            try (Hg hg = Hg.open(dir, options())) {
                NodeId base = commit(hg, null, "base");
                Files.write(dir.resolve(".hg/bookmarks"), latinLine(base));
                hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("c").setDate(WHEN)
                        .setBookmark("\ufffd", new BookmarkExpectation.Absent())
                        .addChange(new FileChange.Put("c", FileContent.of(new byte[] {'c'}), null)).call();
                assertThat(bookmarks(dir)).contains(base.toHex() + " Ã©@other\n");
                NodeId left = commit(hg, base, "left");
                NodeId right = commit(hg, base, "right");
                var merged = hg.merge().setP1(left).setP2(right).setUser(USER).setMessage("m").setDate(WHEN)
                        .setLanding(new io.github.search5.hg4j.write.Landing("\ufffd", null, false, null)).call();
                assertThat(merged).isInstanceOf(MergeOutcome.Created.class);
                assertThat(bookmarks(dir)).contains(base.toHex() + " Ã©@other\n");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
