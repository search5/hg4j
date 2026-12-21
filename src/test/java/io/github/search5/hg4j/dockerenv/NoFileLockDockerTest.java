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
 * 파일 잠금(POSIX {@code fcntl})을 못 거는 파일 시스템. 특권 없이 그런 파일 시스템을 붙일 수 없어, 컨테이너 안의 JVM 에
 * {@code F_SETLK}, {@code F_SETLKW} 를 {@code ENOLCK} 로 답하는 작은 {@code LD_PRELOAD} 라이브러리를 건다(파일 시스템의 대역).
 * stream clone, pull, push 는 hg 처럼 되어야 하고 임시 파일과 스냅샷 폴더를 남기지 않으며, 남이 쓰는지
 * 알 수 없는 스냅샷 폴더는 지우지 않아야 한다.
 */
@Tag("serial")
class NoFileLockDockerTest {
    private static final String SHIM = """
            #define _GNU_SOURCE
            #include <dlfcn.h>
            #include <errno.h>
            #include <fcntl.h>
            #include <stdarg.h>
            #include <stdio.h>
            static int deny(int cmd) {
                if (cmd == F_SETLK || cmd == F_SETLKW) { fputs("SHIM-ENOLCK\\n", stderr); errno = ENOLCK; return 1; }
                return 0;
            }
            #define WRAP(name) int name(int fd, int cmd, ...) { va_list a; va_start(a, cmd); void *p = va_arg(a, void *); va_end(a); \\
                if (deny(cmd)) return -1; int (*r)(int, int, ...) = (int (*)(int, int, ...)) dlsym(RTLD_NEXT, #name); return r(fd, cmd, p); }
            WRAP(fcntl)
            WRAP(fcntl64)
            """;

    @Test
    void exchangesWorkWithoutFileLocksAndLeaveNothing() throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("nolock");
        try {
            Path src = EnvRepos.linear(work, "r");
            Path stale = src.resolve(".hg/store/hg4j-stream-stale");
            Files.createDirectories(stale);
            Files.writeString(stale.resolve(".alive"), "");
            Files.writeString(work.resolve("shim.c"), SHIM);
            DockerEnv.ok(DockerEnv.run(120, "gcc", "-shared", "-fPIC", "-o", work.resolve("shim.so").toString(),
                    work.resolve("shim.c").toString(), "-ldl"));
            List<String> opts = new ArrayList<>(DockerEnv.cpMount());
            opts.addAll(List.of("-v", work.resolve("shim.so") + ":/shim.so:ro", "-v", src + ":/seed:ro"));
            try (DockerEnv.Box box = new DockerEnv.Box(DockerEnv.JRE, opts, "sh", "-c",
                    "cp -r /seed /tmp/r && LD_PRELOAD=/shim.so exec " + DockerEnv.probe("serve /tmp/r 8000"))) {
                box.await("READY");
                String url = "http://" + box.ip() + ":8000/";
                DockerEnv.Run stream = DockerEnv.hg(work, "clone", "-U", "--stream", url, work.resolve("s").toString());
                System.out.println("NOLOCK stream: rc=" + stream.code() + " " + stream.all());
                System.out.println("NOLOCK server log:\n" + box.logs().lines().filter(l -> !l.startsWith("\tat ")).limit(30)
                        .reduce("", (a, b) -> a + b + "\n"));
                assertThat(box.logs()).contains("SHIM-ENOLCK");
                assertThat(stream.code()).as(stream.all() + box.logs()).isZero();
                EnvRepos.hg(work, "-R", work.resolve("s").toString(), "verify", "-q");
                assertThat(box.sh("ls /tmp/r/.hg/store")).contains("hg4j-stream-stale");
                assertThat(box.sh("ls -d /tmp/r/.hg/store/hg4j-stream-* | wc -l").strip()).isEqualTo("1");
                Path pulled = work.resolve("p");
                EnvRepos.hg(work, "clone", "--pull", url, pulled.toString());
                EnvRepos.commit(work, pulled, "c", 10, 3);
                DockerEnv.Run push = DockerEnv.hg(work, "-R", pulled.toString(), "push", url);
                assertThat(push.code()).as(push.all() + box.logs()).isZero();
                assertThat(box.sh("ls /tmp/r/.hg/store")).contains("hg4j-stream-stale").doesNotContain("journal").doesNotContain("lock");
                assertThat(box.sh("ls /tmp/r/.hg")).doesNotContain("push-recv");
                assertThat(box.sh("ls -d /tmp/r/.hg/store/hg4j-stream-* | wc -l").strip()).isEqualTo("1");
            }
        } finally {
            DockerEnv.delete(work);
        }
    }
}
