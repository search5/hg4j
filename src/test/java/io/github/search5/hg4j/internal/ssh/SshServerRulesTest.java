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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.http.ServerFixture;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Implementation tests for S06 SSH: T-2, T-3, T-7, T-49, T-50, T-54d, T-57, T-60, T-62, T-63, T-64, T-65, T-66. */
class SshServerRulesTest {
    private static final String NODE = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
    private static final String HEADS = "82\n" + NODE + " b6ff8ee0391d469b7f2d52e5314f6f413b0c6ab8\n";
    private static final String PUSHKEY = "pushkey\nnamespace 9\nbookmarkskey 1\nkold 0\nnew 40\n" + NODE;

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String run(HgSshServer s, String in, boolean ro) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        s.handle(new ByteArrayInputStream(b(in)), out, null, ro);
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    // ---- T-3, T-50 ----

    @Test
    void streamsAreNeverClosedAndAreFlushedBeforeReturning() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            boolean[] closed = new boolean[3];
            int[] flushes = new int[2];
            InputStream in = new ByteArrayInputStream(b("heads\n")) {
                @Override
                public void close() {
                    closed[0] = true;
                }
            };
            OutputStream out = new ByteArrayOutputStream() {
                @Override
                public void close() {
                    closed[1] = true;
                }

                @Override
                public void flush() {
                    flushes[0]++;
                }
            };
            OutputStream err = new ByteArrayOutputStream() {
                @Override
                public void close() {
                    closed[2] = true;
                }

                @Override
                public void flush() {
                    flushes[1]++;
                }
            };
            HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build().handle(in, out, err, false);
            assertThat(closed).containsExactly(false, false, false);
            assertThat(flushes[0]).isGreaterThanOrEqualTo(1);
            assertThat(flushes[1]).isGreaterThanOrEqualTo(1);
            assertThat(out.toString()).isEqualTo(HEADS);
        }
    }

    @Test
    void errorChannelTextComesBeforeTheStdoutAnswerOfTheSameCommand() throws Exception {
        try (ServerFixture fx = ServerFixture.of("X-large", ServerFixture.BASE_RC)) {
            List<String> order = new ArrayList<>();
            OutputStream out = new OutputStream() {
                @Override
                public void write(int x) {
                    order.add("out");
                }

                @Override
                public void write(byte[] x, int off, int len) {
                    order.add("out");
                }
            };
            OutputStream err = new OutputStream() {
                @Override
                public void write(int x) {
                    order.add("err");
                }

                @Override
                public void write(byte[] x, int off, int len) {
                    order.add("err");
                }
            };
            HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build().handle(new ByteArrayInputStream(b("heads\n")), out, err, false);
            assertThat(order).isNotEmpty();
            assertThat(order.indexOf("err")).isLessThan(order.indexOf("out"));
        }
    }

    // ---- T-49 ----

    @Test
    void argumentLimitsComeFromTheEnvironment() throws Exception {
        HgEnvironment env = HgEnvironment.builder().limits(HgLimits.builder().requestArgumentMaxBytes(100).sshArgumentCountMax(2).build()).build();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC, env)) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            assertThat(run(s, "lookup\nkey 3\ntipheads\n", false)).startsWith("43\n1 ");
            assertThat(run(s, "lookup\nkey 101\n" + "a".repeat(101) + "heads\n", false)).isEmpty();
            assertThat(run(s, "lookup\nkey 100\n" + "a".repeat(100) + "heads\n", false)).startsWith("1").contains("unknown revision");
            assertThat(run(s, "getbundle\n* 3\na 1\nxb 1\nxc 1\nxheads\n", false)).isEmpty();
            assertThat(run(s, "getbundle\n* 0\n", false)).as("개수 0 은 한도 안: 머리 없는 changegroup 으로 답한다").isNotEmpty();
            assertThat(run(s, "lookup\nkey 99999999999999999999999999999\nx", false)).isEmpty();
            assertThat(run(s, "lookup\nkey 18446744073709551617\nx", false)).isEmpty();
        }
    }

    // ---- T-54d ----

    @Test
    void afterAConfirmedWriteALaterStreamErrorDoesNotEscape() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            class Dying extends OutputStream {
                int allowed;

                Dying(int allowed) {
                    this.allowed = allowed;
                }

                @Override
                public void write(int x) throws IOException {
                    if (allowed-- <= 0) {
                        throw new IOException("connection reset");
                    }
                }
            }
            s.handle(new ByteArrayInputStream(b(PUSHKEY + "heads\n")), new Dying(2), null, false);
            assertThat(run(s, "listkeys\nnamespace 9\nbookmarks", false)).contains("k\t" + NODE);
            assertThatThrownBy(() -> s.handle(new ByteArrayInputStream(b("heads\n")), new Dying(0), null, false)).isInstanceOf(IOException.class);
        }
    }

    // ---- T-60 ----

    @Test
    void readOnlySessionsRunNoHooksAndChangeNothing() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            AtomicInteger hooks = new AtomicInteger();
            HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().onPrePushkey(c -> {
                hooks.incrementAndGet();
                return true;
            }).onPreTransaction(c -> {
                hooks.incrementAndGet();
                return true;
            }).onPreChangegroup(c -> {
                hooks.incrementAndGet();
                return true;
            }).build()).build();
            HgSshServer s = HgSshServer.builder(fx.hg, policy).build();
            String batch = "batch\n* 0\ncmds 93\nheads ;pushkey namespace=bookmarks,key=main,old=,new=" + NODE;
            String out = run(s, PUSHKEY + "unbundle\nheads 10\n666f726365" + batch + "listkeys\nnamespace 9\nbookmarks", true);
            assertThat(out).startsWith("2\n0\n23\nrepository is read-only").contains(";0\n46\nmark1\t");
            assertThat(hooks.get()).isZero();
            assertThat(run(s, "listkeys\nnamespace 9\nbookmarks", false)).doesNotContain("k\t").doesNotContain("main\t");
        }
    }

    // ---- T-64, T-65, T-66 ----

    @Test
    void hookUrlUsesTheRemoteAddressAndOutputGoesOnlyToTheErrorChannel() throws Exception {
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\nprepushkey = echo OUT1; echo ERR1 >&2\n")) {
            AtomicReference<String> url = new AtomicReference<>();
            HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().onPrePushkey(c -> {
                url.set(c.env().get("HG_URL"));
                return true;
            }).build()).build();
            HgSshServer s = HgSshServer.builder(fx.hg, policy).remoteAddress("1.2.3.4 5 6").build();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            s.handle(new ByteArrayInputStream(b(PUSHKEY)), out, err, false);
            assertThat(url.get()).isEqualTo("remote:ssh:1.2.3.4");
            assertThat(out.toString(StandardCharsets.ISO_8859_1)).isEqualTo("2\n1\n");
            assertThat(err.toString(StandardCharsets.UTF_8)).contains("OUT1").contains("ERR1");
            ByteArrayOutputStream out2 = new ByteArrayOutputStream();
            s.handle(new ByteArrayInputStream(b(PUSHKEY.replace("key 1\nk", "key 1\nm"))), out2, null, false);
            assertThat(out2.toString(StandardCharsets.ISO_8859_1)).as("오류 채널이 없으면 표준 출력에 틀 밖 바이트가 없다").isEqualTo("2\n1\n");
        }
    }

    @Test
    void failureTextsNeverCarryServerPathsOrExceptionNames() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            for (String in : List.of("lookup\nkey x\ntip", "getbundle\n* 1\ncommon 2\nzzheads\n", "batch\n* 0\ncmds 6\nbogus heads\n",
                    "unbundle\nheads 10\n666f726365x\n", "known\nnodes 0\n")) {
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                s.handle(new ByteArrayInputStream(b(in)), new ByteArrayOutputStream(), err, false);
                String t = err.toString(StandardCharsets.UTF_8);
                assertThat(t).as(in).startsWith("abort: ").doesNotContain(fx.work.toString()).doesNotContain("Exception").doesNotContain("\tat ");
            }
        }
    }

    // ---- T-55: a preoutgoing rejection depends on whether the transfer request is bundle2 ----

    @Test
    void preoutgoingRejectionAnswersABundle2AbortWhenTheRequestAcceptsBundle2() throws Exception {
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\npreoutgoing = echo HOOKOUT; exit 1\n")) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            // The session continues after the rejection: the next command on the same connection, heads, is answered.
            s.handle(new ByteArrayInputStream(b("getbundle\n* 2\nbundlecaps 36\nHG20,bundle2=HG20%0Achangegroup%3D02heads 40\n" + NODE + "heads\n")), out, err, false);
            String o = out.toString(StandardCharsets.ISO_8859_1);
            assertThat(o).startsWith("HG20").contains("ERROR:ABORT").contains("preoutgoing hook exited with status 1");
            assertThat(o).as("압축 없음, 틀 없음, 훅 출력은 표준 출력에 없다").doesNotContain("HOOKOUT").doesNotContain("BZ").endsWith(HEADS);
            assertThat(err.toString(StandardCharsets.UTF_8)).contains("HOOKOUT").doesNotContain("abort:");
            ByteArrayOutputStream out2 = new ByteArrayOutputStream();
            s.handle(new ByteArrayInputStream(b("getbundle\n* 2\nbundlecaps 36\nHG20,bundle2=HG20%0Achangegroup%3D02heads 40\n" + NODE)), out2, null, false);
            assertThat(out2.toString(StandardCharsets.ISO_8859_1)).as("오류 채널이 없으면 훅 출력은 어디에도 가지 않는다")
                    .startsWith("HG20").doesNotContain("HOOKOUT");
        }
    }

    @Test
    void preoutgoingRejectionWithoutBundle2WritesNothingToStdoutAndEndsTheSession() throws Exception {
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\npreoutgoing = echo HOOKOUT; exit 1\n")) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            s.handle(new ByteArrayInputStream(b("getbundle\n* 0\nheads\n")), out, err, false);
            assertThat(out.toString(StandardCharsets.ISO_8859_1)).as("표준 출력은 비고 세션이 끝나 뒤 명령에 답하지 않는다").isEmpty();
            assertThat(err.toString(StandardCharsets.UTF_8)).contains("HOOKOUT").endsWith("abort: preoutgoing hook exited with status 1\n");
        }
    }

    // ---- T-57 ----

    @Test
    void aChunkLengthLineOverOneKiBEndsTheSessionWithoutApplyingAnything() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            String out = run(s, "unbundle\nheads 10\n666f726365" + "9".repeat(5000) + "\nheads\n", false);
            assertThat(out).isEqualTo("0\n");
            assertThat(run(s, "unbundle\nheads 10\n666f726365" + "3\nabc" + "0\nheads\n", false)).startsWith("0\n0\n1\n0").endsWith(HEADS);
        }
    }

    // ---- the length constants for the command line (64 bytes) and the argument line (1 KiB) refuse safely (no
    // original observation: for abnormal input that touches server security, refusal is the default) ----

    @Test
    void anOverlongCommandLineIsAnUnknownCommandAndAnOverlongArgumentLineEndsTheSession() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            // A name under 64 bytes is answered normally.
            assertThat(run(s, "heads\n", false)).isEqualTo(HEADS);
            // A command line over 64 bytes is treated as an unknown command (the repository is unchanged and no
            // exception is thrown).
            String tooLong = run(s, "heads".repeat(20) + "\nheads\n", false);
            assertThat(tooLong).as("모르는 명령은 0 줄로 답하고 같은 세션의 다음 명령은 그대로 처리").isEqualTo("0\n" + HEADS);
            // An argument line over 1 KiB ends the session and applies nothing.
            String longArg = run(s, "lookup\nkey " + "9".repeat(2000) + "\n" + "x".repeat(10) + "\nheads\n", false);
            assertThat(longArg).as("길이 줄이 1 KiB 를 넘으면 그 세션은 거기서 끝").isEmpty();
            assertThat(run(s, "heads\n", false)).as("뒤이은 세션은 영향 없음").isEqualTo(HEADS);
        }
    }

    // ---- T-59 ----

    @Test
    void anEmptyChangegroupAnswersOneAndANonBundleBodyAnswersZeroOnSsh() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            String empty = "HG10UN" + "\0".repeat(12);
            String body = "unbundle\nheads 10\n666f726365" + empty.length() + "\n" + empty + "0\nheads\n";
            assertThat(run(s, body, false)).as("변화 없는 빈 changegroup 도 결과 수 1").startsWith("0\n0\n1\n1").endsWith(HEADS);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            s.handle(new ByteArrayInputStream(b("unbundle\nheads 10\n666f726365" + "7\ngarbage" + "0\nheads\n")), out, err, false);
            assertThat(out.toString(StandardCharsets.ISO_8859_1)).startsWith("0\n0\n1\n0").endsWith(HEADS);
            assertThat(err.toString(StandardCharsets.UTF_8)).startsWith("abort: ").contains("not a Mercurial bundle");
        }
    }

    // ---- T-62, T-63 ----

    @Test
    void rejectMessageNormalisation() throws Exception {
        String between = "between\npairs 81\n" + "0".repeat(40) + "-" + "0".repeat(40) + "heads\n";
        for (String[] c : new String[][] {{"line one\r\nline two", "line one  line two"}, {"", "connection rejected"}, {"12345", "abort: 12345"},
                {"-7", "abort: -7"}, {"1_000", "abort: 1_000"}, {"12a", "12a"}, {"권한 없음", "권한 없음"}, {" 5", "abort:  5"}, {"+5", "abort: +5"}, {"\uff11\uff12", "abort: \uff11\uff12"}, {"1 2", "1 2"}, {"5\n", "abort: 5 "}}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            HgSshServer.reject(new ByteArrayInputStream(b(between)), out, null, c[0]);
            assertThat(out.toString(StandardCharsets.UTF_8)).as(c[0]).isEqualTo("1\n\n" + c[1] + "\n");
        }
    }

    @Test
    void rejectStopsAtOnceOnInputBeyondTheLimitsAndDoesNotTouchARepository() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HgSshServer.reject(new ByteArrayInputStream(b("between\npairs 99999999999999\nxxxxxxxx")), out, null, "no");
        assertThat(out.toString(StandardCharsets.UTF_8)).isEmpty();
        out.reset();
        HgSshServer.reject(new ByteArrayInputStream(b("x".repeat(100000) + "\nheads\n")), out, null, "denied");
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("denied\n");
        out.reset();
        HgSshServer.reject(new ByteArrayInputStream(b("")), out, null, "denied");
        assertThat(out.size()).isZero();
    }

    // ---- T-2 ----

    @Test
    void oneServerObjectServesManySessionsConcurrently() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<String>> fs = new ArrayList<>();
                for (int i = 0; i < 80; i++) {
                    fs.add(pool.submit(() -> run(s, "heads\nbranchmap\nlookup\nkey 3\ntip", false)));
                }
                for (Future<String> f : fs) {
                    String out = f.get(120, TimeUnit.SECONDS);
                    assertThat(out).startsWith(HEADS).contains("default");
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
