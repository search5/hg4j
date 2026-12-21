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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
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
 * S16 E-6 on the bundle2 path: the key of a {@code pushkey} part is decoded by E-5, stored as UTF-8, and the decoded name is also passed to hooks. A non-UTF-8
 * name in a {@code bookmarks} part makes both real hg 7.2 and Rust 7.2.4 abort (as seen with the unbundle of {@code hg serve --stdio}: after the prepushkey of every entry runs,
 * {@code error:abort decoding near '...'} and the repository stays unchanged). A non-UTF-8 name in {@code check:bookmarks} always mismatches in a check that points to a stored name, while a check that the name must be absent passes.
 */
class NonUtf8BookmarkNamesBundle2Test {
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] RAW = {'n', (byte) 0xe9, 'w'};
    private static final byte[] UTF8 = "néw".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ABSENT = HEX.parseHex("ff".repeat(20));
    private static final String HOOKS = "[hooks]\n"
            + "prepushkey.l = printf 'prepushkey %s ' \"$HG_NAMESPACE\" >> hook.log; printf '%s' \"$HG_KEY\" | od -An -tx1 | tr -d ' \\n' >> hook.log; echo >> hook.log\n"
            + "pushkey.l = printf 'pushkey ' >> hook.log; printf '%s' \"$HG_KEY\" | od -An -tx1 | tr -d ' \\n' >> hook.log; echo >> hook.log\n"
            + "txnclose-bookmark.l = printf 'txnclose-bookmark ' >> hook.log; printf '%s' \"$HG_BOOKMARK\" | od -An -tx1 | tr -d ' \\n' >> hook.log; echo >> hook.log\n";

    private record Fx(Path dir, Path repo, byte[] n0, byte[] n1) {}

    private static Fx fx(byte[] stored) throws Exception {
        Path dir = SafeFiles.newTempDir("n2bm-");
        Path repo = dir.resolve("r");
        assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
        for (int i = 0; i < 2; i++) {
            Files.writeString(repo.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "c" + i, "-d", i + " 0").rc()).isZero();
        }
        String[] n = TestHg.run(repo, "-R", repo.toString(), "log", "-T", "{node}\\n", "-r", "0:1").out().trim().split("\n");
        Fx f = new Fx(dir, repo, HEX.parseHex(n[0]), HEX.parseHex(n[1]));
        Files.writeString(repo.resolve(".hg/hgrc"), HOOKS);
        if (stored != null) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.writeBytes((n[0] + " ").getBytes(StandardCharsets.US_ASCII));
            o.writeBytes(stored);
            o.write('\n');
            Files.write(repo.resolve(".hg/bookmarks"), o.toByteArray());
        }
        return f;
    }

    private static byte[] entry(byte[] name, byte[] node) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(node);
        o.write(name.length >> 8);
        o.write(name.length);
        o.writeBytes(name);
        return o.toByteArray();
    }

    private static byte[] body(java.util.function.Consumer<Bundle2Writer> parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03\npushkey".getBytes(StandardCharsets.ISO_8859_1));
            parts.accept(w);
            w.finish();
        }
        return out.toByteArray();
    }

    private static void part(Bundle2Writer w, String type, List<PartParam> params, byte[] payload) {
        try {
            w.writePart(type, params, payload);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<PartParam> pushkey(byte[] key, String old, String neu) {
        // the bytes are given so that each ISO-8859-1 character becomes one byte
        return List.of(PartParam.mandatory("namespace", "bookmarks"), new PartParam(true, "key".getBytes(StandardCharsets.US_ASCII), key),
                PartParam.mandatory("old", old), PartParam.mandatory("new", neu));
    }

    private static PushResponse push(Fx f, byte[] body) throws Exception {
        OpenRepo open = OpenRepo.open(f.repo(), HgEnvironment.builder().build());
        return new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(body)));
    }

    private static byte[] line(byte[] node, byte[] name) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes((HEX.formatHex(node) + " ").getBytes(StandardCharsets.US_ASCII));
        o.writeBytes(name);
        o.write('\n');
        return o.toByteArray();
    }

    private static byte[] file(Fx f) throws Exception {
        Path p = f.repo().resolve(".hg/bookmarks");
        return Files.exists(p) ? Files.readAllBytes(p) : null;
    }

    private static String text(PushResponse r) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        r.writeTo(o);
        return new String(o.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    @Test
    void pushkeyPartWithRawKeyIsStoredAsUtf8AndHooksSeeTheDecodedName() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx(null);
        try {
            PushResponse r = push(f, body(w -> part(w, "PUSHKEY", pushkey(RAW, "", HEX.formatHex(f.n1())), new byte[0])));
            assertThat(r.rejected()).isFalse();
            assertThat(file(f)).isEqualTo(line(f.n1(), UTF8));
            assertThat(Files.readAllLines(f.repo().resolve("hook.log"))).contains("prepushkey bookmarks 6ec3a977", "pushkey 6ec3a977");
            assertThat(Files.readAllLines(f.repo().resolve("hook.log"))).contains("txnclose-bookmark 6ec3a977");
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
    }

    @Test
    void pushkeyPartFindsAStoredRawNameByEitherSpelling() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx(RAW);
        try {
            assertThat(push(f, body(w -> part(w, "PUSHKEY", pushkey(UTF8, HEX.formatHex(f.n0()), ""), new byte[0]))).rejected()).isFalse();
            assertThat(file(f)).isEmpty();
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
        Fx g = fx(RAW);
        try {
            assertThat(push(g, body(w -> part(w, "PUSHKEY", pushkey(RAW, HEX.formatHex(g.n0()), HEX.formatHex(g.n1())), new byte[0]))).rejected())
                    .isFalse();
            assertThat(file(g)).isEqualTo(line(g.n1(), UTF8));
        } finally {
            SafeFiles.deleteTree(g.dir());
        }
    }

    @Test
    void bookmarksPartWithValidUtf8NameMovesAStoredRawName() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx(RAW);
        try {
            PushResponse r = push(f, body(w -> part(w, "BOOKMARKS", List.of(), entry(UTF8, f.n1()))));
            assertThat(r.rejected()).isFalse();
            assertThat(file(f)).isEqualTo(line(f.n1(), UTF8));
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
    }

    @Test
    void bookmarksPartThatSetsARawNameAbortsAfterEveryEntryRanItsPrepushkeyHook() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx(null);
        try {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            payload.writeBytes(entry(RAW, f.n1()));
            payload.writeBytes(entry("ok".getBytes(StandardCharsets.US_ASCII), f.n1()));
            PushResponse r = push(f, body(w -> part(w, "BOOKMARKS", List.of(), payload.toByteArray())));
            assertThat(r.rejected()).isTrue();
            assertThat(text(r)).contains("ERROR:ABORT").contains("decoding near '").doesNotContain("\u00ef\u00bf\u00bd");
            assertThat(file(f)).isNull(); // nothing is written (not even ok)
            // aborts after the prepushkey of every entry has run (hg passes a non-UTF-8 name to hooks as bytes, which cannot go into an environment variable, so it is decoded first)
            assertThat(Files.readAllLines(f.repo().resolve("hook.log"))).contains("prepushkey bookmarks 6ec3a977", "prepushkey bookmarks 6f6b");
            // hg also calls the post-pushkey hook per entry after an aborted request, and so does this library (S07 R-29b)
            assertThat(Files.readAllLines(f.repo().resolve("hook.log"))).contains("pushkey 6ec3a977", "pushkey 6f6b");
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
    }

    @Test
    void bookmarksPartThatDeletesARawNameSucceedsAndTouchesNoStoredName() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        // real hg: a non-UTF-8 name with a deletion marker (ff x 20) matches no stored name (it is not decoded for lookup); decoding would delete the same néw
        Fx f = fx(UTF8);
        try {
            PushResponse r = push(f, body(w -> part(w, "BOOKMARKS", List.of(), entry(RAW, ABSENT))));
            assertThat(r.rejected()).isFalse();
            assertThat(file(f)).isEqualTo(line(f.n0(), UTF8));
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
    }

    @Test
    void checkBookmarksWithRawNameNeverFindsAStoredName() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        for (byte[] stored : new byte[][] {null, UTF8, RAW}) {
            Fx f = fx(stored);
            try {
                PushResponse r = push(f, body(w -> part(w, "CHECK:BOOKMARKS", List.of(), entry(RAW, f.n1()))));
                assertThat(r.rejected()).isTrue();
                assertThat(text(r)).contains("ERROR:PUSHRACED").contains("is missing, expected " + HEX.formatHex(f.n1()).substring(0, 12))
                        .doesNotContain("\u00ef\u00bf\u00bd");
                // a check that the name must be absent passes (it matches no name)
                assertThat(push(f, body(w -> part(w, "CHECK:BOOKMARKS", List.of(), entry(RAW, ABSENT)))).rejected()).isFalse();
            } finally {
                SafeFiles.deleteTree(f.dir());
            }
        }
    }

    @Test
    void checkBookmarksFindsAStoredRawNameWhenCheckedAsUtf8() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx(RAW);
        try {
            assertThat(push(f, body(w -> part(w, "CHECK:BOOKMARKS", List.of(), entry(UTF8, f.n0())))).rejected()).isFalse();
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
    }

    @Test
    void legacyPushkeyCommandGivesHooksTheDecodedName() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Fx f = fx(null);
        try {
            OpenRepo open = OpenRepo.open(f.repo(), HgEnvironment.builder().build());
            PushResponse r = new PushReceiver(open, new PushPolicy()).pushkey(new PushkeyRequest("bookmarks", RAW, "", HEX.formatHex(f.n1())));
            assertThat(r.rejected()).isFalse();
            assertThat(Files.readAllLines(f.repo().resolve("hook.log"))).contains("prepushkey bookmarks 6ec3a977", "pushkey 6ec3a977");
            assertThat(file(f)).isEqualTo(line(f.n1(), UTF8));
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
    }
    /** The two bundle2 paths also follow the tab-name rejection that V09 added to the wire pushkey command (a tab delimits listkeys lines; real hg stores tab names: intended strictness). */
    @Test
    void aTabInsideABookmarkNameIsRefusedOnBothBundle2Paths() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        byte[] tabbed = {'a', '\t', 'b'};
        Fx f = fx(null);
        try {
            PushResponse r = push(f, body(w -> part(w, "BOOKMARKS", List.of(), entry(tabbed, f.n1()))));
            assertThat(r.rejected()).isTrue();
            assertThat(file(f)).isNull();
        } finally {
            SafeFiles.deleteTree(f.dir());
        }
        Fx g = fx(null);
        try {
            PushResponse r = push(g, body(w -> part(w, "PUSHKEY", pushkey(tabbed, "", HEX.formatHex(g.n1())), new byte[0])));
            assertThat(r.rejected()).isTrue(); // failure of a mandatory part
            assertThat(file(g)).isNull();
        } finally {
            SafeFiles.deleteTree(g.dir());
        }
    }
}
