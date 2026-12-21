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

import io.github.search5.hg4j.internal.exchange.WireCanon;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.server.WireCommands;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** S05 implementation test items (no recorded expectations; tests derived from specification sentences): request framing, rejections, server decisions. */
class S05RulesTest {
    private static final String XF_HEAD = "0490932dafd6f7ff22e4922c241230552a3f746d";
    private static final String Z = "0".repeat(40);
    private static final WireRequest.Transport HTTP = WireRequest.Transport.HTTP;

    // ---------------------------------------------------------------- W-40 write verdict for the whole request

    @Test
    void writeClassificationLooksInsideBatch() {
        assertThat(WireNames.requiresPush("pushkey")).isTrue();
        assertThat(WireNames.requiresPush("unbundle")).isTrue();
        assertThat(WireNames.requiresPush("heads")).isFalse();
        assertThat(batchHasWrite("heads ;pushkey namespace=bookmarks,key=a,old=,new=")).isTrue();
        assertThat(batchHasWrite("heads ;lookup key=tip")).isFalse();
        // The verdict uses the name after unescaping
        assertThat(batchHasWrite("pushkey key=a:cb")).isTrue();
        assertThat(WireCommands.requiresPush("batch")).isFalse();
    }

    /** The interpretation used on the production path ({@code HttpWire.isWrite} treats null as a write, S06 5.2: an unparsable batch is true; request-level assertions are in HttpServerRulesTest). */
    @Test
    void anUnparsableBatchHasNoVerdictAndTheServerTreatsItAsAWrite() {
        assertThat(WireServer.batchHasWrite(null)).isNull();
        assertThat(WireServer.batchHasWrite(new byte[0])).isNull();
        assertThat(WireServer.batchHasWrite("bogus".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isNull();
    }

    private static Boolean batchHasWrite(String cmds) {
        return WireServer.batchHasWrite(cmds.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
    }

    @Test
    void readOnlyServerRefusesBatchWithAWriteAndLeavesTheRepositoryAlone() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.options.push.readOnly = true;
            Path bm = f.repo.resolve(".hg/bookmarks");
            byte[] before = Files.readAllBytes(bm);
            assertThat(f.http("batch", "cmds", "heads ;pushkey namespace=bookmarks,key=zz,old=,new=" + "3".repeat(40)).kind())
                    .isEqualTo("fail");
            assertThat(f.http("pushkey", "namespace", "bookmarks", "key", "zz", "old", "", "new", "3".repeat(40)).kind())
                    .isEqualTo("fail");
            assertThat(f.http("batch", "cmds", "heads ;lookup key=tip").kind()).isEqualTo("text");
            assertThat(Files.readAllBytes(bm)).isEqualTo(before);
        }
    }

    // ---------------------------------------------------------------- W-26.5 clean rejection of a phases request

    @Test
    void phasesRequestWithoutPhasesHeadsCapabilityIsACleanAbortPart() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            for (String caps : new String[] {"HG20,bundle2=HG20", "HG20,bundle2=HG20%0Aphases%3Dother", "HG20"}) {
                WireReplay.Got g = f.http("getbundle", "bundlecaps", caps, "phases", "1");
                assertThat(g.kind()).as(caps).isEqualTo("stream");
                List<String> lines = WireCanon.bundle(g.data());
                assertThat(String.join("\n", lines)).as(caps).contains("part error:abort M")
                        .contains("6d657373616765 " + hex("no common phases exchange method"));
                assertThat(lines.stream().filter(l -> l.startsWith("part ")).count()).as(caps).isEqualTo(1);
            }
        }
    }

    private static String hex(String s) {
        return java.util.HexFormat.of().formatHex(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    // ---------------------------------------------------------------- W-30a, W-31 pull bundle

    private static final String PB_ARGS_HEADS = XF_HEAD;

    private WireReplay.Got pull(WireFixture f, List<String> caps) throws Exception {
        return f.call(HTTP, "getbundle", caps, null, "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D02", "common", Z, "heads",
                PB_ARGS_HEADS);
    }

    @Test
    void bundlespecDecidesWhetherThePullBundleIsUsed() throws Exception {
        String[][] rows = {
            // value, comp list ("-" for none), whether it is used
            // Re-observed on real hg 7.2 (OBS-C1): none is also used only when the peer's comp= contains none (it is used when the header is absent)
            {"none-v2", "-", "1"}, {"none-v2", "comp=none", "1"}, {"none-v2", "comp=zstd", "0"},
            {"none-v2", "comp=zlib", "0"}, {"none-v2", "comp=bzip2", "0"}, {"none-v2", "comp=zstd,zlib", "0"},
            {"none-v2", "comp=zlib,none", "1"}, {"none-v2", "comp=none,bzip2", "1"},
            {"gzip-v2", "-", "1"}, {"gzip-v2", "comp=zlib", "1"}, {"gzip-v2", "comp=zstd,zlib", "1"},
            {"gzip-v2", "comp=none", "0"}, {"gzip-v2", "comp=zstd", "0"},
            {"bzip2-v2", "-", "0"}, {"bzip2-v2", "comp=bzip2", "1"}, {"bzip2-v2", "comp=zlib", "0"},
            {"zstd-v2", "-", "0"}, {"zstd-v2", "comp=zstd", "1"}, {"zstd-v2", "comp=zlib", "0"},
            {"xx-v2", "-", "0"}, {"foo", "-", "0"}, {"gzip-v9", "comp=zlib", "0"},
            {"none-v2;stream=v2", "-", "0"}, {"none-streamv2", "-", "0"},
            {"none-v3", "-", "1"}, {"gzip-v3", "comp=zlib", "1"}, {"none-v1", "-", "1"},
            {"none-v2;cg.version=99", "-", "1"}, {"none-v2;obsolescence=yes", "-", "1"}, {"none-v2;bogus=1", "-", "1"},
        };
        List<String> bad = new ArrayList<>();
        for (String[] row : rows) {
            try (WireFixture f = WireFixture.of("X-fork", "")) {
                Files.writeString(f.repo.resolve(".hg/pullbundles.manifest"), "pb.hg BUNDLESPEC=" + row[0] + " heads=" + XF_HEAD + "\n");
                List<String> caps = row[1].equals("-") ? List.of("partial-pull") : List.of("partial-pull", row[1]);
                boolean used = Arrays.equals(pull(f, caps).data(), Files.readAllBytes(f.repo.resolve(".hg/pb.hg")));
                if (used != row[2].equals("1")) {
                    bad.add(row[0] + " " + row[1] + " used=" + used);
                }
            }
        }
        assertThat(bad).isEmpty();
    }

    @Test
    void aLineWithoutBundlespecIsUsedAndAnotherClientWithoutPartialPullGetsTheNormalAnswer() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "")) {
            Files.writeString(f.repo.resolve(".hg/pullbundles.manifest"), "pb.hg heads=" + XF_HEAD + "\n");
            byte[] file = Files.readAllBytes(f.repo.resolve(".hg/pb.hg"));
            assertThat(pull(f, List.of("partial-pull")).data()).isEqualTo(file);
            assertThat(pull(f, List.of()).data()).isNotEqualTo(file);
        }
    }

    @Test
    void brokenOrEscapingManifestLinesAreSkippedWithOneLogLineEachAndNeverLeakOutsideFiles() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "")) {
            Path outside = f.work.resolve("outside.hg");
            Files.writeString(outside, "SECRET-OUTSIDE");
            Files.createSymbolicLink(f.repo.resolve(".hg/lnk.hg"), outside);
            Files.writeString(f.repo.resolve(".hg/pullbundles.manifest"), String.join("\n",
                    "pb.hg bases=zz",
                    "pb.hg heads=zz",
                    "pb.hg heads=" + "e".repeat(40),
                    "../x.hg heads=" + XF_HEAD,
                    "/etc/passwd heads=" + XF_HEAD,
                    "lnk.hg heads=" + XF_HEAD,
                    "pb.hg heads=" + XF_HEAD, ""));
            byte[] file = Files.readAllBytes(f.repo.resolve(".hg/pb.hg"));
            WireReplay.Got g = pull(f, List.of("partial-pull"));
            assertThat(g.data()).isEqualTo(file);
            assertThat(f.warnings).hasSize(6);
            assertThat(f.skippedLines).containsExactly("1:malformed", "2:malformed", "3:unknown-node", "4:outside-hg",
                    "5:outside-hg", "6:symlink-outside");
            assertThat(String.join("\n", f.warnings)).doesNotContain(f.work.toString()).doesNotContain("SECRET");
            assertThat(new String(g.data(), StandardCharsets.ISO_8859_1)).doesNotContain("SECRET-OUTSIDE");
            // A request that does not announce partial-pull is unaffected
            f.warnings.clear();
            assertThat(pull(f, List.of()).kind()).isEqualTo("stream");
            assertThat(f.warnings).isEmpty();
        }
    }

    // ---------------------------------------------------------------- W-34c the stream check happens inside the lock

    @Test
    void streamRequestWaitingForTheLockSeesASecretChangesetAddedMeanwhile() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "")) {
            f.options.push.lockWaitMillis = 20_000;
            Path lockFile = f.repo.resolve(".hg/store/lock");
            ExecutorService ex = Executors.newSingleThreadExecutor();
            try {
                RepoLock held = RepoLock.acquire(lockFile, 0);
                Future<WireReplay.Got> fut = ex.submit(() -> f.http("stream_out"));
                Thread.sleep(300);
                Files.writeString(f.repo.resolve(".hg/store/phaseroots"), "2 " + XF_HEAD + "\n");
                held.close();
                WireReplay.Got g = fut.get(30, TimeUnit.SECONDS);
                assertThat(g.kind()).isEqualTo("rawstream");
                assertThat(g.data()).isEqualTo("1\n".getBytes(StandardCharsets.ISO_8859_1));
            } finally {
                ex.shutdownNow();
            }
        }
    }

    @Test
    void internalAndArchivedChangesetsBlockStreamsEvenWhenSecretIsAllowed() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "[server]\nuncompressedallowsecret = true\n")) {
            Files.writeString(f.repo.resolve(".hg/store/phaseroots"), "96 " + XF_HEAD + "\n");
            assertThat(f.http("stream_out").data()).isEqualTo("1\n".getBytes(StandardCharsets.ISO_8859_1));
            assertThat(f.text(f.http("capabilities"))).doesNotContain("streamreqs").doesNotContain("stream=v2");
        }
    }

    // ---------------------------------------------------------------- W-35, W-37, W-37a clone bundle

    @Test
    void manifestThatIsALinkOutsideTheRepositoryReadsAsEmpty() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "[extensions]\nclonebundles =\n")) {
            Path outside = f.work.resolve("m.txt");
            Files.writeString(outside, "http://example.org/a.hg BUNDLESPEC=gzip-v2\n");
            Files.createSymbolicLink(f.repo.resolve(".hg/clonebundles.manifest"), outside);
            assertThat(f.http("clonebundles_manifest").data()).isEmpty();
            assertThat(f.http("clonebundles").data()).isEmpty();
        }
    }

    @Test
    void manifestLineEndingsAreNormalised() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "[extensions]\nclonebundles =\n")) {
            Files.writeString(f.repo.resolve(".hg/clonebundles.manifest"), "a BUNDLESPEC=none-v2\r\nb\rc");
            assertThat(f.text(f.http("clonebundles_manifest"))).isEqualTo("a BUNDLESPEC=none-v2\nb\nc\n");
        }
    }

    /** S03 H-29, H-31. */
    @Test
    void inlineHookRunsAfterThePathCheckAndRejectionSendsNothing() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "[hooks]\npretransmit-inline-clone-bundle = echo $HG_CLONEBUNDLEPATH >> ../hook.log\n")) {
            Files.createDirectories(f.repo.resolve(".hg/bundle-cache"));
            Files.writeString(f.repo.resolve(".hg/bundle-cache/a.hg"), "data");
            WireReplay.Got ok = f.http("get_cached_bundle_inline", "path", "a.hg");
            assertThat(ok.kind()).isEqualTo("stream");
            assertThat(ok.data()).isEqualTo(new byte[] {4, 'd', 'a', 't', 'a'});
            assertThat(f.http("get_cached_bundle_inline", "path", "../hgrc").kind()).isEqualTo("fail");
            assertThat(f.http("get_cached_bundle_inline", "path", "missing.hg").kind()).isEqualTo("fail");
            // A name caught by the path check does not call the hook; a missing file that passed the check does (S03 H-31)
            assertThat(Files.readAllLines(f.work.resolve("hook.log"))).containsExactly("a.hg", "missing.hg");
        }
        try (WireFixture f = WireFixture.of("X-fork", "[hooks]\npretransmit-inline-clone-bundle = echo no >&2; exit 1\n")) {
            Files.createDirectories(f.repo.resolve(".hg/bundle-cache"));
            Files.writeString(f.repo.resolve(".hg/bundle-cache/a.hg"), "data");
            WireReplay.Got g = f.call(WireRequest.Transport.SSH, "get_cached_bundle_inline", "path", "a.hg");
            assertThat(g.kind()).isEqualTo("fail");
            assertThat(g.data()).isEmpty();
        }
    }

    // ---------------------------------------------------------------- W-39a limit of the batch answer

    @Test
    void batchAnswerBeyondTheLimitFailsAndTheServerKeepsAnswering() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 520_000; i++) {
                sb.append("heads ;");
            }
            sb.setLength(sb.length() - 1);
            assertThat(f.http("batch", "cmds", sb.toString()).kind()).isEqualTo("fail");
            assertThat(f.http("heads").kind()).isEqualTo("text");
        }
    }

    /** When the application sets {@code batchResponseMaxBytes}, that value is the limit: exactly the limit is allowed, one byte more gives fail (W-39a, D-15). */
    @Test
    void batchAnswerLimitFollowsTheEnvironment() throws Exception {
        String cmds = "heads ;heads ;heads ";
        long size;
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            var got = f.http("batch", "cmds", cmds);
            assertThat(got.kind()).isEqualTo("text");
            size = got.data().length;
        }
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.limits = io.github.search5.hg4j.HgLimits.builder().batchResponseMaxBytes(size).build();
            assertThat(f.http("batch", "cmds", cmds).kind()).as("정확히 한도").isEqualTo("text");
        }
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.limits = io.github.search5.hg4j.HgLimits.builder().batchResponseMaxBytes(size - 1).build();
            assertThat(f.http("batch", "cmds", cmds).kind()).as("한도 + 1").isEqualTo("fail");
            assertThat(f.http("heads").kind()).as("서버는 계속 답한다").isEqualTo("text");
        }
    }

    // ---------------------------------------------------------------- bookmarks excluded from exchange (15a)
    
    // S10 B-111: excluded names vanish from listkeys, batch, lookup and getbundle parts (stream is covered below, fork in GapTbBookmarkRulesTest)
    @Test
    void excludedBookmarksVanishFromEveryReadAndMatchARepositoryWithoutThem() throws Exception {
        String tip = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
        try (WireFixture with = WireFixture.of("W1-linear", ""); WireFixture without = WireFixture.of("W1-linear", "")) {
            Files.writeString(with.repo.resolve(".hg/bookmarks"), Files.readString(with.repo.resolve(".hg/bookmarks"))
                    + tip + " x\n" + tip + " x@1\n" + tip + " r\n");
            Files.writeString(without.repo.resolve(".hg/bookmarks"), Files.readString(without.repo.resolve(".hg/bookmarks"))
                    + tip + " r\n");
            with.options.push.bookmarkExcluded = n -> n.equals("x");
            for (String[] cmd : new String[][] {{"listkeys", "namespace", "bookmarks"}, {"lookup", "key", "x"},
                {"lookup", "key", "x@1"}, {"lookup", "key", "r"}, {"batch", "cmds", "listkeys namespace=bookmarks"}}) {
                WireReplay.Got a = with.http(cmd[0], Arrays.copyOfRange(cmd, 1, cmd.length));
                WireReplay.Got b = without.http(cmd[0], Arrays.copyOfRange(cmd, 1, cmd.length));
                assertThat(a.kind()).isEqualTo(b.kind());
                assertThat(a.data()).as(String.join(" ", cmd)).isEqualTo(b.data());
            }
            String caps = "HG20,bundle2=HG20%0Abookmarks%0Alistkeys";
            for (String bundleArg : new String[] {"bookmarks", "listkeys"}) {
                WireReplay.Got a = with.http("getbundle", "bundlecaps", caps, "cg", "0", "bookmarks", "1", "listkeys", "bookmarks");
                WireReplay.Got b = without.http("getbundle", "bundlecaps", caps, "cg", "0", "bookmarks", "1", "listkeys", "bookmarks");
                assertThat(WireCanon.bundle(a.data())).as(bundleArg).isEqualTo(WireCanon.bundle(b.data()));
            }
            for (String key : new String[] {"x", "x@1"}) {
                for (String[] pk : new String[][] {{"", tip}, {tip, ""}, {tip, Z}}) {
                    assertThat(with.text(with.http("pushkey", "namespace", "bookmarks", "key", key, "old", pk[0], "new", pk[1])))
                            .isEqualTo("0\n");
                }
            }
            assertThat(Files.readString(with.repo.resolve(".hg/bookmarks"))).contains(tip + " x\n");
        }
    }

    // B-110, B-41: there is a single definition of a divergent name (contains @ and does not end with @). Shapes that are not numbers (x@default, x@100, a@b@c) are excluded too when the body is excluded
    @Test
    void divergentNamesOfAnyShapeFollowTheirExcludedBody() throws Exception {
        String tip = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
        String[] names = {"x@default", "x@100", "x@y@z", "x@1"};
        try (WireFixture with = WireFixture.of("W1-linear", ""); WireFixture without = WireFixture.of("W1-linear", "")) {
            StringBuilder extra = new StringBuilder();
            for (String n : names) {
                extra.append(tip).append(' ').append(n).append('\n');
            }
            Files.writeString(with.repo.resolve(".hg/bookmarks"), Files.readString(with.repo.resolve(".hg/bookmarks")) + extra);
            with.options.push.bookmarkExcluded = n -> n.equals("x");
            for (String n : names) {
                WireReplay.Got a = with.http("lookup", "key", n);
                WireReplay.Got b = without.http("lookup", "key", n);
                assertThat(a.kind()).as(n).isEqualTo(b.kind());
                assertThat(a.data()).as(n).isEqualTo(b.data());
            }
        }
    }

    @Test
    void streamCloneNeverCarriesAnExcludedBookmarkName() throws Exception {
        // B-111: what a stream clone (legacy stream_out and bundle2 stream) carries has no excluded names. A repository with excluded names and one without answer identically
        String tip = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
        try (WireFixture with = WireFixture.of("W1-linear", ""); WireFixture without = WireFixture.of("W1-linear", "")) {
            Files.writeString(with.repo.resolve(".hg/bookmarks"), Files.readString(with.repo.resolve(".hg/bookmarks"))
                    + tip + " yona/pull/7/head\n" + tip + " r\n");
            Files.writeString(without.repo.resolve(".hg/bookmarks"), Files.readString(without.repo.resolve(".hg/bookmarks"))
                    + tip + " r\n");
            with.options.push.bookmarkExcluded = n -> n.startsWith("yona/");
            WireReplay.Got a = with.http("stream_out");
            WireReplay.Got b = without.http("stream_out");
            assertThat(a.kind()).isEqualTo(b.kind());
            assertThat(a.data()).isEqualTo(b.data());
            assertThat(new String(a.data(), StandardCharsets.ISO_8859_1)).doesNotContain("yona/pull");
            String caps = "HG20,bundle2=HG20%0Astream%3Dv2%0Abookmarks%0Alistkeys";
            WireReplay.Got c = with.http("getbundle", "bundlecaps", caps, "cg", "0", "stream", "v2", "bookmarks", "1", "listkeys", "bookmarks");
            WireReplay.Got d = without.http("getbundle", "bundlecaps", caps, "cg", "0", "stream", "v2", "bookmarks", "1", "listkeys", "bookmarks");
            assertThat(c.kind()).isEqualTo(d.kind());
            assertThat(WireCanon.bundle(c.data())).isEqualTo(WireCanon.bundle(d.data()));
            assertThat(String.join("\n", WireCanon.bundle(c.data()))).as("stream 파트가 실제로 갔다").contains("part stream2");
            assertThat(new String(c.data(), StandardCharsets.ISO_8859_1)).doesNotContain("yona/pull");
        }
    }

    // ---------------------------------------------------------------- W-47 sha check of largefiles

    @Test
    void largefileIdThatIsNotLowercaseHexNeverTouchesTheFilesystem() throws Exception {
        try (WireFixture f = WireFixture.of("X-large", "")) {
            for (String sha : new String[] {"../../requires", "../hgrc", "", "5F40590C2887DEDDAD09B58C6507CECD34A4DE25", "/etc/hostname",
                "5f40590c2887"}) {
                WireReplay.Got g = f.http("getlfile", "sha", sha);
                assertThat(g.kind()).as(sha).isEqualTo("fail");
                assertThat(g.data()).as(sha).isEmpty();
                assertThat(f.text(f.http("statlfile", "sha", sha))).as(sha).isEqualTo("2\n");
            }
            assertThat(f.http("getlfile", "sha", "5f40590c2887deddad09b58c6507cecd34a4de25").kind()).isEqualTo("rawstream");
        }
    }

    // ---------------------------------------------------------------- reads and rejections do not change the repository

    private static List<String> tree(Path root) throws Exception {
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(p -> !p.endsWith("lock") && !Files.isDirectory(p)).map(p -> {
                try {
                    return root.relativize(p) + " " + Files.size(p) + " " + Arrays.hashCode(Files.readAllBytes(p));
                } catch (java.io.IOException e) {
                    return root.relativize(p) + " ?";
                }
            }).sorted().toList();
        }
    }

    @Test
    void readCommandsAndRefusedWritesLeaveEveryFileAlone() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "[extensions]\nclonebundles =\n")) {
            List<String> before = tree(f.repo.resolve(".hg"));
            String caps = "HG20,bundle2=HG20%0Abookmarks%0Achangegroup%3D01%2C02%2C03%0Alistkeys%0Aphases%3Dheads";
            for (String c : new String[] {"heads", "branchmap", "capabilities", "hello", "clonebundles", "clonebundles_manifest"}) {
                f.http(c);
            }
            f.http("lookup", "key", "tip");
            f.http("listkeys", "namespace", "phases");
            f.http("known", "nodes", XF_HEAD);
            f.http("getbundle", "bundlecaps", caps, "phases", "1", "bookmarks", "1", "listkeys", "bookmarks,phases");
            f.http("getbundle", "bundlecaps", caps, "stream", "1");
            f.http("changegroup", "roots", Z);
            f.http("stream_out");
            f.options.push.bookmarkExcluded = n -> n.equals("a");
            f.http("pushkey", "namespace", "bookmarks", "key", "a", "old", "", "new", XF_HEAD); // excluded name: rejected without a transaction
            f.http("pushkey", "namespace", "bookmarks", "key", "x y\n", "old", "", "new", XF_HEAD); // a malformed name
            f.http("pushkey", "namespace", "obsolete", "key", "a", "old", "", "new", "b");
            List<String> after = new ArrayList<>(tree(f.repo.resolve(".hg")));
            List<String> changed = new ArrayList<>(after);
            changed.removeAll(before);
            List<String> gone = new ArrayList<>(before);
            gone.removeAll(after);
            assertThat(changed).as("바뀌거나 새로 생긴 파일").isEmpty();
            assertThat(gone).as("없어진 파일").isEmpty();
        }
    }

    @Test
    void anInterruptedTransactionBlocksPushkeyButNotReads() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "")) {
            Files.writeString(f.repo.resolve(".hg/store/journal"), "");
            assertThat(f.http("pushkey", "namespace", "bookmarks", "key", "a", "old", "", "new", XF_HEAD).kind()).isEqualTo("fail");
            assertThat(f.http("heads").kind()).isEqualTo("text");
            assertThat(f.http("listkeys", "namespace", "bookmarks").kind()).isEqualTo("text");
            assertThat(f.http("getbundle", "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D02").kind()).isEqualTo("stream");
            assertThat(Files.exists(f.repo.resolve(".hg/bookmarks")) ? Files.readString(f.repo.resolve(".hg/bookmarks")) : "")
                    .doesNotContain(" a\n");
        }
    }

    // ---------------------------------------------------------------- W-3 no internal information in responses

    @Test
    void refusalsNeverCarryServerPathsOrExceptionNames() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "")) {
            String[][] bad = {{"getbundle", "heads", "zz"}, {"known", "nodes", "zz"}, {"between", "pairs", "x"},
                {"branches", "nodes", "e".repeat(40)}, {"changegroup", "roots", ""}, {"get_cached_bundle_inline", "path", "../hgrc"},
                {"getlfile", "sha", "../../x"}, {"pushkey", "namespace", "bookmarks"}, {"batch", "cmds", "bogus x=y"},
                {"getbundle", "bundlecaps", "HG20", "stream", "1"}};
            for (String[] c : bad) {
                WireReplay.Got g = f.http(c[0], Arrays.copyOfRange(c, 1, c.length));
                String body = f.text(g);
                assertThat(body).as(c[0]).doesNotContain(f.work.toString()).doesNotContain("Exception")
                        .doesNotContain("io.github");
            }
        }
    }

    // ---------------------------------------------------------------- server hooks (S03 H-9a, H-23a)

    @Test
    void listkeysHooksSeeTheSameBookmarkNamesAsTheClient() throws Exception {
        String tip = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
        try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\nprelistkeys = echo pre $HG_NAMESPACE >> ../hook.log\n"
                + "listkeys = echo post $HG_NAMESPACE $HG_VALUES >> ../hook.log\n")) {
            Files.writeString(f.repo.resolve(".hg/bookmarks"), Files.readString(f.repo.resolve(".hg/bookmarks")) + tip + " hidden\n");
            f.options.push.bookmarkExcluded = n -> n.equals("hidden");
            assertThat(f.text(f.http("listkeys", "namespace", "bookmarks"))).doesNotContain("hidden");
            List<String> log = Files.readAllLines(f.work.resolve("hook.log"));
            assertThat(log).hasSize(2);
            assertThat(log.get(0)).isEqualTo("pre bookmarks");
            assertThat(log.get(1)).startsWith("post bookmarks {'mark1': '").doesNotContain("hidden");
        }
    }

    @Test
    void prelistkeysAndPreoutgoingCanRejectAndOutgoingRunsAfterTheAnswer() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\nprelistkeys = exit 1\n")) {
            assertThat(f.http("listkeys", "namespace", "bookmarks").kind()).isEqualTo("fail");
        }
        try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\npreoutgoing = exit 1\n")) {
            // An HTTP bundle2 getbundle reports a hook failure as a bundle2 with a single ERROR:ABORT part (S06 recorded expectation err-hgerror-hook); SSH does the same (S06 T-55); only a request that does not accept bundle2 gets fail
            assertThat(f.http("getbundle", "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D02").kind()).isEqualTo("stream");
            assertThat(f.call(WireRequest.Transport.SSH, "getbundle", "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D02").kind()).isEqualTo("stream");
            assertThat(f.call(WireRequest.Transport.SSH, "getbundle").kind()).isEqualTo("fail");
            assertThat(f.http("changegroup", "roots", Z).kind()).isEqualTo("fail");
            // When there is nothing to send, preoutgoing does not run
            assertThat(f.http("getbundle", "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D02", "cg", "0").kind()).isEqualTo("stream");
        }
        try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\noutgoing = echo out $HG_SOURCE >> ../hook.log\n")) {
            assertThat(f.http("getbundle", "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D02").kind()).isEqualTo("stream");
            assertThat(Files.readAllLines(f.work.resolve("hook.log"))).containsExactly("out serve");
        }
    }

    /**
     * When {@code prelistkeys} rejects while the {@code LISTKEYS} part of getbundle is being built, the answer, as in hg, is an HTTP 200 bundle2
     * carrying an {@code ERROR:ABORT} part (text {@code prelistkeys hook exited with status 1}); observed on real hg 7.2.
     */
    @Test
    void aPrelistkeysRejectionInsideGetbundleIsAnErrorAbortPart() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\nprelistkeys = exit 1\n")) {
            WireReplay.Got g = f.http("getbundle", "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D02%0Alistkeys", "cg", "0", "listkeys", "bookmarks");
            assertThat(g.kind()).isEqualTo("stream");
            String text = String.join("\n", WireCanon.bundle(g.data()));
            assertThat(text).contains("part error:abort M").contains("6d657373616765 " + hex("prelistkeys hook exited with status 1"));
        }
    }
}
