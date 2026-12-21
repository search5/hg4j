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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 읽기 규칙 후보 R3b2-50(S16 E-8): 문자열로 받은 경로 입력(읽기 질의 {@code cat}). 규칙: UTF-8 바이트가 manifest 에 있으면
 * 그것, 없고 모든 글자가 U+00FF 이하이면 ISO-8859-1 바이트, 둘 다 없으면 없는 경로({@code UNKNOWN}); NFC 와 NFD 는 다른 글;
 * 짝 없는 surrogate, NUL, 개행, 빈 값, 아주 긴 문자열은 모두 오류가 아니라 없는 경로와 같은 {@code UNKNOWN}(NPE 나 IllegalArgument 가
 * 새지 않는다). 실제 hg 7.2 는 같은 이름을 바이트 인자로 준 {@code hg cat} 로 견준다: UTF-8 바이트가 있으면 그것을 읽고, NFC 와 NFD 를
 * 서로 다른 이름으로 보며, 개행이나 빈 값이나 아주 긴 이름은 없는 파일로 실패한다(관찰). hg 의 명령줄은 NUL 과 짝 없는 surrogate 를 인자로
 * 줄 수 없어 두 입력은 견주지 못하고 위 규칙의 기대로만 본다.
 */
class ReadPathStringShapesHgTest {
    private static Path work;
    private static Path repo;

    private static String bash(Path cwd, String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; " + script).directory(cwd.toFile()).redirectErrorStream(true).start();
        byte[] o = p.getInputStream().readAllBytes();
        p.waitFor(60, TimeUnit.SECONDS);
        return new String(o, StandardCharsets.ISO_8859_1) + "\nRC=" + p.exitValue();
    }

    @BeforeAll
    static void build() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("pathstr-");
        repo = work.resolve("r");
        String env = "export HGRCPATH=/dev/null HGUSER=t LC_ALL=C; ";
        assertThat(bash(work, env + "hg init r")).contains("RC=0");
        // 이름은 바이트로 만든다: NFC 이름, 한쪽에만 있는 UTF-8 이름과 Latin-1 이름, 둘 다 있는 이름
        assertThat(bash(repo, env + "printf 1 > plain; printf 2 > $'caf\\xc3\\xa9'; printf 3 > $'r\\xe9sum\\xe9'; "
                + "printf 4 > $'\\xc3\\xa9x'; printf 5 > $'\\xe9x'; hg add -q . && hg commit -q -m c")).contains("RC=0");
    }

    @AfterAll
    static void clean() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    /** ours: 내용 또는 UNKNOWN 이나 다른 오류 이름. */
    private static String ours(String path) throws Exception {
        try (Hg h = Hg.open(repo)) {
            return new String(h.cat().setRevision(new io.github.search5.hg4j.RevisionSelector.Any("tip")).setPath(path).call(), StandardCharsets.ISO_8859_1);
        } catch (HgLookupException e) {
            return e.kind() == HgErrorKind.UNKNOWN ? "UNKNOWN" : "LOOKUP:" + e.kind();
        } catch (Throwable t) {
            return "OTHER:" + t.getClass().getSimpleName();
        }
    }

    private static String hg(String argBash) throws Exception {
        String out = bash(repo, "export HGRCPATH=/dev/null HGUSER=t LC_ALL=C; hg cat -r tip " + argBash);
        return out.contains("RC=0") ? out.substring(0, out.lastIndexOf("\nRC=")) : "FAIL";
    }

    @Test
    void stringPathsFollowTheByteRulesAndNeverLeakOtherErrors() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Map<String, String[]> c = new LinkedHashMap<>(); // 이름 -> {Java 문자열, hg 인자(bash), 기대}
        c.put("plain", new String[] {"plain", "plain", "1"});
        c.put("utf8-name", new String[] {"café", "$'caf\\xc3\\xa9'", "2"});
        c.put("latin1-fallback", new String[] {"résumé", "$'r\\xe9sum\\xe9'", "3"});
        c.put("both-utf8-wins", new String[] {"éx", "$'\\xc3\\xa9x'", "4"});
        c.put("nfd-differs-from-nfc", new String[] {"café", "$'cafe\\xcc\\x81'", "UNKNOWN"});
        c.put("newline", new String[] {"pla\nin", "$'pla\\nin'", "UNKNOWN"});
        c.put("empty", new String[] {"", "''", "UNKNOWN"});
        c.put("very-long", new String[] {"x".repeat(100_000), "\"$(head -c 100000 /dev/zero | tr '\\0' x)\"", "UNKNOWN"});
        c.put("non-latin-no-fallback", new String[] {"caf€", "$'caf\\xe2\\x82\\xac'", "UNKNOWN"});
        StringBuilder diffs = new StringBuilder();
        for (Map.Entry<String, String[]> e : c.entrySet()) {
            String o = ours(e.getValue()[0]);
            String h = hg(e.getValue()[1]);
            String expect = e.getValue()[2];
            if (!o.equals(expect)) {
                diffs.append(e.getKey()).append(" ours=").append(o).append(" expected=").append(expect).append('\n');
            }
            if (e.getKey().equals("empty")) {
                // 의도한 차이(S16 P-5): hg 의 명령줄은 빈 인자를 저장소 뿌리 폴더로 보고 모든 파일을 내지만, 이 API 의 setPath 는 파일 하나의
                // 저장소 경로라 빈 경로는 없는 경로(UNKNOWN)다
                assertThat(h).as("hg 는 빈 인자를 뿌리 폴더로 읽는다").isNotEqualTo("FAIL");
                continue;
            }
            boolean hgFound = !h.equals("FAIL");
            // hg 가 읽는 이름(바이트 인자)은 우리 기대와 같은 내용이어야 한다. 단 Latin-1 대체는 hg 가 문자열 규칙이 없어 바이트로 준 인자만 비교한다.
            if (hgFound != !expect.equals("UNKNOWN") || hgFound && !h.equals(expect)) {
                diffs.append(e.getKey()).append(" hg=").append(h).append(" expected=").append(expect).append('\n');
            }
        }
        // hg 의 명령줄로 줄 수 없는 입력: 오류 종류만 본다
        for (String bad : new String[] {"\uD800", "ab\uDC00", "pla\0in", "\0", "\uD83D", "plain\uD800"}) {
            assertThat(ours(bad)).as("입력 길이 " + bad.length() + " 첫 글자 " + (int) bad.charAt(0)).isEqualTo("UNKNOWN");
        }
        assertThat(Files.exists(repo.resolve(".hg"))).isTrue();
        assertThat(diffs.toString()).isEmpty();
    }
}
