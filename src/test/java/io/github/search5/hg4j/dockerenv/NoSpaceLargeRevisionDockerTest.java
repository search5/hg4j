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
 * 힙에 올리지 않는 큰 개정의 적용({@code ChangeApplier.addLarge}, 바탕 글 임시 파일과 새 글 임시 파일을 함께
 * 둔다) 도중 실제 ENOSPC. 저장소를 작은 tmpfs 에 두고 9 MiB 파일의 7바이트 수정(delta 는 작지만 바탕이 8 MiB 를 넘어 큰 길로 간다)을 push
 * 한다. 바탕 글 사본(9 MiB)이 만들어진 뒤 새 글(9 MiB)을 쓰다 디스크가 찬다. push 는 실패하고, 저장소는 push 전과 같고, 남는 임시 파일이
 * 없고, 서버는 살아 이어서 작은 push 를 받아야 한다. 같은 장면을 넉넉한 크기에서 하면 성공함을 대조로 본다(실패가 공간 때문임).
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
                // 저장소를 연 뒤 받은 몸통과 임시 파일이 들어갈 자리가 이 크기에서 모자란지: 바탕 사본과 새 글이 각각 약 9 MiB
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
