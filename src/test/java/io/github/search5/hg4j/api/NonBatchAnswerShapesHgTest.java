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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 읽기 규칙 후보 R3-23 의 남은 부분: batch 가 아닌 명령별 답({@code heads}, {@code known}). 실제 hg 클라이언트는 batch 광고를
 * 서버가 빼도 batch 로만 보내(두 판 관찰) 명령별 답을 관찰할 수 없다. 그래서 비교는 간접이다: 실제 hg 가 batch 안의 답으로 받은 같은 글
 * (S08ResponseShapesTest 의 관찰: 40자 16진이 아니면 오류, 빈 heads 는 변경 없음, known 은 너그럽게, 대문자와 중복은 받음, 모르는 head 는 오류)에
 * 대한 결과(성패, 받은 개정, verify)를, batch 광고가 없는 서버에서 명령별로 같은 글을 받는 이 라이브러리의 결과와 견준다. 같은 글이
 * 답으로 읽혀야 하므로 두 경로의 해석이 같아야 한다. {@code known} 의 답은 batch 안에서는 {@code ;} 뒤에 오고 단독 명령에서는 몸통 전체다.
 */
class NonBatchAnswerShapesHgTest {
    private static Path work;
    private static Path src;
    private static String tip;

    @BeforeAll
    static void build() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("nonbatch-");
        src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
        for (int i = 1; i <= 4; i++) {
            Files.writeString(src.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(src, "add", "f" + i).rc()).isZero();
            assertThat(TestHg.run(src, "commit", "-m", "c" + i).rc()).isZero();
        }
        tip = TestHg.run(src, "log", "-r", "tip", "-T", "{node}").out().trim();
    }

    @AfterAll
    static void clean() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private record Obs(boolean ok, String revs, int verifyRc) {}

    private static Path partialClone(String name) throws Exception {
        Path dst = work.resolve("dst-" + name);
        assertThat(TestHg.run(work, "clone", "-q", "-r", "1", src.toString(), dst.toString()).rc()).isZero();
        return dst;
    }

    private static Obs observe(Path dst, boolean ok) throws Exception {
        String revs = TestHg.run(dst, "log", "-T", "{rev} ").out().trim();
        return new Obs(ok, revs, TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc());
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static Obs hgClient(String name, int port) throws Exception {
        Path dst = partialClone("h-" + name);
        int rc = TestHg.run(work, "-R", dst.toString(), "pull", "-q", "http://127.0.0.1:" + port + "/").rc();
        return observe(dst, rc == 0);
    }

    private static Obs ours(String name, int port) throws Exception {
        Path dst = partialClone("o-" + name);
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        boolean ok = true;
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            h.pull().setSource("http://127.0.0.1:" + port + "/").call();
        } catch (Throwable t) {
            ok = false;
            System.err.println(name + " ours-error " + t);
        }
        return observe(dst, ok);
    }

    /** {heads 답, known 답}. known 답이 null 이면 서버의 진짜 답. */
    private static Map<String, String[]> cases() {
        Map<String, String[]> m = new LinkedHashMap<>();
        m.put("heads-garbage", new String[] {"zzzz\n", "1"});
        m.put("heads-39", new String[] {tip.substring(0, 39) + "\n", "1"});
        m.put("heads-41", new String[] {tip + "0\n", "1"});
        m.put("heads-empty", new String[] {"\n", "1"});
        m.put("heads-empty-nonl", new String[] {"", "1"});
        m.put("heads-dup", new String[] {tip + " " + tip + "\n", "1"});
        m.put("heads-upper", new String[] {tip.toUpperCase(java.util.Locale.ROOT) + "\n", "1"});
        m.put("heads-unknown", new String[] {"e".repeat(40) + "\n", "1"});
        m.put("heads-no-newline", new String[] {tip, "1"});
        m.put("heads-trailing-space", new String[] {tip + " \n", "1"});
        m.put("heads-leading-space", new String[] {" " + tip + "\n", "1"});
        m.put("heads-two-spaces", new String[] {tip + "  " + tip + "\n", "1"});
        m.put("heads-null", new String[] {"0".repeat(40) + "\n", "1"});
        m.put("heads-crlf", new String[] {tip + "\r\n", "1"});
        m.put("heads-tab", new String[] {tip + "\t" + tip + "\n", "1"});
        m.put("known-empty", new String[] {tip + "\n", ""});
        m.put("known-zero", new String[] {tip + "\n", "0"});
        m.put("known-two", new String[] {tip + "\n", "2"});
        m.put("known-long", new String[] {tip + "\n", "11"});
        m.put("known-letter", new String[] {tip + "\n", "x"});
        m.put("known-extra-letter", new String[] {tip + "\n", "1x"});
        m.put("known-leading-space", new String[] {tip + "\n", " 1"});
        m.put("known-nine", new String[] {tip + "\n", "9"});
        m.put("known-seven-zeros", new String[] {tip + "\n", "0000000"});
        m.put("known-trailing-space", new String[] {tip + "\n", "1 "});
        m.put("known-newline", new String[] {tip + "\n", "1\n"});
        return m;
    }

    @Test
    void perCommandAnswersAreReadLikeTheSameTextInsideABatch() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        StringBuilder diffs = new StringBuilder();
        for (Map.Entry<String, String[]> e : cases().entrySet()) {
            String heads = e.getValue()[0];
            String known = e.getValue()[1];
            Obs h;
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
                    TamperProxy proxy = new TamperProxy(serve.port, Set.of(), Map.of("batch", b(heads + ";" + known)), "", 0).once("batch")) {
                h = hgClient(e.getKey(), proxy.port);
            }
            Obs o;
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
                    TamperProxy proxy = new TamperProxy(serve.port, Set.of("batch"), Map.of("heads", b(heads), "known", b(known)), "", 0).once("heads").once("known")) {
                o = ours(e.getKey(), proxy.port);
                System.err.println(e.getKey() + " cmds=" + proxy.cmds);
            }
            System.err.println(e.getKey() + " hg=" + h + " ours=" + o);
            // R-40c(2026-12-08): known 답은 질의 수만큼의 0, 1 만(hg 는 파이썬 파싱으로 더 받는다)
            if (java.util.Set.of("known-empty", "known-two", "known-long", "known-nine", "known-seven-zeros").contains(e.getKey())) {
                assertThat(o.toString()).as(e.getKey()).contains("ok=false");
            } else if (!h.equals(o)) {
                diffs.append(e.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
            }
        }
        assertThat(diffs.toString()).isEmpty();
    }
}
