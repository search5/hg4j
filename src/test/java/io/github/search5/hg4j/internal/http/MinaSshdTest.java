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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * {@code HgSshServer} on a real MINA SSHD 2.20.1 server with public-key authentication only (S06 section 12: real connections over MINA SSHD). Connections are handled by the test-source
 * {@code MinaSshdAdapter}, which serves as an example of how an application would integrate. Real hg clients (7.2 and Rust 7.2.4) connect through {@code ssh://} URLs via a wrapper
 * script ({@code ui.ssh}) in a temporary directory that runs a real {@code ssh}.
 */
class MinaSshdTest {
    private static void clean(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
        String all = r.out() + r.err();
        assertThat(all).as(what).doesNotContain("Traceback").doesNotContain("abort:").doesNotContain("warning:");
    }

    private static S06Scenes.Run hg(String bin, MinaSshdFx fx, java.nio.file.Path script, Path cwd, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of(args));
        a.addAll(fx.sshConfig(script));
        return ContainerFx.hg(bin, fx.dir, cwd, a.toArray(String[]::new));
    }

    /**
     * When the client (hg) has received the whole response and closes the channel first at the end of a connection, the server's last flush fails with SshChannelClosedException (an IOException).
     * That matches the contract of {@code handle} (I/O errors of the streams are thrown); exit code 255 is the adapter's business and does not affect the outcome of the exchange (see the verify above).
     * No other failure may occur.
     */
    private static void assertClosedByClientOnly(MinaSshdFx fx) {
        assertThat(fx.adapter.exitCodes).isNotEmpty().isSubsetOf(0, 255);
        for (Throwable t : fx.adapter.ioFailures) {
            assertThat(t).isInstanceOf(org.apache.sshd.common.channel.exception.SshChannelClosedException.class);
        }
    }

    private void exchange(String bin) throws Exception {
        try (MinaSshdFx fx = MinaSshdFx.linear(HgServerPolicy.defaults(), null)) {
            Path dir = fx.dir;
            String url = fx.url("writer", "repo");
            Path one = dir.resolve("one");
            Path two = dir.resolve("two");
            S06Scenes.Run r = hg(bin, fx, fx.wrapper, dir, "clone", url, one.toString());
            clean(r, "clone");
            assertThat(r.out() + r.err()).contains("added 5 changesets");
            clean(hg(bin, fx, fx.wrapper, dir, "clone", url, two.toString()), "second clone");
            Files.writeString(one.resolve("new1"), "new1\n");
            clean(ContainerFx.hg(bin, dir, one, "-R", one.toString(), "commit", "-Am", "new1", "-d", "0 0", "-q"), "commit");
            r = hg(bin, fx, fx.wrapper, one, "-R", one.toString(), "push", "-f", url);
            clean(r, "push");
            assertThat(r.out() + r.err()).contains("added 1 changesets with 1 changes to 1 files");
            clean(hg(bin, fx, fx.wrapper, two, "-R", two.toString(), "pull", url), "pull");
            clean(hg(bin, fx, fx.wrapper, dir, "identify", url), "identify");
            r = hg(bin, fx, fx.wrapper, one, "-R", one.toString(), "incoming", url);
            assertThat(r.out()).contains("no changes found");
            S06Scenes.Run log = S06Scenes.hg(S06Scenes.HG, dir, null, List.of("-R", fx.repo.toString(), "log", "-T", "{desc} "), 60);
            assertThat(log.out()).contains("new1");
            for (Path p : List.of(fx.repo, one, two)) {
                S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, dir, null, List.of("-R", p.toString(), "verify", "-q"), 120);
                assertThat(v.code()).as(p + " verify\n" + v.out() + v.err()).isZero();
            }
            assertThat(fx.adapter.failures).isEmpty();
            System.out.println("[MinaSshd] 교환 뒤 종료 코드 " + fx.adapter.exitCodes + " 입출력 예외 " + fx.adapter.ioFailures);
            assertClosedByClientOnly(fx);
            assertThat(fx.adapter.commands).allMatch(c -> c.equals("hg -R repo serve --stdio"));
        }
    }

    @Test
    void realHg72ClonePullPushIdentifyIncomingThroughMinaSshd() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        exchange(S06Scenes.HG);
    }

    @Test
    void rustHg724ClonePullPushIdentifyIncomingThroughMinaSshd() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG_RUST))).isTrue();
        exchange(S06Scenes.HG_RUST);
    }

    @Test
    void aReadOnlyUserCanCloneAndPullButItsPushIsRejectedWithTheReasonOnTheErrorChannel() throws Exception {
        try (MinaSshdFx fx = MinaSshdFx.linear(HgServerPolicy.defaults(), null)) {
            Path dir = fx.dir;
            String url = fx.url("reader", "repo");
            Path one = dir.resolve("one");
            clean(hg(S06Scenes.HG, fx, fx.wrapper, dir, "clone", url, one.toString()), "읽기 전용 사용자의 clone");
            Files.writeString(one.resolve("ro"), "ro\n");
            clean(ContainerFx.hg(S06Scenes.HG, dir, one, "-R", one.toString(), "commit", "-Am", "ro", "-d", "0 0", "-q"), "commit");
            String before = S06Scenes.stateHash(fx.repo);
            S06Scenes.Run r = hg(S06Scenes.HG, fx, fx.wrapper, one, "-R", one.toString(), "push", "-f", url);
            String all = r.out() + r.err();
            System.out.println("[MinaSshd] 읽기 전용 push: 종료 " + r.code() + "\n" + all);
            assertThat(r.code()).as(all).isNotZero();
            assertThat(all).contains("abort: unexpected remote reply: repository is read-only");
            assertThat(S06Scenes.stateHash(fx.repo)).as("거절된 쓰기 뒤 저장소 불변").isEqualTo(before);
            // after the same kind of connection, a user who is not read-only pushes normally
            clean(hg(S06Scenes.HG, fx, fx.wrapper, one, "-R", one.toString(), "push", "-f", fx.url("writer", "repo")), "writer push");
            assertThat(fx.adapter.failures).isEmpty();
        }
    }

    @Test
    void anUnknownKeyAndAMissingKeyAreRefusedAtAuthenticationAndNeverReachTheServer() throws Exception {
        try (MinaSshdFx fx = MinaSshdFx.linear(HgServerPolicy.defaults(), null)) {
            Path dir = fx.dir;
            for (Path script : List.of(fx.strangerWrapper, fx.noKeyWrapper)) {
                S06Scenes.Run r = hg(S06Scenes.HG, fx, script, dir, "clone", fx.url("writer", "repo"), dir.resolve("x-" + script.getFileName()).toString());
                String all = r.out() + r.err();
                System.out.println("[MinaSshd] " + script.getFileName() + " clone: 종료 " + r.code() + "\n" + all);
                assertThat(r.code()).as(all).isNotZero();
                assertThat(all.toLowerCase()).containsAnyOf("permission denied", "no suitable response", "cannot connect");
                MinaSshdFx.Raw raw = fx.rawSsh(script, "writer", "hg -R repo serve --stdio", "hello\n".getBytes(StandardCharsets.ISO_8859_1));
                assertThat(raw.exit()).isNotZero();
                assertThat(raw.out()).isEmpty();
                assertThat(raw.err()).containsIgnoringCase("permission denied");
            }
            assertThat(fx.adapter.commands).as("서버까지 오지 못함").isEmpty();
            assertThat(fx.adapter.failures).isEmpty();
        }
    }

    @Test
    void anUnknownRepositoryAndOtherCommandsAreRefusedWithTheReasonAndANonZeroExit() throws Exception {
        try (MinaSshdFx fx = MinaSshdFx.linear(HgServerPolicy.defaults(), null)) {
            S06Scenes.Run r = hg(S06Scenes.HG, fx, fx.wrapper, fx.dir, "clone", fx.url("writer", "nosuch"), fx.dir.resolve("x").toString());
            String all = r.out() + r.err();
            System.out.println("[MinaSshd] 없는 저장소 clone: 종료 " + r.code() + "\n" + all);
            assertThat(r.code()).isNotZero();
            assertThat(all).contains("remote: access denied");
            MinaSshdFx.Raw raw = fx.rawSsh(fx.wrapper, "writer", "hg -R nosuch serve --stdio", "hello\nheads\n".getBytes(StandardCharsets.ISO_8859_1));
            System.out.println("[MinaSshd] 직접 ssh, 없는 저장소: 종료 " + raw.exit() + " 표준 출력 " + new String(raw.out(), StandardCharsets.ISO_8859_1).replace("\n", "\\n")
                    + " 표준 오류 " + raw.err().replace("\n", "\\n"));
            assertThat(raw.exit()).isEqualTo(255);
            assertThat(new String(raw.out(), StandardCharsets.ISO_8859_1)).as("오류 채널이 있으면 표준 출력에는 빈 줄").endsWith("\n\n");
            assertThat(raw.err()).contains("access denied");
            raw = fx.rawSsh(fx.wrapper, "writer", "ls /", new byte[0]);
            assertThat(raw.exit()).isEqualTo(255);
            assertThat(raw.out()).isEmpty();
            assertThat(raw.err()).contains("unsupported command");
            assertThat(fx.adapter.failures).isEmpty();
        }
    }

    @Test
    void aServerSideAbortShowsOnTheClientErrorChannelAndTheExitCodeStaysZeroForTheSession() throws Exception {
        HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().onPreTransaction(ctx -> false).build()).build();
        try (MinaSshdFx fx = MinaSshdFx.linear(policy, null)) {
            Path dir = fx.dir;
            String url = fx.url("writer", "repo");
            Path one = dir.resolve("one");
            clean(hg(S06Scenes.HG, fx, fx.wrapper, dir, "clone", url, one.toString()), "clone");
            Files.writeString(one.resolve("hk"), "hk\n");
            clean(ContainerFx.hg(S06Scenes.HG, dir, one, "-R", one.toString(), "commit", "-Am", "hk", "-d", "0 0", "-q"), "commit");
            String before = S06Scenes.stateHash(fx.repo);
            S06Scenes.Run r = hg(S06Scenes.HG, fx, fx.wrapper, one, "-R", one.toString(), "push", "-f", url);
            String all = r.out() + r.err();
            System.out.println("[MinaSshd] 사전 훅 거절 push: 종료 " + r.code() + "\n" + all);
            assertThat(r.code()).as(all).isNotZero();
            assertThat(all).contains("remote:");
            assertThat(S06Scenes.stateHash(fx.repo)).isEqualTo(before);
            assertThat(fx.adapter.failures).isEmpty();
        }
    }

    @Test
    void eightConcurrentSessionsAllSucceed() throws Exception {
        try (MinaSshdFx fx = MinaSshdFx.linear(HgServerPolicy.defaults(), null)) {
            int n = 8;
            ExecutorService pool = Executors.newFixedThreadPool(n);
            try {
                List<Future<S06Scenes.Run>> fs = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    int k = i;
                    fs.add(pool.submit(() -> hg(S06Scenes.HG, fx, fx.wrapper, fx.dir, "clone", "-U", fx.url("writer", "repo"),
                            fx.dir.resolve("c" + k).toString())));
                }
                for (Future<S06Scenes.Run> f : fs) {
                    S06Scenes.Run r = f.get(240, TimeUnit.SECONDS);
                    assertThat(r.code()).as(r.out() + r.err()).isZero();
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(fx.adapter.failures).isEmpty();
            assertClosedByClientOnly(fx);
            for (int i = 0; i < n; i++) {
                S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.dir.resolve("c" + i).toString(), "verify", "-q"), 120);
                assertThat(v.code()).as(v.out() + v.err()).isZero();
            }
        }
    }

    @Test
    void theGateRefusesAReadCommandWithBusyOnTheErrorChannelWhileSlowReadersHoldThePermits() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentRequests(2).maxConcurrentAnonymousRequests(2).requestGateWait(Duration.ofMillis(300)).build();
        try (MinaSshdFx fx = MinaSshdFx.big(24, false, limits)) {
            String getbundle = getbundleRequest(fx);
            List<Process> slow = new ArrayList<>();
            try {
                for (int i = 0; i < 2; i++) {
                    Process p = startSsh(fx, getbundle);
                    assertThat(p.getInputStream().readNBytes(64 * 1024)).hasSize(64 * 1024);
                    slow.add(p);
                }
                MinaSshdFx.Raw raw = fx.rawSsh(fx.wrapper, "writer", "hg -R repo serve --stdio", "heads\n".getBytes(StandardCharsets.ISO_8859_1));
                System.out.println("[MinaSshd] 허가가 찬 뒤 heads: 종료 " + raw.exit() + " 표준 출력 " + raw.out().length + "바이트 표준 오류 "
                        + raw.err().replace("\n", "\\n"));
                assertThat(raw.err()).contains("server busy");
                assertThat(raw.out()).isEmpty();
            } finally {
                for (Process p : slow) {
                    p.destroyForcibly();
                }
            }
            assertThat(fx.adapter.finished.tryAcquire(3, 60, TimeUnit.SECONDS)).as("끊긴 접속들이 끝남").isTrue();
            for (int i = 0; i < 3; i++) {
                MinaSshdFx.Raw raw = fx.rawSsh(fx.wrapper, "writer", "hg -R repo serve --stdio", "heads\n".getBytes(StandardCharsets.ISO_8859_1));
                assertThat(raw.exit()).as("허가가 풀림 " + i + " " + raw.err()).isZero();
                assertThat(new String(raw.out(), StandardCharsets.ISO_8859_1)).matches("\\d+\\n[0-9a-f]{40}\\n");
            }
            assertThat(fx.adapter.failures).isEmpty();
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "verify", "-q"), 300);
            assertThat(v.code()).as(v.out() + v.err()).isZero();
        }
    }

    @Test
    void aRealPushIsRefusedWithBusyWhileAStalledPushHoldsTheOnlyWritePermit() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentWriteRequests(1).requestGateWait(Duration.ofMillis(300)).build();
        try (MinaSshdFx fx = MinaSshdFx.linear(HgServerPolicy.defaults(), limits)) {
            Path clone = fx.dir.resolve("clone");
            clean(hg(S06Scenes.HG, fx, fx.wrapper, fx.dir, "clone", fx.url("writer", "repo"), clone.toString()), "clone");
            java.nio.file.Files.writeString(clone.resolve("pushed.txt"), "x\n");
            clean(hg(S06Scenes.HG, fx, fx.wrapper, clone, "commit", "-A", "-m", "p", "-u", "u"), "commit");
            Process holder = startSsh(fx, "unbundle\nheads 10\n666f726365");
            try {
                assertThat(holder.getInputStream().readNBytes(2)).hasSize(2); // reply asking for the body
                Thread.sleep(1000);
                String before = S06Scenes.stateHash(fx.repo); // taken after the held request has created its temporary file
                S06Scenes.Run r = hg(S06Scenes.HG, fx, fx.wrapper, clone, "push");
                System.out.println("[PushGate] 거절된 SSH push: " + r.code() + " " + r.out() + r.err());
                assertThat(r.code()).isNotZero();
                assertThat(r.out() + r.err()).contains("server busy");
                assertThat(S06Scenes.stateHash(fx.repo)).isEqualTo(before);
            } finally {
                holder.destroyForcibly();
                holder.waitFor(30, TimeUnit.SECONDS);
            }
            Thread.sleep(1000);
            clean(hg(S06Scenes.HG, fx, fx.wrapper, clone, "push"), "허가가 풀린 뒤의 push");
        }
    }

    /** pushkey and a batch containing a write take the same write permit, and putlfile takes the upload permit (S06 T-24c). */
    @Test
    void pushkeyBatchedWritesAndPutlfileAreRefusedWithBusy() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentWriteRequests(1).maxConcurrentUploadRequests(1)
                .requestGateWait(Duration.ofMillis(300)).build();
        try (MinaSshdFx fx = MinaSshdFx.linear(HgServerPolicy.defaults(), limits)) {
            String node = "1".repeat(40);
            // putlfile is only known in a largefiles repository
            java.nio.file.Files.writeString(fx.repo.resolve(".hg/requires"), "largefiles\n", java.nio.file.StandardOpenOption.APPEND);
            Process writeHolder = startSsh(fx, "unbundle\nheads 10\n666f726365");
            Process uploadHolder = startSsh(fx, "putlfile\nsha 40\n" + node);
            try {
                assertThat(writeHolder.getInputStream().readNBytes(2)).hasSize(2);
                Thread.sleep(1500);
                String before = S06Scenes.stateHash(fx.repo);
                String cmds = "pushkey namespace=bookmarks,key=b,old=,new=" + node;
                for (String request : List.of("pushkey\nnamespace 9\nbookmarkskey 1\nbold 0\nnew 40\n" + node,
                        "batch\n* 0\ncmds " + cmds.length() + "\n" + cmds, "putlfile\nsha 40\n" + node)) {
                    MinaSshdFx.Raw raw = fx.rawSsh(fx.wrapper, "writer", "hg -R repo serve --stdio",
                            request.getBytes(StandardCharsets.ISO_8859_1));
                    assertThat(raw.err()).as(request).contains("server busy");
                    assertThat(raw.out()).as(request).isEmpty();
                }
                assertThat(S06Scenes.stateHash(fx.repo)).isEqualTo(before);
            } finally {
                writeHolder.destroyForcibly();
                uploadHolder.destroyForcibly();
                writeHolder.waitFor(30, TimeUnit.SECONDS);
                uploadHolder.waitFor(30, TimeUnit.SECONDS);
            }
        }
    }

    private static String getbundleRequest(MinaSshdFx fx) throws Exception {
        String tip = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "log", "-r", "tip", "-T", "{node}"), 60).out();
        return "getbundle\n* 2\nheads 40\n" + tip + "common 40\n" + "0".repeat(40);
    }

    private static Process startSsh(MinaSshdFx fx, String request) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(fx.wrapper.toString(), "-p", String.valueOf(fx.port), "writer@127.0.0.1", "hg -R repo serve --stdio");
        pb.environment().put("HOME", fx.dir.toString());
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        p.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
        p.getOutputStream().flush();
        return p;
    }

    @Test
    void aClientKilledMidResponseEndsTheSessionFreesTheRequestAndLeavesTheRepositoryIntact() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentRequests(2).maxConcurrentAnonymousRequests(2).requestGateWait(Duration.ofMillis(300)).build();
        try (MinaSshdFx fx = MinaSshdFx.big(24, false, limits)) {
            String before = S06Scenes.stateHash(fx.repo);
            String getbundle = getbundleRequest(fx);
            for (int i = 0; i < 4; i++) {
                Process p = startSsh(fx, getbundle);
                assertThat(p.getInputStream().readNBytes(64 * 1024)).hasSize(64 * 1024);
                p.destroyForcibly();
                p.waitFor(30, TimeUnit.SECONDS);
            }
            assertThat(fx.adapter.finished.tryAcquire(4, 60, TimeUnit.SECONDS)).as("죽은 클라이언트의 접속 4 건이 모두 끝남").isTrue();
            System.out.println("[MinaSshd] 끊긴 접속의 종료 코드 " + fx.adapter.exitCodes + " 예외 " + fx.adapter.failures);
            assertThat(fx.adapter.failures).isEmpty();
            assertThat(S06Scenes.stateHash(fx.repo)).isEqualTo(before);
            Path clone = fx.dir.resolve("clone");
            clean(hg(S06Scenes.HG, fx, fx.wrapper, fx.dir, "clone", "-U", fx.url("writer", "repo"), clone.toString()), "끊긴 뒤의 정상 clone");
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", clone.toString(), "verify", "-q"), 300);
            assertThat(v.code()).as(v.out() + v.err()).isZero();
        }
    }

}
