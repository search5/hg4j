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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgFormatException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.model.UnbundleResult;
import io.github.search5.hg4j.transport.BundleSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * {@code unbundle} of a stream bundle file (S04 E-55c, 10.4 "applying on the receiving side", E-61b): it is applied only to an empty repository, in one transaction; the {@code phaseroots}
 * entries are written byte for byte; and a rejection leaves no trace in the repository.
 */
class S04StreamUnbundleTest {
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available(), "hg 가 없다");
        work = SafeFiles.newTempDir("s04unbundle-");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    // ---- helpers

    private static String hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    private Path source() throws Exception {
        hg(work, "init", "src");
        Path src = work.resolve("src");
        Files.writeString(src.resolve(".hg/hgrc"), "[phases]\npublish=false\n");
        Files.writeString(src.resolve("a"), "a\n");
        hg(src, "ci", "-qAm", "one", "-d", "0 0");
        Files.writeString(src.resolve("b"), "b\n");
        hg(src, "ci", "-qAm", "two", "-d", "1 0");
        return src;
    }

    private Path hgStreamBundle(Path src, String spec) throws Exception {
        Path f = work.resolve("hg-stream.hg");
        hg(src, "bundle", "-q", "-a", "-t", spec, f.toString());
        return f;
    }

    private Path emptyRepo(String name, String hgrc) throws Exception {
        hg(work, "init", name, "--config", "format.use-persistent-nodemap=false");
        Path dst = work.resolve(name);
        if (hgrc != null) {
            Files.writeString(dst.resolve(".hg/hgrc"), hgrc);
        }
        return dst;
    }

    private static Map<String, String> tree(Path repo) throws Exception {
        Map<String, String> out = new TreeMap<>();
        Path hg = repo.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (rel.startsWith("cache") || rel.startsWith("wcache") || rel.contains("lock")) {
                    continue;
                }
                out.put(rel, Files.isDirectory(p) ? "dir"
                        : HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(p))));
            }
        }
        return out;
    }

    private static UnbundleResult unbundle(Path repo, Path file) throws Exception {
        try (Hg h = Hg.open(repo)) {
            return h.unbundle().setSource(file).call();
        }
    }

    private static String log(Path repo) throws Exception {
        return hg(repo, "log", "--hidden", "-T", "{rev}:{node} {phase} {desc} {bookmarks}\n");
    }

    private static String roots(Path repo) throws IOException {
        Path p = repo.resolve(".hg/store/phaseroots");
        return Files.exists(p) ? Files.readString(p, StandardCharsets.ISO_8859_1) : null;
    }

    private void rejectedWithoutTrace(Path dst, Path file, Class<? extends HgException> type, HgErrorKind kind) throws Exception {
        Map<String, String> before = tree(dst);
        assertThatThrownBy(() -> unbundle(dst, file)).isInstanceOfSatisfying(type, e -> assertThat(e.kind()).isEqualTo(kind));
        assertThat(tree(dst)).isEqualTo(before);
    }

    private record Item(char kind, String name, byte[] data) {}

    private static void uvarint(OutputStream o, long v) throws IOException {
        while (v >= 128) {
            o.write((int) (v & 127) | 128);
            v >>>= 7;
        }
        o.write((int) v);
    }

    private Path crafted(String name, String requirements, long countDelta, List<Item> items, boolean extraPart) throws Exception {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        long bytes = 0;
        for (Item i : items) {
            byte[] n = i.name().getBytes(StandardCharsets.ISO_8859_1);
            payload.write(i.kind());
            uvarint(payload, n.length);
            uvarint(payload, i.data().length);
            payload.write(n);
            payload.write(i.data());
            bytes += i.data().length;
        }
        Path f = work.resolve(name);
        try (Bundle2Writer w = Bundle2Writer.create(Files.newOutputStream(f), Bundle2Writer.Compression.NONE)) {
            try (OutputStream o = w.beginPart("STREAM2", List.of(PartParam.mandatory("bytecount", Long.toString(bytes)),
                    PartParam.mandatory("filecount", Long.toString(items.size() + countDelta)),
                    PartParam.mandatory("requirements", requirements)))) {
                o.write(payload.toByteArray());
            }
            if (extraPart) {
                try (OutputStream o = w.beginPart("output", List.of())) {
                    o.write('x');
                }
            }
            w.finish();
        }
        return f;
    }

    // ---- receiving

    @Test
    void aStreamBundleMadeByHgIsAppliedLikeHg() throws Exception {
        Path src = source();
        for (String spec : new String[] {"none-v2;stream=v2", "zstd-v2;stream=v2"}) {
            Path file = hgStreamBundle(src, spec);
            Path ours = emptyRepo("ours" + spec.charAt(0), null);
            Path theirs = emptyRepo("theirs" + spec.charAt(0), null);
            hg(theirs, "unbundle", "-q", file.toString());
            UnbundleResult r = unbundle(ours, file);
            assertThat(r.newNodes()).hasSize(2);
            assertThat(r.ignoredBookmarkEntries()).isZero();
            assertThat(log(ours)).isEqualTo(log(theirs)).contains("draft");
            assertThat(roots(ours)).isEqualTo(roots(theirs));
            hg(ours, "verify", "-q");
            Files.delete(file);
        }
    }

    /** The "state after unbundle" of the 18 recorded S04 phaseroots scenes: the same state whether the receiving side's publish value is true or false for the stream file we built. */
    @Test
    void phaseRootsScenesGiveHgStateAfterOurUnbundle() throws Exception {
        List<String> failures = new ArrayList<>();
        RepoBundle repos = Vectors.bundle("S04", "phaseroots-repos.tar.xz");
        int applied = 0;
        for (Map.Entry<String, Object> e : Json.map(Vectors.json("S04", "phaseroots.json")).entrySet()) {
            String name = e.getKey();
            Map<String, Object> want = Json.map(e.getValue());
            if (want.containsKey("refused")) {
                continue; // a scene that is rejected at build time (there is no file)
            }
            Path scene = repos.freshCopy(name);
            try {
                Path src = scene.resolve(name);
                Path ourFile = scene.resolve("ours.hg");
                try (Hg h = Hg.open(src)) {
                    h.bundle().setOutput(ourFile).setSpec(BundleSpec.parse("none-v2;stream=v2")).setAll(true).call();
                }
                for (String publish : new String[] {"true", "false"}) {
                    hg(scene, "init", "dst" + publish, "--config", "format.use-persistent-nodemap=false");
                    Path dst = scene.resolve("dst" + publish);
                    Files.writeString(dst.resolve(".hg/hgrc"), "[phases]\npublish=" + publish + "\n");
                    unbundle(dst, ourFile);
                    String phases = String.join(" ", hg(dst, "log", "--hidden", "-r", "all()", "-T", "{phase} ").trim());
                    assertThat(phases).isEqualTo(String.join(" ", Json.list(want.get("received_phases")).stream().map(Json::str).toList()));
                    assertThat(roots(dst)).isEqualTo(want.get("received_phaseroots"));
                    applied++;
                }
            } catch (AssertionError | HgException x) {
                failures.add(name + ": " + x.getMessage());
            } finally {
                SafeFiles.deleteTree(scene);
            }
        }
        assertThat(failures).isEmpty();
        assertThat(applied).isGreaterThanOrEqualTo(20);
    }

    @Test
    void aStreamInputAndABookmarkGoIntoOneTransactionAndRollbackEmptiesTheRepository() throws Exception {
        Path src = source();
        Path file = hgStreamBundle(src, "none-v2;stream=v2");
        Path dst = emptyRepo("dst", null);
        NodeId tip = NodeId.fromHex(hg(src, "log", "-r", "tip", "-T", "{node}").trim());
        try (Hg h = Hg.open(dst)) {
            UnbundleResult r = h.unbundle().setSource(new ByteArrayInputStream(Files.readAllBytes(file))).setBookmark("main", tip, false).call();
            assertThat(r.bookmarkMoves()).extracting(m -> m.name()).containsExactly("main");
        }
        assertThat(log(dst)).contains("two main");
        hg(dst, "--config", "ui.rollback=1", "rollback", "-f");
        assertThat(log(dst)).isEmpty();
        assertThat(roots(dst)).isNull();
        assertThat(Files.exists(dst.resolve(".hg/bookmarks")) ? Files.readString(dst.resolve(".hg/bookmarks")) : "").isEmpty();
    }

    @Test
    void shellHooksAreTheOnesHgRunsAndNoChangegroupHooksRun() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        Path log = work.resolve("hooks.log");
        StringBuilder rc = new StringBuilder("[hooks]\n");
        for (String h : new String[] {"prelock", "prewlock", "pretxnopen", "pretxnclose", "txnclose", "prechangegroup",
                "pretxnchangegroup", "changegroup", "incoming", "pretxnclose-phase", "txnclose-phase", "pretxnclose-bookmark"}) {
            rc.append(h).append(".t = echo ").append(h).append(" $HG_SOURCE $HG_TXNNAME >> ").append(log).append('\n');
        }
        Path dst = emptyRepo("dst", rc.toString());
        unbundle(dst, file);
        assertThat(Files.readAllLines(log).stream().map(String::trim).toList()).containsExactly("prewlock", "prelock", "pretxnopen unbundle",
                "pretxnclose unbundle unbundle", "txnclose unbundle unbundle");
    }

    @Test
    void aFailingHookLeavesTheRepositoryEmpty() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        for (String hook : new String[] {"prelock", "pretxnopen", "pretxnclose"}) {
            Path dst = emptyRepo(hook, "[hooks]\n" + hook + " = false\n");
            rejectedWithoutTrace(dst, file, HgRejectedException.class, HgErrorKind.HOOK);
            Files.delete(dst.resolve(".hg/hgrc"));
            assertThat(log(dst)).isEmpty();
        }
    }

    /** E-55e: only changesets are a condition. Files in an existing working folder are left as they are, and a repository emptied by strip accepts the stream. */
    @Test
    void aRepositoryEmptiedByStripAndWithBookmarksIsAccepted() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        Path dst = emptyRepo("dst", null);
        Files.writeString(dst.resolve("z"), "z\n");
        hg(dst, "ci", "-qAm", "z", "-d", "0 0");
        hg(dst, "--config", "extensions.strip=", "strip", "-q", "--no-backup", "-r", "0");
        Files.writeString(dst.resolve("untracked"), "u\n");
        assertThat(unbundle(dst, file).newNodes()).hasSize(2);
        hg(dst, "verify", "-q");
        assertThat(Files.readString(dst.resolve("untracked"))).isEqualTo("u\n");
    }

    /** S08 R-80: when receiving as secret is enabled, it takes precedence over the file's phaseroots and every new changeset is secret. */
    @Test
    void newAsSecretMakesEveryReceivedChangesetSecret() throws Exception {
        Path src = source();
        Path file = hgStreamBundle(src, "none-v2;stream=v2");
        Path dst = emptyRepo("dst", null);
        try (Hg h = Hg.open(dst)) {
            assertThat(h.unbundle().setSource(file).setNewAsSecret(true).call().newNodes()).hasSize(2);
        }
        assertThat(hg(dst, "log", "--hidden", "-T", "{phase} ")).isEqualTo("secret secret ");
        hg(dst, "verify", "-q");
        hg(dst, "--config", "ui.rollback=1", "rollback", "-f");
        assertThat(log(dst)).isEmpty();
        assertThat(roots(dst)).isNull();
    }

    // ---- rejection

    @Test
    void aNonEmptyRepositoryIsRefused() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        Path dst = emptyRepo("dst", null);
        Files.writeString(dst.resolve("z"), "z\n");
        hg(dst, "ci", "-qAm", "z", "-d", "0 0");
        Map<String, String> before = tree(dst);
        assertThatThrownBy(() -> unbundle(dst, file)).isInstanceOfSatisfying(HgRejectedException.class,
                e -> assertThat(e.getMessage()).contains("cannot apply stream clone to non empty repository"));
        assertThat(tree(dst)).isEqualTo(before);
    }

    @Test
    void anAbandonedJournalIsRefused() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        Path dst = emptyRepo("dst", null);
        Files.writeString(dst.resolve(".hg/store/journal"), "");
        rejectedWithoutTrace(dst, file, HgRepositoryException.class, HgErrorKind.ABANDONED);
    }

    @Test
    void dangerousOrMalformedStreamsLeaveNothingBehind() throws Exception {
        Path dst = emptyRepo("dst", null);
        String reqs = "generaldelta%2Crevlogv1";
        byte[] x = {'x'};
        for (String bad : new String[] {"../../evil", "/tmp/evil", "../hgrc", "hgrc", "data/../../x.i", ""}) {
            rejectedWithoutTrace(dst, crafted("bad.hg", reqs, 0, List.of(new Item('s', bad, x)), false),
                    HgFormatException.class, HgErrorKind.BAD_BUNDLE);
        }
        rejectedWithoutTrace(dst, crafted("req.hg", "revlogv1%2Cnosuch", 0, List.of(new Item('s', "data/a.i", x)), false),
                HgRepositoryException.class, HgErrorKind.UNSUPPORTED_REQUIREMENT);
        rejectedWithoutTrace(dst, crafted("count.hg", reqs, 1, List.of(new Item('s', "data/a.i", x)), false),
                HgFormatException.class, HgErrorKind.BAD_BUNDLE);
        rejectedWithoutTrace(dst, crafted("part.hg", reqs, 0, List.of(new Item('s', "data/a.i", x)), true),
                HgFormatException.class, HgErrorKind.BAD_BUNDLE);
        rejectedWithoutTrace(dst, crafted("roots.hg", reqs, 0, List.of(new Item('s', "phaseroots", x)), false),
                HgFormatException.class, HgErrorKind.BAD_BUNDLE);
        Path whole = hgStreamBundle(source(), "none-v2;stream=v2");
        byte[] all = Files.readAllBytes(whole);
        for (int cut : new int[] {all.length - 1, all.length - 4, all.length / 2, 60}) {
            Path f = Files.write(work.resolve("cut.hg"), Arrays.copyOf(all, cut));
            rejectedWithoutTrace(dst, f, HgFormatException.class, HgErrorKind.BAD_BUNDLE);
            assertThatThrownBy(() -> unbundle(dst, f)).hasMessageContaining("stream ended unexpectedly").message()
                    .doesNotContain(work.toString());
        }
    }

    /** The text for a truncated file is "stream ended unexpectedly", as in hg, and the repository keeps no trace. */
    @Test
    void truncatedFilesAtSeveralLengthsLeaveNothingAndSayHowItEnded() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        byte[] all = Files.readAllBytes(file);
        Path dst = emptyRepo("cut", null);
        Map<String, String> before = tree(dst);
        for (int missing : new int[] {20, 60, 200, all.length / 2}) {
            Path cut = work.resolve("cut.hg");
            Files.write(cut, Arrays.copyOf(all, all.length - missing));
            assertThatThrownBy(() -> unbundle(dst, cut)).as("missing " + missing).isInstanceOf(HgException.class)
                    .hasMessageContaining("ended");
            assertThat(tree(dst)).as("missing " + missing).isEqualTo(before);
        }
    }

    /** 6806: like hg, pulling from a file source is rejected. */
    @Test
    void pullOfAStreamFileIsRefused() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        Path dst = emptyRepo("pulled", null);
        Map<String, String> before = tree(dst);
        assertThat(TestHg.run(dst, "pull", file.toString()).out()).contains("No changegroups found");
        assertThatThrownBy(() -> {
            try (Hg h = Hg.open(dst)) {
                h.pull().setSource(file.toString()).call();
            }
        }).isInstanceOf(HgException.class);
        assertThat(tree(dst)).isEqualTo(before);
    }

    /** E-55e share (section 176, 8706): like hg, a share of an empty source accepts the stream and places it in the source's store. Rollback returns both to empty repositories. */
    @Test
    void unbundleIntoAShareStoresInTheSourceLikeHg() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        int n = 0;
        for (String[] format : new String[][] {{}, {"format.revlog-compression=zlib", "format.sparse-revlog=false"},
            {"format.use-share-safe=false"}}) {
            Path[] origin = new Path[2];
            Path[] share = new Path[2];
            for (int k = 0; k < 2; k++) {
                origin[k] = sharedOrigin("o" + n + "-" + k, format);
                share[k] = work.resolve("s" + n + "-" + k);
                hg(work, "--config", "extensions.share=", "share", "-q", origin[k].toString(), share[k].toString());
            }
            n++;
            String label = String.join(" ", format);
            hg(share[0], "unbundle", "-q", file.toString());
            unbundle(share[1], file);
            for (Path[] two : new Path[][] {origin, share}) {
                assertThat(hg(two[1], "debugrequires")).as(label).isEqualTo(hg(two[0], "debugrequires"));
                assertThat(log(two[1])).as(label).isEqualTo(log(two[0]));
                hg(two[1], "verify", "-q");
            }
            try (Hg h = Hg.open(share[1])) {
                h.rollback().call();
            }
            assertThat(log(origin[1])).as(label).isEmpty();
            assertThat(log(share[1])).as(label).isEmpty();
            hg(origin[1], "verify", "-q");
        }
    }

    /** E-55e share: in a share that is not share-safe, a stream in a format the source did not declare is rejected (hg writes only to the share's requires). */
    @Test
    void aShareWithoutShareSafeRefusesFormatsTheSourceDoesNotDeclare() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        Path origin = sharedOrigin("plain", "format.use-share-safe=false", "format.revlog-compression=zlib", "format.sparse-revlog=false");
        Path share = work.resolve("plain-share");
        hg(work, "--config", "extensions.share=", "share", "-q", origin.toString(), share.toString());
        Map<String, String> originBefore = tree(origin);
        Map<String, String> shareBefore = tree(share);
        assertThatThrownBy(() -> unbundle(share, file)).isInstanceOf(HgException.class);
        assertThat(tree(origin)).isEqualTo(originBefore);
        assertThat(tree(share)).isEqualTo(shareBefore);
    }

    private Path sharedOrigin(String name, String... format) throws Exception {
        List<String> args = new ArrayList<>(List.of("init", name, "--config", "format.use-persistent-nodemap=false"));
        for (String c : format) {
            args.add("--config");
            args.add(c);
        }
        hg(work, args.toArray(String[]::new));
        return work.resolve(name);
    }

    /** 6806: an empty repository with different format requirements (no fncache, zlib) merges requirements the same way hg does. */
    @Test
    void receivingRepositoriesOfOtherFormatsMergeRequirementsLikeHg() throws Exception {
        Path file = hgStreamBundle(source(), "none-v2;stream=v2");
        int n = 0;
        for (String[] format : new String[][] {{"format.usefncache=false", "format.dotencode=false"},
            {"format.revlog-compression=zlib", "format.sparse-revlog=false"}, {"format.use-share-safe=false"}}) {
            Path[] two = new Path[2];
            for (int k = 0; k < 2; k++) {
                List<String> args = new ArrayList<>(List.of("init", "fmt" + n + "-" + k, "--config", "format.use-persistent-nodemap=false"));
                for (String c : format) {
                    args.add("--config");
                    args.add(c);
                }
                hg(work, args.toArray(String[]::new));
                two[k] = work.resolve("fmt" + n + "-" + k);
            }
            n++;
            hg(two[0], "unbundle", "-q", file.toString());
            unbundle(two[1], file);
            assertThat(hg(two[1], "debugrequires")).as(String.join(" ", format)).isEqualTo(hg(two[0], "debugrequires"));
            assertThat(log(two[1])).isEqualTo(log(two[0]));
            hg(two[1], "verify", "-q");
        }
    }

    /** 6807: receiving as secret a repository with several roots makes every root secret. */
    @Test
    void newAsSecretCoversEveryRootOfAStreamWithSeveralRoots() throws Exception {
        Path src = source();
        hg(src, "up", "-q", "null");
        Files.writeString(src.resolve("c"), "c\n");
        hg(src, "ci", "-qAm", "second root", "-d", "2 0");
        Path file = hgStreamBundle(src, "none-v2;stream=v2");
        Path dst = emptyRepo("roots", null);
        try (Hg h = Hg.open(dst)) {
            h.unbundle().setSource(file).setNewAsSecret(true).call();
        }
        assertThat(hg(dst, "log", "--hidden", "-T", "{phase} ")).isEqualTo("secret secret secret ");
        hg(dst, "verify", "-q");
    }

    /** 6806: the stream file of an LFS or largefiles repository is applied, and objects missing from the file are reported in the result. */
    @Test
    void lfsAndLargefilesStreamFilesApplyAndReportTheMissingObjects() throws Exception {
        for (String extension : new String[] {"lfs", "largefiles"}) {
            hg(work, "init", extension + "-src");
            Path src = work.resolve(extension + "-src");
            Files.writeString(src.resolve(".hg/hgrc"), "[extensions]\n" + extension + " =\n[lfs]\ntrack = **.bin\n");
            Files.writeString(src.resolve("x.bin"), "large body\n");
            if (extension.equals("lfs")) {
                hg(src, "ci", "-qAm", "one", "-d", "0 0");
            } else {
                hg(src, "add", "--large", "x.bin");
                hg(src, "ci", "-qm", "one", "-d", "0 0");
            }
            Path file = work.resolve(extension + ".hg");
            hg(src, "bundle", "-q", "-a", "-t", "none-v2;stream=v2", "--config", "lfs.url=file://" + work.resolve("lfs-remote"),
                    file.toString());
            Path dst = emptyRepo(extension + "-dst", "[extensions]\n" + extension + " =\n");
            UnbundleResult r = unbundle(dst, file);
            assertThat(r.newNodes()).as(extension).hasSize(1);
            assertThat(r.unfetchedObjects()).as(extension).hasSize(1);
            // the source is publishing, so no phaseroots are included and the receiving side is public (E-55c)
            assertThat(log(dst)).as(extension).isEqualTo(log(src).replace(" draft ", " public "));
        }
    }

    /**
     * The rejection text for a truncated stream file. Real hg {@code unbundle} dies at this point with another thread's trace; the first
     * {@code (got N bytes, expected M)} is the value at the truncation point (the abort line after it is a consequence, so it is not followed).
     */
    @Test
    void truncatedStreamFilesReportTheSameByteCountsAsHg() throws Exception {
        byte[] whole = Files.readAllBytes(hgStreamBundle(source(), "none-v2;stream=v2"));
        List<String> diffs = new ArrayList<>();
        for (int less : new int[] {50, 140, 320, 500}) { // truncations inside the end marker (5) are not compared, because hg's value is the size of the preceding chunk
            Path f = work.resolve("cut" + less + ".hg");
            Files.write(f, Arrays.copyOf(whole, whole.length - less));
            TestHg.Out o = TestHg.run(emptyRepo("theirs" + less, null), "unbundle", f.toString());
            Path ours = emptyRepo("ours" + less, null);
            Map<String, String> before = tree(ours);
            String got = "받아들임";
            try {
                unbundle(ours, f);
            } catch (HgException e) {
                got = e.getMessage();
            }
            assertThat(tree(ours)).isEqualTo(before);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\(got \\d+ bytes, expected \\d+\\)").matcher(o.out());
            assertThat(m.find()).as(o.out()).isTrue();
            if (o.rc() == 0 || !got.contains(m.group())) {
                diffs.add(less + ": hg " + m.group() + " / 우리 " + got);
            }
        }
        assertThat(diffs).isEmpty();
    }

    /** S07 R-116: the stream2 part of a wire push ({@code unbundle} command) is rejected and nothing is left behind. */
    @Test
    void aStreamPushedOverTheWireIsRejected() throws Exception {
        byte[] bundle = Files.readAllBytes(hgStreamBundle(source(), "none-v2;stream=v2"));
        Path dst = emptyRepo("wire", null);
        Map<String, String> before = tree(dst);
        try (Hg h = Hg.open(dst)) {
            var server = io.github.search5.hg4j.server.HgHttpServer.builder(h, io.github.search5.hg4j.server.HgServerPolicy.defaults())
                    .enforceWebPermissions(false).allowAnonymousPush(true).build();
            try (var c = new io.github.search5.hg4j.internal.http.MiniContainer(server::service);
                    var client = java.net.http.HttpClient.newHttpClient()) {
                String force = HexFormat.of().formatHex("force".getBytes(StandardCharsets.US_ASCII));
                var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + c.port() + "/?cmd=unbundle"))
                        .header("Content-Type", "application/mercurial-0.1").header("X-HgArg-1", "heads=" + force)
                        .header("X-HgProto-1", "0.1 0.2 comp=none").POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(bundle)).build();
                var response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                assertThat(new String(response.body(), StandardCharsets.ISO_8859_1)).contains("stream parts are not accepted in a push");
            }
        }
        assertThat(tree(dst)).isEqualTo(before);
    }

    /** A reader without a lock while a stream file is being applied sees either an empty repository or the whole result (the index is written last). */
    @Test
    void readersWithoutLocksSeeNothingOrEverythingDuringUnbundle() throws Exception {
        hg(work, "init", "many");
        Path src = work.resolve("many");
        hg(src, "debugbuilddag", "-o", "+150");
        Path file = hgStreamBundle(src, "none-v2;stream=v2");
        for (int round = 0; round < 5; round++) {
            Path dst = emptyRepo("dst" + round, null);
            var done = new java.util.concurrent.atomic.AtomicBoolean();
            List<String> bad = new java.util.concurrent.CopyOnWriteArrayList<>();
            Thread reader = new Thread(() -> {
                while (!done.get()) {
                    try (Hg h = Hg.open(dst)) {
                        NodeId tip = h.tip().call();
                        int n = 0;
                        if (!tip.toHex().equals("0".repeat(40))) {
                            try (var log = h.log().setStart(tip).call()) {
                                for (var c : log) {
                                    n++;
                                }
                            }
                        }
                        if (n != 0 && n != 150) {
                            bad.add("saw " + n);
                        }
                    } catch (Exception e) {
                        bad.add(e.toString());
                    }
                }
            });
            reader.start();
            try {
                unbundle(dst, file);
            } finally {
                done.set(true);
                reader.join(30_000);
            }
            assertThat(bad).isEmpty();
        }
    }
}
