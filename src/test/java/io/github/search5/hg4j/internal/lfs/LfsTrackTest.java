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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S09 5절(L-18~L-23): 정답 {@code tracks} 35 구성(파일 309개와 오류 구성 5건, 사례 314)와 L-20 의 size() 범위, 언어의 연산과 거절. */
class LfsTrackTest {
    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static LfsTrack track(String expr) throws Exception {
        return LfsTrack.compile(null, expr, null);
    }

    private static boolean lfs(String expr, String path, long size) throws Exception {
        return track(expr).isLfs(b(path), size);
    }

    @Test
    @SuppressWarnings("unchecked")
    void vectorsAllConfigurations() throws Exception {
        List<String> fails = new ArrayList<>();
        int cases = 0;
        int configs = 0;
        for (Map<String, Object> t : S09Vectors.local("tracks")) {
            configs++;
            String hglfs = (String) t.get("hglfs");
            String track = (String) t.get("track");
            String threshold = (String) t.get("threshold");
            Map<String, Object> files = (Map<String, Object>) t.get("files");
            String id = "#" + configs + " hglfs=" + hglfs + " track=" + track + " threshold=" + threshold;
            if (Boolean.TRUE.equals(t.get("error"))) {
                cases++;
                try {
                    LfsTrack.compile(hglfs == null ? null : b(hglfs), track, threshold);
                    fails.add(id + " 오류여야 하는데 받아들임");
                } catch (RepoFormatException e) {
                    if (e.kind() != HgErrorKind.CONFIG) {
                        fails.add(id + " 종류 " + e.kind());
                    }
                }
                continue;
            }
            LfsTrack rule;
            try {
                rule = LfsTrack.compile(hglfs == null ? null : b(hglfs), track, threshold);
            } catch (RepoFormatException e) {
                fails.add(id + " 거절: " + e.getMessage());
                continue;
            }
            for (Map.Entry<String, Object> f : files.entrySet()) {
                cases++;
                List<Object> v = (List<Object>) f.getValue();
                long size = ((Number) v.get(0)).longValue();
                boolean want = Boolean.TRUE.equals(v.get(1));
                if (rule.isLfs(b(f.getKey()), size) != want) {
                    fails.add(id + " " + f.getKey() + " size=" + size + " 기대 " + want);
                }
            }
        }
        assertThat(configs).isEqualTo(35);
        assertThat(cases).isGreaterThan(300);
        assertThat(fails).as("추적 정답 실패 %d/%d", fails.size(), cases).isEmpty();
    }

    @Test
    void sizeUnitsFollowFilesetHelp() throws Exception {
        for (long n : new long[] {1023, 2048}) {
            assertThat(lfs("size(\"1KB\")", "f", n)).as("1KB %d", n).isFalse();
        }
        for (long n : new long[] {1024, 1500, 2047}) {
            assertThat(lfs("size(\"1KB\")", "f", n)).as("1KB %d", n).isTrue();
        }
        assertThat(lfs("size(\">= 1KB\")", "f", 1023)).isFalse();
        assertThat(lfs("size(\">= 1KB\")", "f", 1024)).isTrue();
        assertThat(lfs("size(\"1k - 2k\")", "f", 1023)).isFalse();
        assertThat(lfs("size(\"1k - 2k\")", "f", 1024)).isTrue();
        assertThat(lfs("size(\"1k - 2k\")", "f", 2048)).isTrue();
        assertThat(lfs("size(\"1k - 2k\")", "f", 2049)).isFalse();
        assertThat(lfs("size(\"10\")", "f", 9)).isFalse();
        assertThat(lfs("size(\"10\")", "f", 10)).isTrue();
        assertThat(lfs("size(\"10\")", "f", 11)).isFalse();
    }

    @Test
    void operatorsAndPrecedence() throws Exception {
        // not 이 가장 강하고 and, - 가 or, | , + 보다 강하다(S16 4.4)
        assertThat(lfs("**.py or **.bin and size(\">3\")", "x.py", 1)).isTrue();
        assertThat(lfs("**.py or **.bin and size(\">3\")", "e.bin", 3)).isFalse();
        assertThat(lfs("**.py or **.bin and size(\">3\")", "e.bin", 4)).isTrue();
        assertThat(lfs("not **.py and size(\">3\")", "a.txt", 4)).isTrue();
        assertThat(lfs("not **.py and size(\">3\")", "a.txt", 3)).isFalse();
        assertThat(lfs("!**.py & !**.bin", "a.txt", 1)).isTrue();
        assertThat(lfs("!**.py & !**.bin", "d/e.bin", 1)).isFalse();
        assertThat(lfs("**.py -**.bin", "x.py", 1)).isTrue();
        assertThat(lfs("**.py - **.py", "x.py", 1)).isFalse();
        assertThat(lfs("**.py+**.bin", "e.bin", 1)).isTrue();
        assertThat(lfs("**.py|**.bin", "e.bin", 1)).isTrue();
        assertThat(lfs("not not **.py", "x.py", 1)).isTrue();
        assertThat(lfs("!!**.py", "a.txt", 1)).isFalse();
        assertThat(lfs("( **.py )", "x.py", 1)).isTrue();
        assertThat(lfs("all( )", "x", 0)).isTrue();
        assertThat(lfs("none ( )", "x", 0)).isFalse();
        assertThat(lfs("  size ( \">1\" )  ", "x", 2)).isTrue();
    }

