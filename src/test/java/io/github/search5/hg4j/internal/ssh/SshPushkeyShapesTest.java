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

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * pushkey 의 이름과 값 모양(읽기 규칙 빈틈 R3b1-13, 14, 15; V09). 기대값은 실제 hg 7.2 와 Rust 7.2.4 의 {@code serve --stdio} 를 같은
 * 저장소(draft 둘, c1 과 c2)에 같은 입력으로 실행해 관찰한 것이다(2026-12-04). hg 와 다르게 정한 곳은 "엄격" 이라고 적었다.
 */
class SshPushkeyShapesTest {
    private static Path work;
    private static Path source;
    private static String c1;
    private static String c2;

    @BeforeAll
    static void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("v09p");
        TestHg.run(work, "init", "src");
        source = work.resolve("src");
        Files.writeString(source.resolve("a"), "a\n");
        TestHg.run(source, "add", "a");
        TestHg.run(source, "commit", "-m", "c1", "-d", "0 0");
        Files.writeString(source.resolve("a"), "a\nb\n");
        TestHg.run(source, "commit", "-m", "c2", "-d", "1 0");
        Files.writeString(source.resolve(".hg/hgrc"), "[web]\nallow-push = *\npush_ssl = false\n[phases]\npublish = False\n");
        String[] n = TestHg.run(source, "log", "-T", "{node}\\n").out().trim().split("\\s+");
        c2 = n[0];
        c1 = n[1];
    }

    @AfterAll
    static void tearDown() throws IOException {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(t);
                } else {
                    Files.copy(p, t);
                }
            }
        }
    }

    private static String frame(String cmd, String... kv) {
        StringBuilder s = new StringBuilder(cmd + "\n");
        for (int i = 0; i < kv.length; i += 2) {
            s.append(kv[i]).append(' ').append(kv[i + 1].getBytes(StandardCharsets.UTF_8).length).append('\n').append(kv[i + 1]);
        }
        return s.toString();
    }

    /** 새 저장소 사본에서 (선택) 먼저 bm 을 c1 에 두고 pushkey 를 보낸 뒤 listkeys 까지 읽는다: {답, listkeys 몸통}. */
    private static String[] push(String ns, String key, String old, String neu, boolean preset) throws Exception {
        Path repo = work.resolve("c" + System.nanoTime());
        copy(source, repo);
        try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
            HgSshServer s = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
            String in = (preset ? frame("pushkey", "namespace", "bookmarks", "key", "bm", "old", "", "new", c1) : "")
                    + frame("pushkey", "namespace", ns, "key", key, "old", old, "new", neu) + frame("listkeys", "namespace", ns);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            s.handle(new ByteArrayInputStream(in.getBytes(StandardCharsets.UTF_8)), out, new ByteArrayOutputStream(), false);
            String all = out.toString(StandardCharsets.ISO_8859_1); // 길이는 바이트 수라 바이트 그대로 나눈 뒤 풀어 쓴다
            java.util.List<String> frames = new java.util.ArrayList<>();
            int pos = 0;
            while (pos < all.length()) {
                int nl = all.indexOf('\n', pos);
                int len = Integer.parseInt(all.substring(pos, nl));
                frames.add(new String(all.substring(nl + 1, nl + 1 + len).getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
                pos = nl + 1 + len;
            }
            int first = preset ? 1 : 0;
            return new String[] {frames.get(first), frames.get(first + 1)};
        } finally {
            SafeFiles.deleteTree(repo);
        }
    }

    private static String listed(String body) {
        return body;
    }

    @Test
    void bookmarkNamesThatHgStoresAreStoredExceptTheOnesThatBreakListkeysLines() throws Exception {
        for (String name : new String[] {"a b", "\u00e9", "x\u007f", "\u00a0x", "x\u00a0", "x\u3000", "-x", "a/b", "a".repeat(300)}) {
            String[] r = push("bookmarks", name, "", c1, false);
            assertThat(r[0]).as(name).isEqualTo("1\n");
            assertThat(listed(r[1])).as(name).isEqualTo(name + "\t" + c1);
        }
        for (String name : new String[] {"a\tb", "\tx", "x\t", "a\u0000b", "x ", " x", "x\r", "x\n", "a\nb", "", "\n", " ", "a:b", "tip", "null", ".", "7", "5"}) {
            String[] r = push("bookmarks", name, "", c1, false);
            assertThat(r[0]).as("엄격(hg 는 일부를 받음): " + name.replace("\t", "\\t").replace("\n", "\\n")).isEqualTo("0\n");
            assertThat(listed(r[1])).as("저장되지 않음").isEmpty();
        }
    }

    @Test
    void bookmarkOldAndNewValuesFollowTheObservedAnswers() throws Exception {
        assertThat(push("bookmarks", "bm", c1, c2, true)[0]).isEqualTo("1\n");
        assertThat(listed(push("bookmarks", "bm", c1, c2, true)[1])).isEqualTo("bm\t" + c2);
        for (String old : new String[] {c1.toUpperCase(java.util.Locale.ROOT), c1.substring(0, 39), c1.substring(0, 12), c1 + " ", "", "zz"}) {
            String[] r = push("bookmarks", "bm", old, c2, true);
            assertThat(r[0]).as("old=" + old).isEqualTo("0\n");
            assertThat(listed(r[1])).as("옮겨지지 않음").isEqualTo("bm\t" + c1);
        }
        String[] upperNew = push("bookmarks", "bm", c1, c2.toUpperCase(java.util.Locale.ROOT), true);
        assertThat(upperNew[0]).as("대문자 new 는 값으로 받아 소문자로 저장").isEqualTo("1\n");
        assertThat(listed(upperNew[1])).isEqualTo("bm\t" + c2);
        assertThat(push("bookmarks", "bm", c1, c1, true)[0]).isEqualTo("1\n");
        String[] del = push("bookmarks", "bm", c1, "", true);
        assertThat(del[0]).isEqualTo("1\n");
        assertThat(listed(del[1])).isEmpty();
    }

    /** 실제 hg 의 phases pushkey 표(2026-12-04, draft 와 public 한 개정에서 old 와 new 를 바꿔 관찰): old 는 draft 에서 new=0 일 때만, 그것도 1 만 통한다. -1 은 draft 로 읽지 않는다(별칭은 제거했다). */
    @Test
    void phasePushkeyFollowsTheObservedTable() throws Exception {
        for (String old : new String[] {"-1", "-2", "-32", "0", "1", "2", "3", "32", "96"}) {
            // S10 B-24: 비게시 서버의 draft 를 public 으로 알리면(old=1, new=0) 서버도 public 이 된다(위의 draft 장면 포함)
            for (String neu : new String[] {"0", "1", "2", "-1"}) {
                boolean oldMatches = old.equals("1");
                String draftAnswer = (neu.equals("1") || neu.equals("0") && oldMatches) ? "1\n" : "0\n";
                String[] d = push("phases", c2, old, neu, false);
                assertThat(d[0]).as("draft old=" + old + " new=" + neu).isEqualTo(draftAnswer);
                assertThat(listed(d[1])).as("draft old=" + old + " new=" + neu + " 뒤").isEqualTo(neu.equals("0") && draftAnswer.equals("1\n") ? "" : c1 + "\t1"); // 루트 c1 만 draft 로 보인다
            }
        }
        for (String neu : new String[] {"0", "1", "2", "-1"}) {
            String[] p = pushPublic(neu);
            assertThat(p[0]).as("public new=" + neu).isEqualTo(neu.equals("0") ? "1\n" : "0\n");
            assertThat(listed(p[1])).isEmpty();
        }
        assertThat(push("phases", c2, "1", "01", false)[0]).as("앞 0 과 +1 은 십진 정수").isEqualTo("1\n");
        assertThat(push("phases", c2, "+1", "0", false)[0]).isEqualTo("1\n");
        // 앞뒤 공백과 long 을 넘는 수도 hg 처럼 받는다(187번, PushkeyHooksDifferentialTest)
    }

    /** AUD-C(2026-12-09, hg 7.2 관찰): 음수 new(-1 포함) 는 old 가 맞아도 {@code 0} 이고 아무것도 바뀌지 않는다. */
    @Test
    void otherNegativePhaseNumbersAreAnsweredZeroAndChangeNothing() throws Exception {
        for (String neu : new String[] {"-1", "-2", "-3", "-5", "-32"}) {
            String[] r = push("phases", c2, "1", neu, false);
            assertThat(r[0]).as("draft old=1 new=" + neu).isEqualTo("0\n");
            assertThat(listed(r[1])).as("new=" + neu).isEqualTo(c1 + "\t1");
        }
    }

    private static String[] pushPublic(String neu) throws Exception {
        Path repo = work.resolve("c" + System.nanoTime());
        copy(source, repo);
        try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
            HgSshServer s = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
            String in = frame("pushkey", "namespace", "phases", "key", c2, "old", "1", "new", "0")
                    + frame("pushkey", "namespace", "phases", "key", c2, "old", "1", "new", neu) + frame("listkeys", "namespace", "phases");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            s.handle(new ByteArrayInputStream(in.getBytes(StandardCharsets.UTF_8)), out, new ByteArrayOutputStream(), false);
            String all = out.toString(StandardCharsets.ISO_8859_1);
            java.util.List<String> frames = new java.util.ArrayList<>();
            int pos = 0;
            while (pos < all.length()) {
                int nl = all.indexOf('\n', pos);
                int len = Integer.parseInt(all.substring(pos, nl));
                frames.add(all.substring(nl + 1, nl + 1 + len));
                pos = nl + 1 + len;
            }
            return new String[] {frames.get(1), frames.get(2)};
        } finally {
            SafeFiles.deleteTree(repo);
        }
    }
}
