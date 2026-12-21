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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Read-rule candidate R3b1-08 (S03 C-2, C-8): the shapes of the {@code HGRCPATH} value. The same value is given to real hg 7.2 ({@code hg config x}, as a process
 * environment variable) and to {@link ConfigLoader#load} (as the {@code env} map), and the final value tables of the {@code [x]} section are compared. Each file writes its own name to {@code x.k}
 * and also writes {@code x.NAME=1} (NAME being the file name), so one can see at a glance which files were read and which one won.
 */
class HgrcPathShapesHgTest {
    private static void rc(Path f, String name) throws Exception {
        Files.createDirectories(f.getParent());
        Files.writeString(f, "[x]\nk=" + name + "\n" + name + "=1\n");
    }

    private static Map<String, String> hg(Path cwd, String hgrcpath) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg config x"));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("HOME", cwd.resolve("home").toString());
        pb.environment().remove("XDG_CONFIG_HOME");
        pb.environment().remove("HGRC");
        if (hgrcpath != null) {
            pb.environment().put("HGRCPATH", hgrcpath);
        }
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        Map<String, String> m = new TreeMap<>();
        for (String l : out.split("\n")) {
            if (l.startsWith("x.")) {
                int eq = l.indexOf('=');
                m.put(l.substring(2, eq), l.substring(eq + 1));
            }
        }
        return m;
    }

    private static Map<String, String> ours(Path cwd, String hgrcpath) throws Exception {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HOME", cwd.resolve("home").toString());
        if (hgrcpath != null) {
            env.put("HGRCPATH", hgrcpath);
        }
        ConfigSet set = ConfigLoader.load(env, null).config();
        Map<String, String> m = new TreeMap<>();
        for (String n : set.names("x")) {
            m.put(n, set.get("x", n));
        }
        return m;
    }

    @Test
    void hgrcpathValuesAreReadLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("hgrcpath-");
        try {
            Path a = dir.resolve("a.rc");
            Path b = dir.resolve("b.rc");
            rc(a, "A");
            rc(b, "B");
            Path d = dir.resolve("d");
            rc(d.resolve("p.rc"), "P");
            rc(d.resolve("q.rc"), "Q");
            rc(d.resolve("r.txt"), "R");
            rc(d.resolve("S.RC"), "S");
            rc(d.resolve(".h.rc"), "H");
            rc(d.resolve("sub/z.rc"), "Z");
            rc(d.resolve("0.rc"), "ZERO");
            rc(dir.resolve("home/f.rc"), "HOMEF");
            Path sp = dir.resolve("with space.rc");
            rc(sp, "SP");
            Files.createDirectories(dir.resolve("emptydir"));
            Map<String, String> c = new LinkedHashMap<>();
            c.put("single", a.toString());
            c.put("two-later-wins", a + ":" + b);
            c.put("two-reversed", b + ":" + a);
            c.put("empty-item-between", a + "::" + b);
            c.put("leading-colon", ":" + a);
            c.put("trailing-colon", a + ":");
            c.put("only-colons", ":::");
            c.put("empty-value", "");
            c.put("missing-first", dir.resolve("none.rc") + ":" + a);
            c.put("directory", d.toString());
            c.put("directory-then-file", d + ":" + a);
            c.put("empty-directory", dir.resolve("emptydir").toString());
            c.put("tilde", "~/f.rc");
            c.put("dollar-home", "$HOME/f.rc");
            c.put("braced-home", "${HOME}/f.rc");
            c.put("path-with-space", sp.toString());
            c.put("same-file-twice", a + ":" + a);
            c.put("dir-trailing-slash", d + "/");
            c.put("dotdot", dir.resolve("d/../a.rc").toString());
            c.put("unset", null);
            StringBuilder diffs = new StringBuilder();
            for (Map.Entry<String, String> e : c.entrySet()) {
                Map<String, String> h = hg(dir, e.getValue());
                Map<String, String> o = ours(dir, e.getValue());
                if (e.getKey().equals("single") || e.getKey().equals("directory")) {
                    assertThat(h).as(e.getKey() + " 은 파일 이름 표지를 읽어야 한다").containsKey("k");
                }
                if (!h.equals(o)) {
                    diffs.append(e.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
