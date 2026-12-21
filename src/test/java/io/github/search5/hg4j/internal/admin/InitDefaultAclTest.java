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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S15 I-3a: when {@code init} runs under a parent with a default POSIX ACL, the two {@code requires} files inherit the same ACL mask as the other files. Needs {@code setfacl}/{@code getfacl} and Linux {@code /proc}. */
class InitDefaultAclTest {
    /** Entry point of the child JVM, which is started under {@code umask 077}: creates a repository with the default configuration. */
    public static final class Child {
        public static void main(String[] args) throws Exception {
            RepoInit.create(Path.of(args[0]), RepoInit.specFrom(new io.github.search5.hg4j.internal.config.EffectiveConfig(new io.github.search5.hg4j.internal.config.ConfigSet(), java.util.Map.of())));
        }
    }

    private static String run(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return p.exitValue() + "\n" + out;
    }

    @Test
    void requiresFilesKeepTheInheritedAclLikeOtherFiles() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/setfacl")) && Files.exists(Path.of("/proc/self/status")));
        Path d = SafeFiles.newTempDir("acl");
        try {
            Path parent = Files.createDirectory(d.resolve("p"));
            assumeTrue(run(List.of("/usr/bin/setfacl", "-d", "-m", "u::rwx,g::rwx,g:nogroup:rwx,o::---", parent.toString()))
                    .startsWith("0\n"));
            Path repo = parent.resolve("r");
            List<String> cmd = new ArrayList<>(List.of("bash", "-c", "umask 077; exec \"$0\" \"$@\"",
                    System.getProperty("java.home") + "/bin/java", "-XX:-UsePerfData", "-Xmx128m",
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp",
                    System.getProperty("java.class.path"), Child.class.getName(), repo.toString()));
            String out = run(cmd);
            assertThat(out).startsWith("0\n");
            for (String f : new String[] {".hg/requires", ".hg/store/requires"}) {
                assertThat(run(List.of("/usr/bin/getfacl", "-cp", repo.resolve(f).toString()))).as(f).contains("mask::rw-");
            }
            assertThat(run(List.of("/usr/bin/getfacl", "-cp", repo.resolve(".hg/00changelog.i").toString()))).contains("mask::rw-");
            assertThat(run(List.of("/usr/bin/getfacl", "-cp", repo.resolve(".hg/store").toString()))).contains("mask::rwx")
                    .contains("default:group:nogroup:rwx");
        } finally {
            SafeFiles.deleteTree(d);
        }
    }
}
