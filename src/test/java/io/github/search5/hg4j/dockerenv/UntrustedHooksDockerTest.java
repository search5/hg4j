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
package io.github.search5.hg4j.dockerenv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * S03 H-22, H-22a: the {@code [hooks]} of an untrusted {@code .hg/hgrc} owned by another user do not run. The same repository is
 * written by the host's hg 7.2 and by this library and the results are compared. When the hook that does not run is a pre-kind, hg 7.2
 * aborts the operation with {@code abort: untrusted hook <name> not executed}; for a post-kind it only prints {@code warning:
 * untrusted hook <name> not executed} and succeeds (observed, also with {@code ui.report_untrusted=false}). Adding the owner to {@code
 * [trusted] users} makes the hook run. The file owner is created by the container's {@code --user 12345} (the same method as {@link
 * TrustOtherUserDockerTest}).
 */
@Tag("serial")
class UntrustedHooksDockerTest {
    private static final HgUser USER = new HgUser("t <t@x>");

    private Path work;
    private Path repo;

    @BeforeEach
    void up() throws Exception {
        DockerEnv.assume();
        work = DockerEnv.workDir("untrusted-hooks");
        repo = EnvRepos.linear(work, "r");
        Files.setPosixFilePermissions(repo.resolve(".hg"), PosixFilePermissions.fromString("rwxrwxrwx"));
    }

    @AfterEach
    void down() throws Exception {
        if (work != null) {
            DockerEnv.delete(work);
        }
    }

    private void foreignHgrc(String hookType) throws Exception {
        String text = "[hooks]\n" + hookType + ".t = echo " + hookType + " >> .hg/hooklog\n";
        DockerEnv.ok(DockerEnv.docker("run", "--rm", "--user", "12345:23456", "-v", repo.resolve(".hg") + ":/h", DockerEnv.JRE, "sh", "-c",
                "printf '%b' '" + text.replace("\n", "\\n") + "' > /h/hgrc"));
        assertThat(Files.getAttribute(repo.resolve(".hg/hgrc"), "unix:uid")).isEqualTo(12345);
        Files.deleteIfExists(repo.resolve(".hg/hooklog"));
    }

    private String hooklog() throws Exception {
        Path log = repo.resolve(".hg/hooklog");
        return Files.exists(log) ? Files.readString(log).strip() : "";
    }

    /** A commit made with the host's hg. Returns the exit code and standard error. */
    private DockerEnv.Run hgCommit(String hgrcPath) throws Exception {
        Files.writeString(repo.resolve("a"), "change " + System.nanoTime() + "\n", StandardOpenOption.APPEND);
        return DockerEnv.hgRc(work, hgrcPath, "-R", repo.toString(), "commit", "-m", "by hg");
    }

    private void libraryCommit(String hgrcPath) throws Exception {
        var env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", hgrcPath, "HOME", work.toString(), "PATH", "/usr/bin:/bin")).build();
        try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            NodeId tip = hg.tip().call();
            hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("by hg4j").setDate(OffsetDateTime.now())
                    .addChange(new FileChange.Put("p" + System.nanoTime(), FileContent.of("x\n".getBytes()), null)).call();
        }
    }

    private String trustRc() throws Exception {
        Path rc = work.resolve("trust.rc");
        Files.writeString(rc, "[trusted]\nusers = 12345\n");
        return rc.toString();
    }

    @Test
    void anUntrustedPreHookStopsTheOperationAndIsNeverRun() throws Exception {
        for (String hook : new String[] {"prelock", "pretxnopen"}) {
            foreignHgrc(hook);
            DockerEnv.Run hg = hgCommit("");
            assertThat(hg.code()).as("hg " + hook).isNotZero();
            assertThat(hg.err()).contains("abort: untrusted hook " + hook + ".t not executed");
            assertThat(hooklog()).as("hg 는 훅을 돌리지 않음").isEmpty();
            assertThatThrownBy(() -> libraryCommit("")).as("hg4j " + hook).isInstanceOf(HgException.class)
                    .hasMessageContaining("untrusted hook " + hook + ".t not executed");
            assertThat(hooklog()).as("hg4j 도 훅을 돌리지 않음").isEmpty();
        }
    }

    @Test
    void anUntrustedPostHookOnlyWarnsAndTheCommitSucceeds() throws Exception {
        for (String hook : new String[] {"txnclose", "commit"}) {
            foreignHgrc(hook);
            DockerEnv.Run hg = hgCommit("");
            assertThat(hg.code()).as("hg " + hook).isZero();
            assertThat(hg.err()).contains("warning: untrusted hook " + hook + ".t not executed");
            assertThat(hooklog()).isEmpty();
            libraryCommit("");
            assertThat(hooklog()).as("hg4j 도 훅을 돌리지 않음").isEmpty();
        }
    }

    @Test
    void trustingTheOwnerMakesTheHooksRunInBoth() throws Exception {
        for (String hook : new String[] {"prelock", "pretxnopen", "txnclose", "commit"}) {
            foreignHgrc(hook);
            assertThat(hgCommit(trustRc()).code()).as("hg " + hook).isZero();
            assertThat(hooklog()).as("hg 의 " + hook).isEqualTo(hook);
            Files.deleteIfExists(repo.resolve(".hg/hooklog"));
            libraryCommit(trustRc());
            assertThat(hooklog()).as("hg4j 의 " + hook).isEqualTo(hook);
        }
    }

    @Test
    void reportUntrustedFalseDoesNotSilenceTheStop() throws Exception {
        foreignHgrc("pretxnopen");
        Path quiet = work.resolve("quiet.rc");
        Files.writeString(quiet, "[ui]\nreport_untrusted = false\n");
        DockerEnv.Run hg = hgCommit(quiet.toString());
        assertThat(hg.err()).contains("abort: untrusted hook pretxnopen.t not executed");
        assertThatThrownBy(() -> libraryCommit(quiet.toString())).isInstanceOf(HgException.class)
                .hasMessageContaining("untrusted hook pretxnopen.t not executed");
    }
}