    @Test
    void patternKinds() throws Exception {
        // 모양은 ** 로 시작하는 접미 대조(대소문자 구별)와 path: 뿐이다
        assertThat(lfs("**", "any/thing", 0)).isTrue();
        assertThat(lfs("**.bin", "d/e.bin", 0)).isTrue();
        assertThat(lfs("**.BIN", "d/e.bin", 0)).isFalse();
        assertThat(lfs("**e.bin", "d/e.bin", 0)).isTrue();
        assertThat(lfs("\"**.bin\"", "d/e.bin", 0)).isTrue();
        assertThat(lfs("'**.bin'", "d/e.bin", 0)).isTrue();
        assertThat(lfs("path:d", "d/e.bin", 0)).isTrue();
        assertThat(lfs("path:d/e.bin", "d/e.bin", 0)).isTrue();
        assertThat(lfs("path:Make", "Makefile", 0)).isFalse();
        assertThat(lfs("path:d/e", "d/e.bin", 0)).isFalse();
        assertThat(lfs("path:d/", "d/e.bin", 0)).isFalse();
        assertThat(lfs("\"path:d\"", "d/e.bin", 0)).isTrue();
    }

    @Test
    void unsupportedLanguageIsConfigError() {
        for (String bad : new String[] {"*.py", "Makefile", "a.txt", ".hglfs", "glob:*.py", "rootglob:*.py", "re:x", "set:binary()",
                "binary()", "exec()", "grep(x)", "**.b*n", "**/e.bin", "**a.t?t", "**.p[y]", "all", "none", "ALL()", "None()",
                "size()", "size(\">\")", "size(<5)", "", "all() or", "**.py **.bin", "**.p y", "**.py,**.bin", "path:", "(**.py",
                "\"**.py", "bogus()"}) {
            assertThatThrownBy(() -> track(bad)).as(bad).isInstanceOfSatisfying(RepoFormatException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
        }
    }

    @Test
    void errorMessageNamesTheProblemNotTheServer() {
        assertThatThrownBy(() -> track("bogus()")).hasMessageContaining("bogus");
    }

    @Test
    void hglfsFirstMatchingPatternDecides() throws Exception {
        String text = "[track]\n**.txt = none()\n** = all()\n";
        LfsTrack r = LfsTrack.compile(b(text), "none()", null);
        assertThat(r.isLfs(b("a.txt"), 1)).isFalse();
        assertThat(r.isLfs(b("a.bin"), 1)).isTrue();
    }

    @Test
    void hglfsIgnoresTrackAndThresholdAndNoMatchMeansNo() throws Exception {
        LfsTrack r = LfsTrack.compile(b("[track]\n**.bin = all()\n"), "all()", "1");
        assertThat(r.isLfs(b("a.txt"), 100)).isFalse();
        assertThat(r.isLfs(b("a.bin"), 0)).isTrue();
    }

    @Test
    void hglfsItselfCanBeTracked() throws Exception {
        LfsTrack r = LfsTrack.compile(b("[track]\n** = all()\n"), null, null);
        assertThat(r.isLfs(b(".hglfs"), 18)).isTrue();
    }

    @Test
    void hglfsCommentsBlankLinesAndContinuation() throws Exception {
        String text = "# comment\n\n; another\n[track]\n**.bin = all()\n**.txt =\n  size(\">3\")\n";
        LfsTrack r = LfsTrack.compile(b(text), null, null);
        assertThat(r.isLfs(b("a.bin"), 0)).isTrue();
        assertThat(r.isLfs(b("a.txt"), 4)).isTrue();
        assertThat(r.isLfs(b("a.txt"), 3)).isFalse();
    }

    @Test
    void hglfsBadSyntaxIsConfigError() {
        for (String bad : new String[] {"garbage\n", "[track\n**=all()\n", "[track]\n  **=all()\n", "[track]\n**.py\n", "[track]\n%include other\n"}) {
            assertThatThrownBy(() -> LfsTrack.compile(b(bad), null, null)).as(bad)
                    .isInstanceOfSatisfying(RepoFormatException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
        }
    }

    @Test
    void hglfsItemBeforeAnySectionIsIgnored() throws Exception {
        // 실제 hg 7.2 와 Rust 7.2.4 관찰: 구역 앞의 항목은 문법만 맞으면 받고 무시한다(커밋은 성공, LFS 아님)
        LfsTrack r = LfsTrack.compile(b("**.py = all()\n[track]\n"), null, null);
        assertThat(r.isLfs(b("a.py"), 1)).isFalse();
    }

    @Test
    void hglfsRepeatedItemMovesToItsLastPosition() throws Exception {
        // 관찰: 같은 항목을 다시 쓰면 마지막으로 쓴 자리로 옮겨 가 위에서부터의 순서가 바뀐다
        LfsTrack r = LfsTrack.compile(b("[track]\n** = all()\n**.py = none()\n** = all()\n"), null, null);
        assertThat(r.isLfs(b("a.py"), 1)).isFalse();
        assertThat(r.isLfs(b("a.bin"), 1)).isTrue();
    }

    @Test
    void hglfsLoneCarriageReturnEndsALine() throws Exception {
        LfsTrack r = LfsTrack.compile(b("[track]\r**.py = all()\r"), null, null);
        assertThat(r.isLfs(b("a.py"), 1)).isTrue();
    }

    @Test
    void thresholdIsStrictlyGreaterThanAndAcceptsUnits() throws Exception {
        LfsTrack r = LfsTrack.compile(null, null, "1KB");
        assertThat(r.isLfs(b("f"), 1024)).isFalse();
        assertThat(r.isLfs(b("f"), 1025)).isTrue();
        assertThat(LfsTrack.compile(null, "**.bin", "10").isLfs(b("e.bin"), 1)).isTrue();
        assertThatThrownBy(() -> LfsTrack.compile(null, null, "lots")).isInstanceOf(RepoFormatException.class);
    }

    @Test
    void defaultIsNone() throws Exception {
        assertThat(LfsTrack.compile(null, null, null).isLfs(b("f"), Long.MAX_VALUE)).isFalse();
    }
}
