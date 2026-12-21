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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S07 R-101a: 다른 프로세스가 받고 있는 push 임시 파일은 지우지 않는다. 받는 쪽이 그 파일을 다시 열어 읽고 닫으면 POSIX 파일 잠금이
 * 풀리므로(실제 OpenSSH sshd 처럼 접속마다 서버 프로세스가 다를 때 동시 push 가 서로의 파일을 지웠다), 읽은 뒤의 상태를 본다.
 */
class PushSpoolOtherProcessTest {
    /** 자식 JVM: 임시 파일을 열고 쓰고 읽은 뒤 경로를 알리고 표준 입력이 닫힐 때까지 기다린다. */
    public static final class Receiver {
        public static void main(String[] args) throws Exception {
            try (Recovery.PushSpool s = Recovery.openPushSpool(RepoLayout.open(Path.of(args[0])))) {
                Files.write(s.path(), new byte[] {1, 2, 3});
                Files.readAllBytes(s.path());
                System.out.println(s.path());
                System.out.flush();
                System.in.read();
            }
        }
    }

    private static Process receiver(Path repo) throws Exception {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx64m", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp",
                System.getProperty("java.class.path"), Receiver.class.getName(), repo.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private static List<String> spoolFiles(Path repo) throws Exception {
        try (Stream<Path> s = Files.list(repo.resolve(".hg"))) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("push-recv-")).toList();
        }
    }

    @Test
    void anotherProcessesSpoolSurvivesCleanupAfterItWasReadAndADeadOnesIsRemoved(@TempDir Path dir) throws Exception {
        Path hg = Files.createDirectories(dir.resolve(".hg"));
        Files.writeString(hg.resolve("requires"), "revlogv1\nstore\n");
        Process p = receiver(dir);
        try {
            Path spool = Path.of(new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)).readLine());
            Recovery.removeStalePushSpools(RepoLayout.open(dir));
            assertThat(spool).exists();
            p.destroyForcibly().waitFor(); // 죽은 프로세스의 것은 지운다
            Recovery.removeStalePushSpools(RepoLayout.open(dir));
            assertThat(spoolFiles(dir)).isEmpty();
        } finally {
            p.destroyForcibly();
        }
    }

    @Test
    void aNormalCloseLeavesNoFiles(@TempDir Path dir) throws Exception {
        Path hg = Files.createDirectories(dir.resolve(".hg"));
        Files.writeString(hg.resolve("requires"), "revlogv1\nstore\n");
        Process p = receiver(dir);
        new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)).readLine();
        p.getOutputStream().close();
        assertThat(p.waitFor()).isZero();
        assertThat(spoolFiles(dir)).isEmpty();
    }
}
