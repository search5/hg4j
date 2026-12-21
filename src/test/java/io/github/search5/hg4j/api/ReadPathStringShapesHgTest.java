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
 * Read-rule candidate R3b2-50 (S16 E-8): path input given as a string (read query {@code cat}). The rule: if the UTF-8 bytes exist in the manifest, use them;
 * otherwise, if every character is U+00FF or below, use the ISO-8859-1 bytes; if neither exists, the path is missing ({@code UNKNOWN}). NFC and NFD forms are different names.
 * Unpaired surrogates, NUL, newlines, empty values and very long strings are not errors but resolve to a missing path ({@code UNKNOWN}); no NPE or IllegalArgumentException
 * leaks out. Real hg 7.2 is compared through {@code hg cat} given the same name as a byte argument: it reads the UTF-8 bytes when present,
 * treats NFC and NFD as different names, and fails with a missing file for a newline, an empty value or a very long name (observed). The hg command line cannot take NUL or an unpaired surrogate as an argument,
 * so those two inputs are not compared with hg and are checked only against the expectations of the rule above.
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
        // names are built from bytes: an NFC name, a UTF-8 name and a Latin-1 name each present on one side only, and a name present in both forms
        assertThat(bash(repo, env + "printf 1 > plain; printf 2 > $'caf\\xc3\\xa9'; printf 3 > $'r\\xe9sum\\xe9'; "
                + "printf 4 > $'\\xc3\\xa9x'; printf 5 > $'\\xe9x'; hg add -q . && hg commit -q -m c")).contains("RC=0");
    }

    @AfterAll
    static void clean() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    /** ours: the content, or UNKNOWN or another error name. */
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
        Map<String, String[]> c = new LinkedHashMap<>(); // name -> {Java string, hg argument (bash), expectation}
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
                // intended difference (S16 P-5): the hg command line treats an empty argument as the repository root folder and lists every file, but this API's setPath takes the repository path of a single
                // file, so an empty path is a missing path (UNKNOWN)
                assertThat(h).as("hg 는 빈 인자를 뿌리 폴더로 읽는다").isNotEqualTo("FAIL");
                continue;
            }
            boolean hgFound = !h.equals("FAIL");
            // the name hg reads (a byte argument) must have the same content as our expectation; for the Latin-1 fallback, which has no string rule in hg, only the byte argument is compared.
            if (hgFound != !expect.equals("UNKNOWN") || hgFound && !h.equals(expect)) {
                diffs.append(e.getKey()).append(" hg=").append(h).append(" expected=").append(expect).append('\n');
            }
        }
        // inputs the hg command line cannot take: only the error kind is checked
        for (String bad : new String[] {"\uD800", "ab\uDC00", "pla\0in", "\0", "\uD83D", "plain\uD800"}) {
            assertThat(ours(bad)).as("입력 길이 " + bad.length() + " 첫 글자 " + (int) bad.charAt(0)).isEqualTo("UNKNOWN");
        }
        assertThat(Files.exists(repo.resolve(".hg"))).isTrue();
        assertThat(diffs.toString()).isEmpty();
    }
}
