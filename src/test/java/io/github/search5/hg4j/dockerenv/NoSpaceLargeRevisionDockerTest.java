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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Real ENOSPC during the application of a large revision that is not held on the heap ({@code ChangeApplier.addLarge}, which keeps a
 * base-text temporary file and a new-text temporary file together). The repository sits on a small tmpfs and a 7-byte edit of a 9 MiB
 * file is pushed (the delta is small, but the base exceeds 8 MiB so it takes the large path). After the copy of the base text (9 MiB)
 * is made, the disk fills while the new text (9 MiB) is written. The push must fail, the repository must equal its state before the
 * push, no temporary files may remain, and the server must stay alive and accept a small push afterwards. As a control, the same scene
 * at a generous size succeeds (showing that the failure is due to space).
 */
@Tag("serial")
class NoSpaceLargeRevisionDockerTest {
    private static final String LIST = "cd /small/r && find . -type f | grep -v -e '^./.hg/cache' -e '^./.hg/wcache' | sort | xargs md5sum";
    private static final int BIG = 9 * 1024 * 1024;

    private static void flipSevenBytes(Path file) throws Exception {
        byte[] b = Files.readAllBytes(file);
        for (int i = 0; i < 7; i++) {
            b[BIG / 2 + i] ^= 0x55;
        }
        Files.write(file, b);
    }

    private void scene(String size, boolean expectOk) throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("nospace-large");
        try {
            Path src = EnvRepos.linear(work, "src");
            EnvRepos.commit(work, src, "big", BIG, 11);
            Path base = work.resolve("base");
            EnvRepos.hg(work, "clone", "-U", src.toString(), base.toString());
            flipSevenBytes(src.resolve("big"));
            EnvRepos.hg(work, "-R", src.toString(), "commit", "-m", "seven bytes");
            List<String> opts = new ArrayList<>(DockerEnv.cpMount());
            opts.addAll(List.of("--tmpfs", "/small:size=" + size + ",mode=1777", "-v", base + ":/base:ro"));
            try (DockerEnv.Box box = new DockerEnv.Box(DockerEnv.JRE, opts)) {
                box.sh("cp -r /base /small/r");
                DockerEnv.ok(DockerEnv.docker("exec", "-d", box.name, "sh", "-c", DockerEnv.probe("serve /small/r 8000") + " > /tmp/log 2>&1"));
                for (int i = 0; i < 300 && box.exec(null, "grep -q READY /tmp/log").code() != 0; i++) {
                    Thread.sleep(200);
                }
                String url = "http://" + box.ip() + ":8000/";
                // whether, at this size, there is not enough room for the received body and temporary files after the repository is opened: the base copy and the new text are about 9 MiB each
                String before = box.sh(LIST);
                DockerEnv.Run push = DockerEnv.hg(work, "-R", src.toString(), "push", url);
                System.out.println("ENOSPC large " + size + ": rc=" + push.code() + " " + push.all() + "\n server log: "
                        + box.sh("grep -i -e space -e Exception /tmp/log | head -5 || true"));
                if (expectOk) {
                    assertThat(push.code()).as(push.all() + box.sh("tail -30 /tmp/log")).isZero();
                    assertThat(box.sh("find /small/r/.hg -name 'recv-*' -o -name 'push-recv-*' -o -name '*.tmp' -o -name journal")).isBlank();
                    return;
                }
                assertThat(push.code()).isNotZero();
                assertThat(box.sh(LIST)).isEqualTo(before);
                assertThat(box.sh("find /small/r/.hg -name 'recv-*' -o -name 'push-recv-*' -o -name '*.tmp' -o -name journal -o -name '*lock'")).isBlank();
                Path small = work.resolve("small");
                DockerEnv.Run again = DockerEnv.hg(work, "clone", url, small.toString());
                assertThat(again.code()).as(again.all() + box.sh("grep -v '^.at ' /tmp/log | tail -30; df /small")).isZero();
                EnvRepos.commit(work, small, "tiny", 10, 3);
                EnvRepos.hg(work, "-R", small.toString(), "push", url);
                assertThat(box.sh("ls /small/r/.hg/store/data")).contains("tiny.i");
            }
        } finally {
            DockerEnv.delete(work);
        }
    }

    @Test
    void applyingALargeRevisionRunsOutOfSpaceWhileBothTemporaryTextsExist() throws Exception {
        scene("24m", false);
    }

    @Test
    void theSameLargeRevisionSucceedsWithEnoughSpace() throws Exception {
        scene("80m", true);
    }
}
