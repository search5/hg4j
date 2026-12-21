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
package io.github.search5.hg4j.internal.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S03 H-5a: Windows rules for the shell hook command line and for locating {@code HG}. These are pure-function checks and were not run on a real Windows system. */
class ShellHookWindowsCommandTest {
    @Test
    void posixUsesBinSh() {
        assertThat(ShellHooks.command("echo a", false, Map.of("ComSpec", "/x/cmd"))).containsExactly("/bin/sh", "-c", "echo a");
    }

    @Test
    void windowsUsesComSpecAndKeepsValueInOneQuotedArgument() {
        assertThat(ShellHooks.command("echo \"%HG_NODE%\" & exit 1", true, Map.of("COMSPEC", "C:\\Windows\\system32\\cmd.exe")))
                .containsExactly("C:\\Windows\\system32\\cmd.exe", "/d", "/s", "/c", "\"echo \"%HG_NODE%\" & exit 1\"");
    }

    @Test
    void windowsDoesNotTakeARelativeComSpec() {
        assertThat(ShellHooks.command("x", true, Map.of("ComSpec", "cmd.exe", "SystemRoot", "C:\\Windows")).get(0))
                .isEqualTo("C:\\Windows\\System32\\cmd.exe");
        assertThat(ShellHooks.command("x", true, Map.of("ComSpec", "evil\\cmd.exe")).get(0)).isEqualTo("cmd.exe");
    }

    @Test
    void hgIsSearchedWithWindowsNames(@TempDir Path dir) throws Exception {
        Path hg = Files.createFile(dir.resolve("hg.exe"));
        assertThat(hg.toFile().setExecutable(true)).isTrue();
        assertThat(ShellHooks.findHg(Map.of("Path", "relative;;" + dir), true)).isEqualTo(hg.toString());
        assertThat(ShellHooks.findHg(Map.of("PATH", dir.toString()), false)).isNull();
    }
}
