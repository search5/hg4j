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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.TopicRepo;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S17 U7: verdicts of {@code check:updated-heads} and {@code check:heads} (RT-30). The server starts with the changesets r,
 * a1 (topic A) and nb (topic B). Requires a real {@code hg}; skipped without it.
 */
class TopicCheckTest {
    private Path work;
    private TopicRepo repo;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        work = SafeFiles.newTempDir("s17check-");
        repo = new TopicRepo(work.resolve("r"));
        repo.commit("a1", "r", "A", null);
        repo.commit("nb", "r", "B", null);
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(work);
    }

    /** Returns true when the request is rejected with {@code pushraced}. */
    private boolean raced(boolean topics, String kind, String... names) throws Exception {
        ByteArrayOutputStream nodes = new ByteArrayOutputStream();
        for (String n : names) {
            nodes.writeBytes(HexFormat.of().parseHex(repo.node(n)));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            w.writePart(kind.toUpperCase(java.util.Locale.ROOT), List.of(), nodes.toByteArray());
            w.finish();
        }
        PushPolicy p = new PushPolicy();
        p.topicSupport = topics;
        OpenRepo open = OpenRepo.open(repo.dir, HgEnvironment.builder().build());
        try {
            PushResponse r = new PushReceiver(open, p).unbundle(new UnbundleRequest(new ByteArrayInputStream(out.toByteArray())));
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            r.writeTo(bo);
            byte[] all = bo.toByteArray();
            for (int i = 0; i + 4 <= all.length; i++) {
                if (all[i] == 'H' && all[i + 1] == 'G' && all[i + 2] == '2' && all[i + 3] == '0') {
                    try (InputStream in = new ByteArrayInputStream(all, i, all.length - i);
                            BundleReader br = BundleReader.open(in, ExchangeLimits.defaults())) {
                        Part part;
                        while ((part = br.nextPart()) != null) {
                            if (part.kind().equals("error:pushraced")) {
                                return true;
                            }
                            part.payloadBytes();
                        }
                    }
                    break;
                }
            }
            return r.rejected();
        } finally {
            open.close();
        }
    }

    @Test
    void updatedHeadsAcceptsAHeadOfAnyGroup() throws Exception {
        for (String[] ok : new String[][] {{"r"}, {"a1"}, {"nb"}, {"r", "a1", "nb"}, {}}) {
            // r is the head of the bare group; with topic support it passes although it has children
            assertThat(raced(true, "check:updated-heads", ok)).as(String.join(",", ok)).isFalse();
        }
    }

    @Test
    void updatedHeadsRefusesAGroupMemberThatHasADescendantInItsGroup() throws Exception {
        repo.commit("bare1", "r", null, null);
        assertThat(raced(true, "check:updated-heads", "r")).isTrue();
        assertThat(raced(true, "check:updated-heads", "bare1")).isFalse();
        repo.commit("a1child", "a1", "A", null);
        assertThat(raced(true, "check:updated-heads", "a1")).isTrue();
        assertThat(raced(true, "check:updated-heads", "a1child")).isFalse();
    }

    @Test
    void updatedHeadsWithTheSwitchOffKeepsTheCoreRule() throws Exception {
        assertThat(raced(false, "check:updated-heads", "r")).isTrue(); // r has children on its branch
        assertThat(raced(false, "check:updated-heads", "a1")).isFalse();
        assertThat(raced(false, "check:updated-heads")).isFalse();
    }

    @Test
    void checkHeadsStaysTheExactSetOfServedHeads() throws Exception {
        for (boolean topics : new boolean[] {true, false}) {
            assertThat(raced(topics, "check:heads", "a1", "nb")).isFalse();
            assertThat(raced(topics, "check:heads", "r", "a1", "nb")).isTrue();
            assertThat(raced(topics, "check:heads", "a1")).isTrue();
            assertThat(raced(topics, "check:heads", "r")).isTrue();
        }
    }
}
