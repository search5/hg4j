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
 * 원격이 틀린 모양으로 답할 때 pull 의 반응(읽기 규칙 보강 R3-23): 실제 hg 7.2 에 같은 변조를 주어 본 반응과 견준다.
 * 실제 서버({@code hg serve}) 앞의 프록시가 discovery 의 {@code batch} 답(heads 와 known)을 바꾼다. 실제 hg 의 반응: heads 가
 * 40자 16진이 아니면 {@code abort: unexpected response}, 결과 수가 모자라면 {@code abort: unfulfilled batch command response},
 * 빈 heads 는 변경 없음, 대문자 16진과 중복 heads 도 받는다. known 의 길이가 틀리거나 0, 1 이 아닌 글자가 있으면 이 라이브러리의 pull 은
 * 거절한다(실제 hg 는 모르는 것으로 보고 더 받는다). 중단하는 경우 저장소는 그대로이고 오류는 라이브러리의 오류 계층이다(NPE 따위가 새지 않는다).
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

    /** {@code partial} 이면 앞 두 개정이 이미 있는 저장소에, 아니면 빈 저장소에 pull 한다. */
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

    /** 실제 hg 가 abort 하는 모양: 라이브러리의 오류로 끝나고 저장소는 그대로다. */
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
     * 원격 bookmark 답의 모양(R3b2-12): 실제 hg 7.2 는 이름과 값이 어떻게 생겼든(대문자 16진, 39자, 41자, 모르는 node, 이름이 tip, null, 점,
     * 숫자, 콜론 포함, 같은 이름 둘, 빈 이름, 값 없음) pull 을 끝까지 하고 로컬 bookmark 를 만들지 않으며 저장소는 온전하다.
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
     * S08 R-58a: 값이 40자 16진수 node 가 아닌 원격 bookmark(39자, 41자, 16진이 아닌 40자)는 그 bookmark 만 건너뛰고 결과의
     * {@code skippedBookmarks} 에 {@code INVALID_NODE} 로 알린다(pull 은 끝까지 하고 로컬 bookmark 는 없다). 이름이 틀린 것은 {@code INVALID_NAME}.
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
                    TamperProxy proxy = new TamperProxy(serve.port, Set.of("bundle2"), Map.of("listkeys:bookmarks", c[1].getBytes(StandardCharsets.ISO_8859_1)), "", 0); // bundle2 를 빼야 원격 bookmark 를 listkeys 명령으로 읽는다
                    Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                r = h.pull().setSource("http://127.0.0.1:" + proxy.port + "/").call();
            }
            assertThat(r.skippedBookmarks()).as(c[0]).hasSize(1);
            assertThat(r.skippedBookmarks().get(0).name()).as(c[0]).isEqualTo(c[2]);
            assertThat(r.skippedBookmarks().get(0).reason().name()).as(c[0]).isEqualTo(c[3]);
            assertThat(TestHg.run(work, "-R", dst.toString(), "bookmarks").out()).as(c[0]).contains("no bookmarks set");
        }
    }

    /** S08 R-58b: UTF-8 이 아닌 원격 bookmark 이름은 바이트마다 풀어 UTF-8 로 저장한다(latin-1 두 이름과 서로게이트). hg 와 같은 파일이 된다. */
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
