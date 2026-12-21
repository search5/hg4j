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

import io.github.search5.hg4j.internal.query.RepoState;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S05 W-52: within one request, the exclusion decision for a given name yields the same answer, even if the predicate itself varies between calls. */
class BookmarkExclusionConsistencyTest {
    @Test
    void oneRequestAsksOnceForAName() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "")) {
            Files.writeString(f.repo.resolve(".hg/bookmarks"), "0".repeat(40) + " keep\n");
            Map<String, Integer> asked = new HashMap<>();
            f.options.push.bookmarkExcluded = name -> asked.merge(name, 1, Integer::sum) > 1;
            Served served = new Served(WireReplay.open(f.repo), f.options.push.bookmarkExcluded);
            assertThat(served.exchangedBookmarks()).hasSize(1);
            assertThat(served.exchangedBookmarks()).hasSize(1);
            assertThat(served.excluded("keep")).isFalse();
            assertThat(asked).containsOnly(Map.entry("keep", 1));
            assertThat(new String(Files.readAllBytes(f.repo.resolve(".hg/bookmarks")), StandardCharsets.US_ASCII)).endsWith("keep\n");
        }
    }

    /** The listing ({@code exchangedBookmarks}) passes a non-UTF-8 name to the predicate as the same text as lookup does, so such a name is never dropped by only one of them (W-53). */
    @Test
    void listkeysAndLookupGiveThePredicateTheSameTextForANonUtf8Name() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "")) {
            java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
            line.writeBytes(("0".repeat(40) + " u").getBytes(StandardCharsets.US_ASCII));
            line.write(0xff);
            line.write('\n');
            Files.write(f.repo.resolve(".hg/bookmarks"), line.toByteArray());
            Served served = new Served(WireReplay.open(f.repo), name -> name.equals("u\u00ff"));
            assertThat(new Served(WireReplay.open(f.repo), name -> false).exchangedBookmarks()).hasSize(1);
            assertThat(served.exchangedBookmarks()).isEmpty();
        }
    }

    /** A bookmark the predicate excludes cannot be found by {@code lookup}, and one it does not exclude can (checked for an ASCII name and a non-UTF-8 name). */
    @Test
    void lookupAppliesTheSameExclusionAsTheListing() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "")) {
            String node0 = java.util.HexFormat.of().formatHex(RepoState.of(WireReplay.open(f.repo)).revlog().node(0));
            java.io.ByteArrayOutputStream lines = new java.io.ByteArrayOutputStream();
            lines.writeBytes((node0 + " plain\n").getBytes(StandardCharsets.US_ASCII));
            lines.writeBytes((node0 + " u").getBytes(StandardCharsets.US_ASCII));
            lines.write(0xff);
            lines.write('\n');
            Files.write(f.repo.resolve(".hg/bookmarks"), lines.toByteArray());
            byte[] raw = {'u', (byte) 0xff};

            WireServer open = new WireServer(WireReplay.open(f.repo), new WireOptions());
            assertThat(lookup(open, "plain".getBytes(StandardCharsets.US_ASCII))).isEqualTo("1 " + node0 + "\n");
            assertThat(lookup(open, raw)).isEqualTo("1 " + node0 + "\n");

            WireOptions excluding = new WireOptions();
            excluding.push.bookmarkExcluded = name -> name.equals("plain") || name.equals("u\u00ff");
            WireServer closed = new WireServer(WireReplay.open(f.repo), excluding);
            assertThat(lookup(closed, "plain".getBytes(StandardCharsets.US_ASCII))).isEqualTo("0 unknown revision 'plain'\n");
            assertThat(lookup(closed, raw)).isEqualTo("0 unknown revision 'u\u00ff'\n");
        }
    }

    private static String lookup(WireServer server, byte[] key) throws Exception {
        WireRequest r = WireRequest.of("lookup", WireRequest.Transport.SSH);
        r.arg("key", key);
        try (WireResponse resp = server.execute(r)) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            resp.writeTo(b);
            return b.toString(StandardCharsets.ISO_8859_1);
        }
    }
}
