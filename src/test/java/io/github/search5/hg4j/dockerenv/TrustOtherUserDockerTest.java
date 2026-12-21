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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 다른 사용자가 소유한 {@code .hg/hgrc}. 소유자는 컨테이너의 {@code --user 12345} 가 이 작업 폴더의
 * {@code build} 아래에 파일을 만들어 얻는다. 같은 저장소를 호스트의 hg 7.2 와 이 라이브러리가 읽어 견준다.
 */
@Tag("serial")
class TrustOtherUserDockerTest {
    private Path work;
    private Path repo;

    @BeforeEach
    void up() throws Exception {
        DockerEnv.assume();
        work = DockerEnv.workDir("trust");
        repo = EnvRepos.linear(work, "r");
        Files.setPosixFilePermissions(repo.resolve(".hg"), PosixFilePermissions.fromString("rwxrwxrwx"));
    }

    @AfterEach
    void down() throws Exception {
        if (work != null) {
            DockerEnv.delete(work);
        }
    }

    private void writeAsOtherUser(String file, String text) throws Exception {
        DockerEnv.ok(DockerEnv.docker("run", "--rm", "--user", "12345:23456", "-v", repo.resolve(".hg") + ":/h", DockerEnv.JRE, "sh",
                "-c", "printf '%b' '" + text.replace("\n", "\\n") + "' > /h/" + file));
        assertThat(Files.getAttribute(repo.resolve(".hg").resolve(file), "unix:uid")).isEqualTo(12345);
    }

    private void compare(String userRc) throws Exception {
        Path rc = work.resolve("user.rc");
        Files.writeString(rc, userRc);
        DockerEnv.Run r = DockerEnv.hgRc(work, rc.toString(), "-R", repo.toString(), "config", "env.x");
        String want = r.out().strip();
        var env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", rc.toString(), "HOME", work.toString())).build();
        try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            String got = hg.config().get("env", "x");
            assertThat(got == null ? "" : got).as("hg 의 경고: " + r.err()).isEqualTo(want);
        }
        System.out.println("TRUST [" + userRc.replace('\n', ' ') + "] hg=" + want + " | " + r.err().strip());
    }

    @Test
    void anotherUsersHgrcIsTrustedOnlyThroughTrustedUsersOrGroups() throws Exception {
        writeAsOtherUser("hgrc", "[env]\nx = fromrepo\n");
        compare("");
        compare("[trusted]\nusers = 12345\n");
        compare("[trusted]\ngroups = 23456\n");
        compare("[trusted]\nusers = *\n");
        compare("[trusted]\ngroups = *\n");
        compare("[trusted]\nusers = nobody\n");
        compare("[ui]\nreport_untrusted = false\n");
    }

    @Test
    void anIncludeInsideOurOwnHgrcAndASymlinkToAnotherUsersFile() throws Exception {
        writeAsOtherUser("other.rc", "[env]\nx = included\n");
        Files.writeString(repo.resolve(".hg/hgrc"), "%include other.rc\n");
        compare("");
        Files.delete(repo.resolve(".hg/hgrc"));
        Files.createSymbolicLink(repo.resolve(".hg/hgrc"), Path.of("other.rc"));
        compare("");
        compare("[trusted]\nusers = 12345\n");
    }
}
