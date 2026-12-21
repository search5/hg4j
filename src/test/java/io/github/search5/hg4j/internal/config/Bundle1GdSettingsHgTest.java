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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The S03 5.1 settings {@code server.bundle1}, {@code .push}, {@code .pull}, {@code bundle1gd}, {@code bundle1gd.push} and {@code bundle1gd.pull} (the {@code bundle1gd} row of the S03 5.1 table).
 * A table pins the precedence (bundle1, then bundle1gd for generaldelta repositories only, then the per-direction key, then the per-direction gd key) and is checked against a real hg 7.2 server
 * ({@code serve --stdio} run behind an ssh stand-in) given the same settings, to see whether it accepts an old-format pull and push (observed 2026-12-06). A first table column of {@code gd} marks a generaldelta repository.
 * The comparison with real hg is skipped when {@code /usr/bin/hg} is not executable.
 */
class Bundle1GdSettingsHgTest {
    /** Settings lines, whether the repository is generaldelta, whether pull is allowed and whether push is allowed (values observed on real hg). */
    private record Case(String cfg, boolean gd, boolean pull, boolean push) {}

    private static final List<Case> CASES = List.of(
            new Case("", true, true, true),
            new Case("bundle1gd=false", true, false, false),
            new Case("bundle1gd.pull=false", true, false, true),
            new Case("bundle1gd.push=false", true, true, false),
            new Case("bundle1=false", true, false, false),
            new Case("bundle1=false\nbundle1gd=true", true, true, true),
            new Case("bundle1.pull=false", true, false, true),
            new Case("bundle1.pull=false\nbundle1gd=true", true, false, true),
            new Case("bundle1.pull=false\nbundle1gd.pull=true", true, true, true),
            new Case("bundle1=false\nbundle1.pull=true", true, true, false),
            new Case("bundle1gd=false\nbundle1.pull=true\nbundle1.push=true", true, true, true),
            new Case("bundle1gd=true\nbundle1gd.pull=false", true, false, true),
            new Case("bundle1gd=false\nbundle1gd.pull=true", true, true, false),
            new Case("bundle1gd=false", false, true, true),
            new Case("bundle1gd.pull=false\nbundle1gd.push=false", false, true, true),
            new Case("bundle1=false\nbundle1gd=true", false, false, false),
            new Case("bundle1.pull=false\nbundle1gd.pull=true", false, false, true));

    private static boolean allowed(Case c, boolean push) throws Exception {
        Path d = SafeFiles.newTempDir("b1gd");
        try {
            Files.createDirectories(d.resolve("repo/.hg"));
            Files.writeString(d.resolve("repo/.hg/hgrc"), "[server]\n" + c.cfg() + "\n");
            ServerSettings s = new ServerSettings(ConfigLoader.load(Map.of("HGRCPATH", ""), d.resolve("repo")).config());
            return s.acceptsLegacyBundle(push, c.gd());
        } finally {
            SafeFiles.deleteTree(d);
        }
    }

    @Test
    void 우선순위_표를_따른다() throws Exception {
        for (Case c : CASES) {
            assertThat(allowed(c, false)).as("pull [" + c.cfg() + "] gd=" + c.gd()).isEqualTo(c.pull());
            assertThat(allowed(c, true)).as("push [" + c.cfg() + "] gd=" + c.gd()).isEqualTo(c.push());
        }
    }

    // ------------------------------------------------------------------ comparison with real hg

    private static String run(Path cwd, Map<String, String> env, String... cmd) throws IOException, InterruptedException {
        List<String> full = new java.util.ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\""));
        full.addAll(List.of(cmd));
        ProcessBuilder pb = new ProcessBuilder(full).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGUSER", "t <t@x>");
        pb.environment().put("HOME", cwd.toString());
        pb.environment().put("XDG_CACHE_HOME", cwd.resolve(".cache").toString());
        pb.environment().putAll(env);
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return new String(out, StandardCharsets.UTF_8);
    }

    @Test
    void 실제_hg_서버와_같은_허용_여부를_낸다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path w = SafeFiles.newTempDir("b1gdhg");
        try {
            for (boolean gd : new boolean[] {true, false}) {
                String name = gd ? "gd" : "nogd";
                Path repo = w.resolve(name);
                String fmt = gd ? "true" : "false";
                run(w, Map.of(), "/usr/bin/hg", "--config", "format.usegeneraldelta=" + fmt, "--config", "format.generaldelta=" + fmt, "init", name);
                Files.writeString(repo.resolve("x"), "x\n");
                run(repo, Map.of(), "/usr/bin/hg", "add", "x");
                run(repo, Map.of(), "/usr/bin/hg", "commit", "-m", "x", "-d", "0 0");
                Path wrap = w.resolve("wrap-" + name + ".sh");
                Files.writeString(wrap, "#!/bin/bash\ncd '" + repo + "' && exec /usr/bin/hg -R . serve --stdio\n");
                wrap.toFile().setExecutable(true);
                int n = 0;
                for (Case c : CASES) {
                    if (c.gd() != gd) {
                        continue;
                    }
                    Files.writeString(repo.resolve(".hg/hgrc"), "[server]\n" + c.cfg() + "\n");
                    String tag = name + n++;
                    run(w, Map.of(), "/usr/bin/hg", "init", "pull" + tag);
                    String pulled = run(w.resolve("pull" + tag), Map.of(), "/usr/bin/hg", "--config", "devel.legacy.exchange=bundle1", "pull", "--ssh",
                            wrap.toString(), "ssh://h/r");
                    assertThat(pulled.contains("added 1 changesets")).as("hg pull [" + c.cfg() + "] " + name + ": " + pulled).isEqualTo(c.pull());
                    assertThat(allowed(c, false)).as("라이브러리 pull [" + c.cfg() + "] " + name).isEqualTo(c.pull());
                    // push: make a new changeset in a clone of the server repository and push it
                    run(w, Map.of(), "/usr/bin/hg", "clone", "-U", repo.toString(), "push" + tag);
                    Path pc = w.resolve("push" + tag);
                    run(pc, Map.of(), "/usr/bin/hg", "up", "-q", "tip");
                    Files.writeString(pc.resolve("p"), "p\n");
                    run(pc, Map.of(), "/usr/bin/hg", "add", "p");
                    run(pc, Map.of(), "/usr/bin/hg", "commit", "-m", "p", "-d", "0 0");
                    String pushed = run(pc, Map.of(), "/usr/bin/hg", "--config", "devel.legacy.exchange=bundle1", "push", "--ssh", wrap.toString(), "ssh://h/r");
                    assertThat(pushed.contains("added 1 changesets")).as("hg push [" + c.cfg() + "] " + name + ": " + pushed).isEqualTo(c.push());
                    assertThat(allowed(c, true)).as("라이브러리 push [" + c.cfg() + "] " + name).isEqualTo(c.push());
                    // undo what reached the server repository so the next case starts clean: roll the server back if the new changeset was accepted
                    if (pushed.contains("added 1 changesets")) {
                        run(repo, Map.of(), "/usr/bin/hg", "--config", "ui.rollback=true", "rollback", "-f");
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
