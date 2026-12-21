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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * How pull reacts when the remote answers with a malformed shape (read-rule hardening R3-23), compared with real hg 7.2 given the
 * same tampering. A proxy in front of a real server ({@code hg serve}) rewrites the discovery {@code batch} answer (heads and
 * known). Real hg: heads that are not 40 hex digits give {@code abort: unexpected response}, too few results give
 * {@code abort: unfulfilled batch command response}, empty heads mean no change, and upper-case hex and duplicate heads are
 * accepted. When the length of known is wrong or it contains characters other than 0 and 1, this library's pull rejects the answer
 * (real hg treats them as unknown and fetches more). When pull aborts, the repository is unchanged and the error belongs to the
 * library's error hierarchy (no NPE or similar leaks).
 */
class S08ResponseShapesTest {
    private static Path work;
    private static Path src;
    private static String tip;

    @BeforeAll
    static void build() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("s08shape-");
        src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
        for (int i = 1; i <= 4; i++) {
            Files.writeString(src.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(src, "add", "f" + i).rc()).isZero();
            assertThat(TestHg.run(src, "commit", "-m", "c" + i).rc()).isZero();
        }
        tip = TestHg.run(src, "log", "-r", "tip", "-T", "{node}").out().trim();
        assertThat(tip).hasSize(40);
    }

    @AfterAll
    static void clean() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private record Result(Throwable error, int newNodes, String revs, int verifyRc) {}

    /** Pulls into a repository that already has the first two revisions when {@code partial} is true, otherwise into an empty repository. */
    private Result pull(String name, boolean partial, Map<String, byte[]> replace) throws Exception {
        Path dst = work.resolve("dst-" + name);
        if (partial) {
            assertThat(TestHg.run(work, "clone", "-q", "-r", "1", src.toString(), dst.toString()).rc()).isZero();
        } else {
            assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
        }
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        Throwable err = null;
        int n = -1;
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, java.util.List.of());
                TamperProxy proxy = new TamperProxy(serve.port, Set.of(), replace, "", 0);
                Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            try {
                n = h.pull().setSource("http://127.0.0.1:" + proxy.port + "/").call().newNodes().size();
            } catch (Throwable t) {
                err = t;
            }
        }
        String revs = TestHg.run(dst, "log", "-T", "{rev} ").out().trim();
        int v = TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc();
        return new Result(err, n, revs, v);
    }

    private static Map<String, byte[]> batch(String body) {
        return Map.of("batch", body.getBytes(StandardCharsets.ISO_8859_1));
    }

    /** The shapes on which real hg aborts: the call ends with a library error and the repository is unchanged. */
    private void assertRefused(String name, boolean partial, String body) throws Exception {
        Result r = pull(name, partial, batch(body));
        assertThat(r.error()).as(name).isInstanceOf(HgException.class);
        assertThat(r.revs()).as(name).isEqualTo(partial ? "1 0" : "");
        assertThat(r.verifyRc()).isZero();
    }

    @Test
    void headsThatAreNotFortyHexAreRefused() throws Exception {
        assertRefused("heads-garbage", true, "zzzz\n;1");
        assertRefused("heads-39", true, tip.substring(0, 39) + "\n;1");
    }

    @Test
    void aBatchWithTooFewResultsIsRefused() throws Exception {
        assertRefused("no-semicolon", true, tip + "\n");
    }

    @Test
    void emptyHeadsMeanNothingToPull() throws Exception {
        Result r = pull("heads-empty", true, batch(";1"));
        assertThat(r.error()).isNull();
        assertThat(r.newNodes()).isZero();
        assertThat(r.revs()).isEqualTo("1 0");
    }

    @Test
    void knownAnswersOfAnOddShapeAreRefused() throws Exception {
        for (String[] c : new String[][] {{"known-empty", ""}, {"known-two", "2"}, {"known-long", "11"}}) {
            assertRefused(c[0], true, tip + "\n;" + c[1]);
        }
    }

    @Test
    void duplicateAndUpperCaseHeadsAreAccepted() throws Exception {
        for (String[] c : new String[][] {{"heads-dup", tip + " " + tip}, {"heads-upper", tip.toUpperCase(java.util.Locale.ROOT)}}) {
            Result r = pull(c[0], true, batch(c[1] + "\n;1"));
            assertThat(r.error()).as(c[0]).isNull();
            assertThat(r.revs()).as(c[0]).isEqualTo("3 2 1 0");
        }
    }

    @Test
    void anUnknownHeadFailsWithoutChangingTheRepository() throws Exception {
        Result r = pull("heads-unknown", true, batch("eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee\n;1"));
        assertThat(r.error()).isInstanceOf(HgException.class);
        assertThat(r.revs()).isEqualTo("1 0");
        assertThat(r.verifyRc()).isZero();
    }

    @Test
    void theErrorTypeIsAlwaysTheLibrarys() {
        assertThatThrownBy(() -> {
            Result r = pull("types", true, batch("zzzz\n;1"));
            throw r.error();
        }).isInstanceOf(HgException.class);
    }

    /**
     * Shapes of the remote bookmark answer (R3b2-12): whatever the names and values look like (upper-case hex, 39 or 41 digits, an
     * unknown node, the name tip, null, a dot, digits, a colon, two entries with the same name, an empty name, a missing value),
     * real hg 7.2 completes the pull, creates no local bookmark, and leaves the repository intact.
     */
    @Test
    void oddRemoteBookmarkAnswersDoNotFailThePull() throws Exception {
        String z0 = TestHg.run(src, "log", "-r", "0", "-T", "{node}").out().trim();
        String[][] cases = {
                {"normal", "mk\t" + tip + "\n"}, {"upper", "mk\t" + tip.toUpperCase(java.util.Locale.ROOT) + "\n"},
                {"len39", "mk\t" + tip.substring(0, 39) + "\n"}, {"len41", "mk\t" + tip + "0\n"},
                {"unknown-node", "mk\teeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee\n"}, {"name-tip", "tip\t" + tip + "\n"},
                {"name-null", "null\t" + tip + "\n"}, {"name-dot", ".\t" + tip + "\n"}, {"name-7", "7\t" + tip + "\n"},
                {"name-colon", "a:b\t" + tip + "\n"}, {"dup", "mk\t" + tip + "\nmk\t" + z0 + "\n"},
                {"empty-name", "\t" + tip + "\n"}, {"no-value", "justname\n"},
        };
        for (String[] c : cases) {
            Result r = pull("bm-" + c[0], false, Map.of("listkeys:bookmarks", c[1].getBytes(StandardCharsets.ISO_8859_1)));
            assertThat(r.error()).as(c[0]).isNull();
            assertThat(r.revs()).as(c[0]).isEqualTo("3 2 1 0");
            assertThat(r.verifyRc()).as(c[0]).isZero();
            assertThat(TestHg.run(work, "-R", work.resolve("dst-bm-" + c[0]).toString(), "bookmarks").out()).as(c[0])
                    .contains("no bookmarks set");
        }
    }

    /**
     * S08 R-58a: a remote bookmark whose value is not a 40-digit hex node (39 digits, 41 digits, 40 characters that are not hex) is
     * skipped on its own and reported in the result's {@code skippedBookmarks} as {@code INVALID_NODE} (the pull completes and no
     * local bookmark is created). A bad name is reported as {@code INVALID_NAME}.
     */
    @Test
    void invalidRemoteBookmarkValuesAreReportedAsInvalidNode() throws Exception {
        String[][] cases = {{"len39", "mk\t" + tip.substring(0, 39) + "\n", "mk", "INVALID_NODE"},
                {"len41", "mk\t" + tip + "0\n", "mk", "INVALID_NODE"},
                {"nonhex", "mk\t" + "z".repeat(40) + "\n", "mk", "INVALID_NODE"},
                {"name-tip", "tip\t" + tip + "\n", "tip", "INVALID_NAME"}};
        for (String[] c : cases) {
            Path dst = work.resolve("dst-skip-" + c[0]);
            assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            io.github.search5.hg4j.model.PullResult r;
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, java.util.List.of());
                    TamperProxy proxy = new TamperProxy(serve.port, Set.of("bundle2"), Map.of("listkeys:bookmarks", c[1].getBytes(StandardCharsets.ISO_8859_1)), "", 0); // bundle2 must be removed so that the remote bookmarks are read with the listkeys command
                    Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                r = h.pull().setSource("http://127.0.0.1:" + proxy.port + "/").call();
            }
            assertThat(r.skippedBookmarks()).as(c[0]).hasSize(1);
            assertThat(r.skippedBookmarks().get(0).name()).as(c[0]).isEqualTo(c[2]);
            assertThat(r.skippedBookmarks().get(0).reason().name()).as(c[0]).isEqualTo(c[3]);
            assertThat(TestHg.run(work, "-R", dst.toString(), "bookmarks").out()).as(c[0]).contains("no bookmarks set");
        }
    }

    /** S08 R-58b: a remote bookmark name that is not UTF-8 is expanded byte by byte and stored as UTF-8 (two latin-1 names and a surrogate), giving the same file as hg. */
    @Test
    void nonUtf8RemoteBookmarkNamesAreStoredLikeHg() throws Exception {
        Path remote = work.resolve("src-names");
        assertThat(TestHg.run(work, "clone", "-q", src.toString(), remote.toString()).rc()).isZero();
        java.io.ByteArrayOutputStream marks = new java.io.ByteArrayOutputStream();
        for (String name : new String[] {"n\u00e9", "m\u00fc", "s\u00ed\u00a0\u0080"}) {
            marks.write((tip + " " + name + "\n").getBytes(StandardCharsets.ISO_8859_1));
        }
        Files.write(remote.resolve(".hg/bookmarks"), marks.toByteArray());
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        Path theirs = work.resolve("dst-names-hg");
        Path ours = work.resolve("dst-names-lib");
        assertThat(TestHg.run(work, "init", theirs.toString()).rc()).isZero();
        assertThat(TestHg.run(work, "init", ours.toString()).rc()).isZero();
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, remote, java.util.List.of())) {
            String url = "http://127.0.0.1:" + serve.port + "/";
            assertThat(TestHg.run(theirs, "pull", "-q", url).rc()).isZero();
            try (Hg h = Hg.open(ours, OpenOptions.defaults().environment(env))) {
                h.pull().setSource(url).call();
            }
        }
        byte[] want = Files.readAllBytes(theirs.resolve(".hg/bookmarks"));
        assertThat(new String(want, StandardCharsets.ISO_8859_1)).contains("n\u00c3\u00a9");
        assertThat(Files.readAllBytes(ours.resolve(".hg/bookmarks"))).isEqualTo(want);
    }
}
