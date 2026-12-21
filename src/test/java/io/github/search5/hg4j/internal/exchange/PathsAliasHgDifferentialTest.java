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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.apply.SourceAlias;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * Compares the S10 B-50 rule for when a {@code [paths]} alias and a pull address count as the same location with a real hg 7.2. In each scene, two repositories hold a diverging bookmark {@code x};
 * the alias value (in the repository's {@code .hg/hgrc} {@code [paths]}) and the pull address are set, the pull is run, and the addresses are considered the same if the divergent bookmark suffix is the alias name ({@code x@al}). The recording is
 * {@code src/test/resources/hg-recordings/paths-alias.jsonl.xz}; values that depend on the machine are written as {@code @A@} (absolute path of the source repository) and {@code @P@} (server port).
 */
class PathsAliasHgDifferentialTest {
    // {alias value, pull address}
    private static final String[][] LOCAL = {
        {"@A@", "@A@"}, {"@A@/", "@A@"}, {"@A@", "@A@/"}, {"@A@/.", "@A@"}, {"@A@", "@A@/../a"}, {"file://@A@", "@A@"}, {"@A@", "file://@A@"},
        {"file:@A@", "@A@"}, {"@A@", "file:@A@"}, {"../a", "@A@"}, {"@A@", "../a"}, {"../a", "../a"}, {"./../a", "../a"}, {"@A@//", "@A@"},
        {"@A@", "@A@//"}, {"../a/", "@A@"}, {"../a/.", "@A@"}, {"../b/../a", "@A@"}, {"@A@/../a", "@A@"}, {"@A@/../a", "@A@/../a"},
        {"file://@A@/", "@A@"}, {"file://@A@/../a", "@A@"}, {"file:../a", "@A@"}, {"@A@", "file://@A@/"}, {"@A@", "file://localhost@A@"},
        {"file://localhost@A@", "@A@"}, {"@A@/", "@A@/"}, {"@A@", "../a/"},
    };
    private static final String[][] HTTP = {
        {"http://127.0.0.1:@P@", "http://127.0.0.1:@P@"}, {"http://127.0.0.1:@P@/", "http://127.0.0.1:@P@"},
        {"http://127.0.0.1:@P@", "http://127.0.0.1:@P@/"}, {"http://127.0.0.1:@P@/", "http://127.0.0.1:@P@/"},
        {"http://localhost:@P@/", "http://localhost:@P@"}, {"http://localhost:@P@/", "http://LOCALHOST:@P@"},
        {"http://LOCALHOST:@P@/", "http://localhost:@P@/"}, {"http://u@127.0.0.1:@P@/", "http://127.0.0.1:@P@"},
        {"http://127.0.0.1:@P@/", "http://u@127.0.0.1:@P@"}, {"http://u@127.0.0.1:@P@/", "http://u@127.0.0.1:@P@"},
        {"http://u:p@127.0.0.1:@P@/", "http://u:q@127.0.0.1:@P@"}, {"http://u:p@127.0.0.1:@P@/", "http://u:p@127.0.0.1:@P@"},
        {"http://u:***@127.0.0.1:@P@/", "http://u:p@127.0.0.1:@P@"}, {"HTTP://127.0.0.1:@P@/", "http://127.0.0.1:@P@"},
        {"http://127.0.0.1:@P@//", "http://127.0.0.1:@P@"}, {"http://127.0.0.1:@P@/.", "http://127.0.0.1:@P@"},
        {"http://127.0.0.1:@P@/?a=1", "http://127.0.0.1:@P@/"}, {"http://127.0.0.1:@P@/sub", "http://127.0.0.1:@P@/sub"},
        {"http://127.0.0.1:@P@/sub/", "http://127.0.0.1:@P@/sub"}, {"http://127.0.0.1:@P@/sub", "http://127.0.0.1:@P@/sub/"},
        {"http://127.0.0.1:@P@/sub/", "http://127.0.0.1:@P@/sub/"}, {"http://127.0.0.1:@P@/sub", "http://127.0.0.1:@P@//sub"},
    };

    private static String sceneScript(String[][] cases, String kind) {
        StringBuilder sb = new StringBuilder("paths-alias ").append(kind).append(": hg init a; commit base; hg clone a b; a: commit + bookmark x; b: commit + bookmark x; printf [paths]\\nal = ALIAS > b/.hg/hgrc; hg pull PULL\n");
        for (String[] c : cases) {
            sb.append(c[0]).append(" | ").append(c[1]).append('\n');
        }
        return sb.toString();
    }

    private static Path newPair(Path work, String tag) throws Exception {
        Path dir = Files.createDirectories(work.resolve(tag));
        run(dir, "init", "a");
        Path a = dir.resolve("a");
        Files.writeString(a.resolve("f"), "1\n");
        run(a, "add", "f");
        run(a, "commit", "-m", "base", "-u", "t", "-d", "0 0");
        run(dir, "clone", "-q", "a", "b");
        Files.writeString(a.resolve("g"), "a\n");
        run(a, "add", "g");
        run(a, "commit", "-m", "ca", "-u", "t", "-d", "1 0");
        run(a, "bookmark", "x");
        Path b = dir.resolve("b");
        Files.writeString(b.resolve("h"), "b\n");
        run(b, "add", "h");
        run(b, "commit", "-m", "cb", "-u", "t", "-d", "2 0");
        run(b, "bookmark", "x");
        return dir;
    }

    private static String run(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
        return o.out();
    }

    /** Runs one scene: pulls with the given alias and pull address and reports whether the bookmark suffix is the alias name. */
    private static boolean pulledAsAlias(Path dir, String alias, String pull) throws Exception {
        Files.writeString(dir.resolve("b/.hg/hgrc"), "[paths]\nal = " + alias + "\n");
        TestHg.Out o = TestHg.run(dir.resolve("b"), "pull", pull);
        assertThat(o.out()).as(alias + " | " + pull).contains("divergent bookmark x stored as ");
        return o.out().contains("stored as x@al");
    }

    private static Map<String, Object> localLive(String[][] cases) throws Exception {
        Path work = SafeFiles.newTempDir("paths-alias-local");
        try {
            Map<String, Object> out = new LinkedHashMap<>();
            int n = 0;
            for (String[] c : cases) {
                Path dir = newPair(work, "c" + n++);
                String a = dir.resolve("a").toString();
                out.put(c[0] + " | " + c[1], pulledAsAlias(dir, c[0].replace("@A@", a), c[1].replace("@A@", a)));
            }
            return out;
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static Map<String, Object> httpLive(String[][] cases) throws Exception {
        Path work = SafeFiles.newTempDir("paths-alias-http");
        try {
            Map<String, Object> out = new LinkedHashMap<>();
            int n = 0;
            for (String[] c : cases) {
                Path dir = newPair(work, "c" + n++);
                int port = 20000 + (int) (Math.random() * 20000);
                Files.writeString(dir.resolve("web.conf"), "[paths]\nsub = " + dir.resolve("a") + "\n");
                Path pid = dir.resolve("pid");
                String serve = c[1].contains("/sub") ? "--webdir-conf '" + dir.resolve("web.conf") + "'" : "";
                Process p = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; cd a; HGRCPATH=/dev/null /usr/bin/hg serve -p " + port + " -a 127.0.0.1 -d --pid-file '" + pid
                        + "' " + serve + " >/dev/null 2>&1").directory(dir.toFile()).start();
                p.waitFor(30, TimeUnit.SECONDS);
                try {
                    for (int i = 0; i < 50 && !Files.exists(pid); i++) {
                        Thread.sleep(100);
                    }
                    out.put(c[0] + " | " + c[1], pulledAsAlias(dir, c[0].replace("@P@", "" + port), c[1].replace("@P@", "" + port)));
                } finally {
                    if (Files.exists(pid)) {
                        new ProcessBuilder("kill", Files.readString(pid).strip()).start().waitFor(10, TimeUnit.SECONDS);
                    }
                }
            }
            return out;
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void localSourcesMatchRealHg() throws Exception {
        HgRecording rec = HgRecording.open("paths-alias", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Map<String, Object> hg = rec.obtain("local", sceneScript(LOCAL, "local"), () -> localLive(LOCAL));
        rec.flush(false);
        Path a = Path.of("/w/a");
        Path root = Path.of("/w/b");
        List<String> wrong = new ArrayList<>();
        for (String[] c : LOCAL) {
            String alias = c[0].replace("@A@", a.toString());
            String pull = c[1].replace("@A@", a.toString());
            if (pull.startsWith("../")) {
                pull = pull.replace("../", "/w/"); // virtual location used by the recording: from the cwd of repository b, {@code ../} is {@code /w/}
            }
            String src = pull.startsWith("file://localhost") ? pull.substring(16) : pull.startsWith("file://") ? pull.substring(7) : pull.startsWith("file:") ? pull.substring(5) : pull;
            boolean ours = SourceAlias.matches(alias, SourceAlias.localKey(Path.of(src)), root);
            if (ours != (Boolean) hg.get(c[0] + " | " + c[1])) {
                wrong.add(c[0] + " | " + c[1] + " hg=" + hg.get(c[0] + " | " + c[1]) + " ours=" + ours);
            }
        }
        assertThat(wrong).as("hg 와 다른 장면").isEmpty();
    }

    @Test
    void httpSourcesMatchRealHg() throws Exception {
        HgRecording rec = HgRecording.open("paths-alias", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Map<String, Object> hg = rec.obtain("http", sceneScript(HTTP, "http"), () -> httpLive(HTTP));
        rec.flush(false);
        List<String> wrong = new ArrayList<>();
        for (String[] c : HTTP) {
            String alias = c[0].replace("@P@", "1234");
            String pull = c[1].replace("@P@", "1234");
            boolean ours = SourceAlias.matches(alias, SourceAlias.remoteKey(pull), Path.of("/w/b"));
            if (ours != (Boolean) hg.get(c[0] + " | " + c[1])) {
                wrong.add(c[0] + " | " + c[1] + " hg=" + hg.get(c[0] + " | " + c[1]) + " ours=" + ours);
            }
        }
        assertThat(wrong).as("hg 와 다른 장면").isEmpty();
    }
}
