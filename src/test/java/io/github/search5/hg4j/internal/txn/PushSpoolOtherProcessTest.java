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
 * S07 R-101a: a push temporary file that another process is receiving is not deleted. When the receiver reopens, reads and closes that file the POSIX file lock
 * is released (with a real OpenSSH sshd, where each connection has a different server process, concurrent pushes deleted each other's files), so the state after the read is what is checked.
 */
class PushSpoolOtherProcessTest {
    /** Child JVM: opens, writes and reads a temporary file, reports its path, then waits until standard input is closed. */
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
            p.destroyForcibly().waitFor(); // the dead process's file is deleted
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
