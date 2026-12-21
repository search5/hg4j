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
 * stream bundle 파일의 {@code unbundle}(S04 E-55c, 10.4 "받는 쪽의 적용", E-61b): 빈 저장소에만 한 트랜잭션으로 놓고, {@code phaseroots}
 * 항목은 바이트 그대로 놓으며, 거절하면 저장소에 흔적이 없다.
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

    // ---- 도구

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

    // ---- 받기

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

    /** S04 phaseroots 정답 18장면의 "unbundle 뒤 상태": 우리가 만든 stream 파일을 받는 쪽의 publish 값이 true 일 때와 false 일 때 모두 같은 상태. */
    @Test
    void phaseRootsScenesGiveHgStateAfterOurUnbundle() throws Exception {
        List<String> failures = new ArrayList<>();
        RepoBundle repos = Vectors.bundle("S04", "phaseroots-repos.tar.xz");
        int applied = 0;
        for (Map.Entry<String, Object> e : Json.map(Vectors.json("S04", "phaseroots.json")).entrySet()) {
            String name = e.getKey();
            Map<String, Object> want = Json.map(e.getValue());
            if (want.containsKey("refused")) {
                continue; // 만들 때 거절하는 장면(파일이 없다)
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

    /** E-55e: changeset 만 조건이다. 있던 작업 폴더의 파일은 그대로이고 strip 으로 비운 저장소는 받는다. */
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

    /** S08 R-80: secret 으로 받기를 켜면 파일의 phaseroots 보다 우선해 새 changeset 이 모두 secret 이다. */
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

    // ---- 거절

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

    /** 잘린 파일의 글은 hg 처럼 "stream ended unexpectedly" 이고 저장소에 흔적이 없다. */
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

    /** 6806: 파일 원본의 pull 은 hg 처럼 거절한다. */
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

    /** E-55e share(176절 8706): 빈 원본의 share 는 hg 처럼 받아 원본의 store 에 놓는다. rollback 은 둘 다 빈 저장소로 되돌린다. */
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

    /** E-55e share: share-safe 가 아닌 share 에서 원본이 선언하지 않은 형식의 stream 은 거절한다(hg 는 share 의 requires 에만 적는다). */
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

    /** 6806: 형식 요구가 다른 빈 저장소(fncache 없음, zlib)는 hg 와 같은 요구 합치기를 한다. */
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

    /** 6807: 뿌리가 여럿인 저장소를 secret 으로 받으면 모든 뿌리가 secret 이다. */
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

    /** 6806: LFS 와 largefiles 저장소의 stream 파일은 놓이고, 파일에 없는 객체는 결과에 알린다. */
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
            // 원본은 publishing 이라 phaseroots 가 담기지 않아 받은 쪽은 public 이다(E-55c)
            assertThat(log(dst)).as(extension).isEqualTo(log(src).replace(" draft ", " public "));
        }
    }

    /**
     * 잘린 stream 파일의 거절 글. 실제 hg 의 {@code unbundle} 은 이 자리에서 다른 스레드의 추적을 내며 죽는데, 처음
     * 나오는 {@code (got N bytes, expected M)} 이 잘린 자리의 값이다(뒤의 abort 줄은 따라 나는 값이라 따르지 않는다).
     */
    @Test
    void truncatedStreamFilesReportTheSameByteCountsAsHg() throws Exception {
        byte[] whole = Files.readAllBytes(hgStreamBundle(source(), "none-v2;stream=v2"));
        List<String> diffs = new ArrayList<>();
        for (int less : new int[] {50, 140, 320, 500}) { // 끝 표시 안에서 자른 것(5)은 hg 의 값이 앞 조각의 크기라 견주지 않는다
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

    /** S07 R-116: wire push({@code unbundle} 명령)의 stream2 파트는 거절하고 아무것도 남기지 않는다. */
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

    /** stream 파일을 놓는 중에 잠금 없이 읽는 쪽은 빈 저장소나 전부를 본다(색인을 마지막에 놓음). */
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
