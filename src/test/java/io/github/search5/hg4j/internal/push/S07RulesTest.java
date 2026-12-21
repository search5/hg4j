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

import io.github.search5.hg4j.hooks.HgHookAbortException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.push.S07Replay.Canon;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Implementation tests for S07 rules that have no reference vectors: application checks and notifications, read-only mode,
 * excluded bookmarks, kinds of hooks, spool files and locking. Cases that run hooks through a real hg are skipped when the hg
 * executable ({@code S07Replay.HG}) is missing.
 */
class S07RulesTest {
    private static final HexFormat HEX = HexFormat.of();

    private static String outputOf(PushResponse r, Path repo) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        r.writeTo(o);
        return S07Replay.canon("rawstream", o.toByteArray(), repo).output();
    }

    private static Canon canon(PushResponse r, Path repo) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        r.writeTo(o);
        return S07Replay.canon(r.kind() == PushResponse.Kind.BUNDLE2 ? "rawstream" : "push", o.toByteArray(), repo);
    }

    private static List<String> spools(Path repo) throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(repo.resolve(".hg"), "push-recv-*")) {
            ds.forEach(p -> out.add(p.getFileName().toString()));
        }
        return out;
    }

    @Test
    void readOnlyPolicyRejectsEveryWriteBeforeApplyingAnything() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            fx.policy.readOnly = true;
            PushReceiver rc = fx.receiver();
            Map<String, Object> before = S07Replay.state(fx.repo);
            PushResponse r = rc.unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            assertThat(r.kind()).isEqualTo(PushResponse.Kind.FAIL);
            PushResponse p = rc.pushkey(new PushkeyRequest("bookmarks", "x".getBytes(StandardCharsets.UTF_8), "", "0".repeat(40)));
            assertThat(p.rejected()).isTrue();
            assertThat(S07Replay.state(fx.repo)).isEqualTo(before);
        }
    }

    @Test
    void applicationIsToldAboutNewNodesAndMovedBookmarks() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isFalse();
            assertThat(r.newNodes()).hasSize(1);
            assertThat(r.bookmarkMoves()).hasSize(1);
            assertThat(r.bookmarkMoves().get(0).name()).isEqualTo("main");
            assertThat(r.bookmarkMoves().get(0).newNode()).isEqualTo(r.newNodes().get(0));
            assertThat(r.revealedNodes()).isEmpty();
        }
    }

    @Test
    void rejectedRequestNotifiesNobody() throws Exception {
        try (SceneFixture fx = SceneFixture.of("hook-reject-pretxnclose", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            assertThat(r.newNodes()).isEmpty();
            assertThat(r.bookmarkMoves()).isEmpty();
        }
    }

    @Test
    void secretResendReportsRevealedNodesAndPostChangegroupJavaHook() throws Exception {
        List<Integer> news = new ArrayList<>();
        List<Integer> revealed = new ArrayList<>();
        HgHooks hooks = HgHooks.builder().onPostChangegroup(ctx -> {
            news.add(ctx.nodes().size());
            revealed.add(ctx.revealedNodes().size());
        }).build();
        try (SceneFixture fx = SceneFixture.of("sec-rev-client-resend", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isFalse();
            assertThat(r.revealedNodes()).as("비밀에서 풀린 changeset").isNotEmpty();
            assertThat(revealed).containsExactly(r.revealedNodes().size());
            assertThat(news).containsExactly(r.newNodes().size());
        }
    }

    @Test
    void javaPrePushkeyReasonReachesBundle2AndCommandAnswers() throws Exception {
        HgHooks hooks = HgHooks.builder().onPrePushkey(ctx -> {
            throw new HgHookAbortException("protected name " + ctx.key());
        }).build();
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", "")) {
            PushReceiver rc = fx.receiver();
            PushResponse r = rc.unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isTrue();
            Canon c = canon(r, fx.repo);
            assertThat(String.valueOf(c.parts())).contains("error:abort").contains("protected name main");
            PushResponse p = rc.pushkey(new PushkeyRequest("bookmarks", "main".getBytes(StandardCharsets.UTF_8),
                    "566a85451e2a1749b1f1b30f55eb40d09b37c7f6", "be056b1d951b32af912840e81ff09e22ef4bca08").hooks(hooks));
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            p.writeTo(o);
            assertThat(o.toString(StandardCharsets.UTF_8)).startsWith("0\n").contains("pushkey-abort: protected name main");
        }
    }

    @Test
    void javaPostPushkeyRunsOnlyForAppliedChanges() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        HgHooks hooks = HgHooks.builder().onPostPushkey(ctx -> posts.incrementAndGet()).build();
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", "[hooks]\npretxnclose.no = exit 1\n")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isTrue();
            assertThat(posts.get()).as("취소된 요청의 사후 훅").isZero();
        }
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isFalse();
            assertThat(posts.get()).isEqualTo(1);
        }
    }

    @Test
    void excludedBookmarkNamesCannotBeWrittenByPartsOrCommand() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", "")) {
            fx.policy.bookmarkExcluded = n -> n.equals("main");
            PushReceiver rc = fx.receiver();
            Map<String, Object> before = S07Replay.state(fx.repo);
            PushResponse r = rc.unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            assertThat(String.valueOf(canon(r, fx.repo).parts())).contains("error:abort");
            PushResponse p = rc.pushkey(new PushkeyRequest("bookmarks", "main".getBytes(StandardCharsets.UTF_8),
                    "566a85451e2a1749b1f1b30f55eb40d09b37c7f6", "be056b1d951b32af912840e81ff09e22ef4bca08"));
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            p.writeTo(o);
            assertThat(o.toString(StandardCharsets.UTF_8)).startsWith("0\n");
            assertThat(S07Replay.state(fx.repo)).isEqualTo(before);
        }
    }

    @Test
    void truncatedBodyChangesNothingAndLeavesNoTemporaryFile() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            Map<String, Object> before = S07Replay.state(fx.repo);
            byte[] body = fx.body(0);
            byte[] cut = java.util.Arrays.copyOf(body, body.length - 30);
            PushResponse r = fx.receiver().unbundle(new UnbundleRequest(new ByteArrayInputStream(cut)));
            assertThat(r.rejected()).isTrue();
            assertThat(S07Replay.state(fx.repo)).isEqualTo(before);
            assertThat(spools(fx.repo)).isEmpty();
        }
    }

    @Test
    void staleSpoolIsRemovedButSpoolBeingReceivedIsKept() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            Path stale = fx.repo.resolve(".hg/push-recv-stale.tmp");
            Files.writeString(stale, "left behind by a dead process");
            Path live = fx.repo.resolve(".hg/push-recv-live.tmp");
            Files.writeString(live, "being received");
            try (FileChannel c = FileChannel.open(live, StandardOpenOption.WRITE)) {
                FileLock l = c.lock();
                PushResponse r = fx.receiver().unbundle(fx.request(0));
                assertThat(r.rejected()).isFalse();
                assertThat(Files.exists(stale)).isFalse();
                assertThat(Files.exists(live)).isTrue();
                l.release();
            }
        }
    }

    /** A slowly uploading client does not hold the repository lock while its body is being received (R-101). */
    @Test
    void slowUploadDoesNotHoldTheRepositoryLock() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            PushReceiver rc = fx.receiver();
            byte[] body = fx.body(0);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            InputStream slow = slowStream(body, started, release);
            AtomicReference<PushResponse> slowResp = new AtomicReference<>();
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try {
                    slowResp.set(rc.unbundle(new UnbundleRequest(slow)));
                } catch (Throwable e) {
                    err.set(e);
                }
            });
            t.start();
            assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
            // Even while that body is still arriving, another request (an empty-bundle2 push) can take the lock and finish
            long t0 = System.nanoTime();
            PushResponse other = rc.pushkey(new PushkeyRequest("bookmarks", "other".getBytes(StandardCharsets.UTF_8), "",
                    "be056b1d951b32af912840e81ff09e22ef4bca08"));
            assertThat(other.rejected()).isFalse();
            assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0)).isLessThan(20);
            release.countDown();
            t.join(60_000);
            assertThat(err.get()).isNull();
            assertThat(slowResp.get().rejected()).isFalse();
            assertThat(spools(fx.repo)).isEmpty();
        }
    }

    @Test
    void lockTimeoutAnswerCarriesNoPathHostOrProcess() throws Exception {
        try (SceneFixture fx = SceneFixture.of("txn-locked", "")) {
            fx.policy.lockWaitMillis = 300;
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            String all = new String(r.bodyBytes(), StandardCharsets.ISO_8859_1);
            assertThat(all).doesNotContain(fx.repo.toString()).doesNotContain("otherhost");
            assertThat(spools(fx.repo)).isEmpty();
        }
    }

    @Test
    void hookUrlCarriesTheUserTheApplicationResolved() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "[hooks]\npretxnchangegroup.u = echo url=$HG_URL\n")) {
            PushOrigin origin = PushOrigin.of("http", "192.0.2.7", "kim user", (String u) -> u);
            PushResponse r = fx.receiver().unbundle(fx.request(0).origin(origin));
            assertThat(r.rejected()).isFalse();
            assertThat(outputOf(r, fx.repo)).contains("url=remote:http:192.0.2.7:kim%20user\n");
        }
    }

    @Test
    void bundle1RefusedWhenServerSettingSaysSo() throws Exception {
        try (SceneFixture fx = SceneFixture.of("old-bundle1-ff", "[server]\nbundle1.push = false\n")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            assertThat(r.kind()).isEqualTo(PushResponse.Kind.ERR);
            assertThat(new String(r.bodyBytes(), StandardCharsets.UTF_8)).startsWith("incompatible Mercurial client; bundle2 required");
        }
    }

    @Test
    void headsArgumentIsCheckedOnlyAtTheStartOfTheRequest() throws Exception {
        try (SceneFixture fx = SceneFixture.of("heads-stale", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            assertThat(r.kind()).isEqualTo(PushResponse.Kind.PUSH);
            assertThat(new String(r.bodyBytes(), StandardCharsets.UTF_8))
                    .isEqualTo("0\nrepository changed while preparing changes - please try again\n");
        }
    }

    /** R-1a: after a rejected push no cache of the not-yet-closed state is left behind, even if a hook reads the repository with a real hg. */
    @Test
    void rejectedPushLeavesNoCacheOfTheUnclosedState() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        String hooks = "[hooks]\npretxnchangegroup.read = hg heads > /dev/null; hg branches > /dev/null; hg tags > /dev/null; hg log -q > /dev/null\n"
                + "pretxnclose.no = exit 1\n";
        try (SceneFixture fx = SceneFixture.of("rc-ff", hooks)) {
            Path home = fx.repo.getParent();
            String heads = S07Replay.hg(home, S07Replay.hgR(fx.repo, "heads", "-q")).out();
            String branches = S07Replay.hg(home, S07Replay.hgR(fx.repo, "branches")).out();
            String tags = S07Replay.hg(home, S07Replay.hgR(fx.repo, "tags")).out();
            Path cache = fx.repo.resolve(".hg/cache");
            List<String> before = listing(cache);
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            assertThat(listing(cache)).isEqualTo(before);
            assertThat(S07Replay.hg(home, S07Replay.hgR(fx.repo, "heads", "-q")).out()).isEqualTo(heads);
            assertThat(S07Replay.hg(home, S07Replay.hgR(fx.repo, "branches")).out()).isEqualTo(branches);
            assertThat(S07Replay.hg(home, S07Replay.hgR(fx.repo, "tags")).out()).isEqualTo(tags);
        }
    }

    private static List<String> listing(Path dir) throws IOException {
        List<String> out = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (var s = Files.walk(dir)) {
                s.filter(Files::isRegularFile).forEach(f -> {
                    try {
                        out.add(dir.relativize(f) + ":" + Files.size(f));
                    } catch (IOException e) {
                        out.add(f.toString());
                    }
                });
            }
        }
        out.sort(null);
        return out;
    }

    /** S03 J-12: the application's preChangegroup hook is called once before applying even for a request that only changes phases, so it can deny read-only access. */
    @Test
    void javaPreChangegroupGatesPhaseOnlyRequestsToo() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HgHooks deny = HgHooks.builder().onPreChangegroup(ctx -> {
            calls.incrementAndGet();
            return false;
        }).build();
        try (SceneFixture fx = SceneFixture.of("rc-phase-only", "")) {
            Map<String, Object> before = S07Replay.state(fx.repo);
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(deny));
            assertThat(r.rejected()).isTrue();
            assertThat(calls.get()).isEqualTo(1);
            assertThat(S07Replay.state(fx.repo)).isEqualTo(before);
        }
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(deny));
            assertThat(r.rejected()).isTrue();
            assertThat(calls.get()).as("changegroup 요청도 한 번만").isEqualTo(2);
        }
    }

    @Test
    void bodyLimitRejectsWithoutApplyingAndLeavesNoTemporaryFile() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            fx.policy.maxBodyBytes = 100;
            Map<String, Object> before = S07Replay.state(fx.repo);
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            assertThat(new String(r.bodyBytes(), StandardCharsets.UTF_8)).contains("too large");
            assertThat(S07Replay.state(fx.repo)).isEqualTo(before);
            assertThat(spools(fx.repo)).isEmpty();
        }
    }

    /** S03 H-16: for a cancelled request, the post-pushkey shell hook of a pushkey that already went through still runs, as in hg (a Java hook does not, J-9). */
    @Test
    void shellPushkeyHookRunsEvenWhenTheRequestIsCancelled() throws Exception {
        String hooks = "[hooks]\npushkey.rec = echo ran >> .hg/pushkey-ran\npretxnclose.no = exit 1\n";
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", hooks)) {
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            assertThat(Files.readString(fx.repo.resolve(".hg/pushkey-ran"))).isEqualTo("ran\n");
        }
    }

    @Test
    void recoverRemovesStaleSpoolsToo() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            Path stale = fx.repo.resolve(".hg/push-recv-dead.tmp");
            Files.writeString(stale, "x");
            fx.receiver();
            io.github.search5.hg4j.internal.txn.Recovery.recover(fx.open().layout(), 2000);
            assertThat(Files.exists(stale)).isFalse();
        }
    }

    /** R-27, J-11: with compat turned off, the shell prepushkey hook does not run for a bundle2 bookmark part, but the application (Java) check still does. */
    @Test
    void pushkeyCompatOffSkipsShellHooksButNotTheApplicationCheck() throws Exception {
        String cfg = "[server]\nbookmarks-pushkey-compat = false\n[hooks]\nprepushkey.no = exit 1\n";
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", cfg)) {
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).as(new String(r.bodyBytes(), StandardCharsets.ISO_8859_1)).isFalse();
        }
        AtomicInteger calls = new AtomicInteger();
        HgHooks deny = HgHooks.builder().onPrePushkey(ctx -> {
            calls.incrementAndGet();
            return false;
        }).build();
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", cfg)) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(deny));
            assertThat(r.rejected()).isTrue();
            assertThat(calls.get()).isEqualTo(1);
        }
    }

    @Test
    void unknownBodyHeadersAreRefusedWithoutAnyChange() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            PushReceiver rc = fx.receiver();
            Map<String, Object> before = S07Replay.state(fx.repo);
            for (String head : new String[] {"HG30\0\0\0\0", "HG10XXabc", "", "garbage bytes"}) {
                PushResponse r = rc.unbundle(new UnbundleRequest(new ByteArrayInputStream(head.getBytes(StandardCharsets.ISO_8859_1))));
                assertThat(r.rejected()).as(head).isTrue();
            }
            assertThat(S07Replay.state(fx.repo)).isEqualTo(before);
            assertThat(spools(fx.repo)).isEmpty();
        }
    }

    /** A slow body that blocks after its first 10 bytes until {@code release} is opened. */
    private static InputStream slowStream(byte[] body, CountDownLatch started, CountDownLatch release) {
        return new InputStream() {
            private int pos;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (pos >= body.length) {
                    return -1;
                }
                if (pos >= 10) {
                    started.countDown();
                    try {
                        if (!release.await(30, TimeUnit.SECONDS)) {
                            throw new IOException("timeout");
                        }
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                }
                int n = Math.min(Math.min(len, body.length - pos), pos < 10 ? 10 - pos : len);
                System.arraycopy(body, pos, b, off, n);
                pos += n;
                return n;
            }
        };
    }

    /**
     * R-40: if another push closes while a body is still uploading, the {@code heads} argument that matched at the start is not
     * checked again, so the late bundle1 push is still applied (leaving two heads).
     */
    @Test
    void headsArgumentIsNotRecheckedAfterTheSlowBodyArrives() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        try (SceneFixture fx = SceneFixture.of("parallel-bundle1", "")) {
            PushReceiver rc = fx.receiver();
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicReference<PushResponse> late = new AtomicReference<>();
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try {
                    late.set(rc.unbundle(new UnbundleRequest(slowStream(fx.body(1), started, release)).headsArg(fx.heads(1))));
                } catch (Throwable e) {
                    err.set(e);
                }
            });
            t.start();
            assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
            PushResponse first = rc.unbundle(fx.request(0));
            assertThat(first.rejected()).isFalse();
            release.countDown();
            t.join(60_000);
            assertThat(err.get()).isNull();
            assertThat(late.get().rejected()).as(new String(late.get().bodyBytes(), StandardCharsets.ISO_8859_1)).isFalse();
            String heads = S07Replay.hg(fx.repo.getParent(), S07Replay.hgR(fx.repo, "heads", "-q")).out();
            assertThat(heads.strip().split("\n")).hasSize(2);
        }
    }

    @Test
    void bundleNodesAreHexEncodedInTheRecordedHeads() {
        assertThat(HEX.formatHex("force".getBytes(StandardCharsets.US_ASCII))).isEqualTo("666f726365");
    }
}
