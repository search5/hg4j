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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The files read when {@code HGRCPATH} is absent (S03 C-3, C-3h, C-3w). The operating system is swapped in through an argument. */
class DefaultConfigFilesTest {
    @TempDir
    Path d;

    private void rc(String file, String text) throws Exception {
        Path p = d.resolve(file);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    /** Each file writes a key with its own number and the shared key {@code x.last}. */
    private void marked(String file, String mark) throws Exception {
        rc(file, "[x]\n" + mark + " = 1\nlast = " + mark + "\n");
    }

    private ConfigSet windows(Map<String, String> env) throws Exception {
        return ConfigLoader.load(env, null, u -> null, true).config();
    }

    private Map<String, String> windowsEnv() {
        return new HashMap<>(Map.of("ProgramData", d.resolve("pd").toString(), "UserProfile", d.resolve("up").toString(),
                "HOME", d.resolve("home").toString(), "XDG_CONFIG_HOME", d.resolve("xdg").toString()));
    }

    @Test
    void windowsReadsEveryDocumentedFileInTheListedOrder() throws Exception {
        String[] files = {"pd/Mercurial/hgrc", "pd/Mercurial/Mercurial.ini", "pd/Mercurial/hgrc.d/a.rc", "up/.hgrc",
                "up/Mercurial.ini", "home/.hgrc", "home/Mercurial.ini"};
        for (int i = 0; i < files.length; i++) {
            marked(files[i], "f" + i);
        }
        marked("xdg/hg/hgrc", "xdg");
        ConfigSet c = windows(windowsEnv());
        for (int i = 0; i < files.length; i++) {
            assertThat(c.get("x", "f" + i)).as(files[i]).isEqualTo("1");
            assertThat(c.get("x", "last")).isEqualTo("f6");
        }
        assertThat(c.get("x", "xdg")).isNull();
        for (int i = files.length - 1; i > 0; i--) {
            Files.delete(d.resolve(files[i]));
            assertThat(windows(windowsEnv()).get("x", "last")).as("after removing " + files[i]).isEqualTo("f" + (i - 1));
        }
    }

    @Test
    void accessControlWrittenInMercurialIniApplies() throws Exception {
        rc("up/Mercurial.ini", "[web]\ndeny_push = mallory\n[hooks]\npretxnchangegroup.x = false\n");
        ConfigSet c = windows(Map.of("USERPROFILE", d.resolve("up").toString()));
        assertThat(c.get("web", "deny_push")).isEqualTo("mallory");
        assertThat(c.get("hooks", "pretxnchangegroup.x")).isEqualTo("false");
    }

    @Test
    void windowsKeepsTheWaysToTurnReadingOff() throws Exception {
        marked("up/Mercurial.ini", "ini");
        rc("repo/.hg/hgrc", "[x]\nrepo = 1\n");
        Map<String, String> env = windowsEnv();
        env.put("hgrcpath", "");
        assertThat(windows(env).get("x", "ini")).isNull();
        env.put("HgRcSkipRepo", "");
        assertThat(ConfigLoader.load(env, d.resolve("repo"), u -> null, true).config().get("x", "repo")).isNull();
    }

    @Test
    void unixDoesNotReadTheWindowsFiles() throws Exception {
        marked("home/Mercurial.ini", "ini");
        marked("home/.hgrc", "rc");
        ConfigSet c = ConfigLoader.load(Map.of("HOME", d.resolve("home").toString(), "USERPROFILE", d.resolve("home").toString()),
                null, u -> null, false).config();
        assertThat(c.get("x", "rc")).isEqualTo("1");
        assertThat(c.get("x", "ini")).isNull();
    }

    @Test
    void withoutHomeTheAccountHomeIsUsed() throws Exception {
        marked("acct/.hgrc", "rc");
        marked("acct/.config/hg/hgrc", "xdg");
        rc("acct/main.rc", "%include ~/inc.rc\n");
        rc("acct/inc.rc", "[x]\ninc = 1\n");
        String account = System.getProperty("user.name");
        java.util.function.Function<String, String> homeOf = u -> u.equals(account) ? d.resolve("acct").toString() : null;
        ConfigSet c = ConfigLoader.load(Map.of(), null, homeOf::apply, false).config();
        assertThat(c.get("x", "rc")).isEqualTo("1");
        assertThat(c.get("x", "xdg")).isEqualTo("1");
        ConfigSet viaPath = ConfigLoader.load(Map.of("HGRCPATH", "~/main.rc"), null, homeOf::apply, false).config();
        assertThat(viaPath.get("x", "inc")).isEqualTo("1");
        assertThat(ConfigLoader.load(Map.of("HOME", ""), null, homeOf::apply, false).config().get("x", "rc")).isNull();
        assertThat(ConfigLoader.load(Map.of("HGRCPATH", ""), null, homeOf::apply, false).config().get("x", "rc")).isNull();
    }
}
