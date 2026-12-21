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
import io.github.search5.hg4j.spi.HgEvent;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S10 B-38: the warning for a malformed bookmarks line. Compared with the line a real hg 7.2 {@code hg bookmarks} prints for the same file. */
class BookmarksMalformedLineWarningHgTest {
    private static final String PREFIX = "malformed line in ";

    private static byte[] content(String node) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        String text = "junk\n\n   \n  zz name  \n" + node + "\n" + node.substring(0, 12) + " short\nabc def\nq" + node.substring(1) + " x\n"
                + node + " good\nit's\nbs\\x\t\"y\"\n'\"q\njunk1\rjunk2\nx\u000cy\u000bz\u007f\n"
                + "1111111111111111111111111111111111111111 unknown\n";
        b.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
        b.writeBytes(new byte[] {'n', (byte) 0xc3, (byte) 0xa9, ' ', 0x1b, 0x01, (byte) 0xff, '\n'});
        return b.toByteArray();
    }

    private void check(boolean inStore) throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("bmwarn-");
        try {
            Path d = root.resolve("r");
            assertThat(TestHg.run(root, "--config=format.bookmarks-in-store=" + inStore, "init", d.toString()).rc()).isZero();
            Files.writeString(d.resolve("a"), "a\n");
            assertThat(TestHg.run(d, "commit", "-qAm", "a").rc()).isZero();
            String node = TestHg.run(d, "log", "-r", ".", "-T", "{node}").out().strip();
            Files.write(d.resolve(inStore ? ".hg/store/bookmarks" : ".hg/bookmarks"), content(node));
            List<String> hg = TestHg.run(d, "bookmarks").out().lines().filter(l -> l.startsWith(PREFIX)).toList();
            assertThat(hg).isNotEmpty();
            List<String> ours = new ArrayList<>();
            HgEnvironment env = HgEnvironment.builder().eventListener(e -> {
                if (e.kind() == HgEvent.Kind.WARNING && e.message().startsWith(PREFIX)) {
                    ours.add(e.message());
                }
            }).build();
            try (Hg h = Hg.open(d, OpenOptions.defaults().environment(env))) {
                h.bookmarks().call();
            }
            assertThat(ours).containsExactlyElementsOf(hg);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void warnsLikeHgForMalformedLines() throws Exception {
        check(false);
    }

    @Test
    void namesTheStoreFileWhenBookmarksAreInTheStore() throws Exception {
        check(true);
    }
}
