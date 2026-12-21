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
 * 실제 ENOSPC. 우리 HTTP 서버의 저장소를 작은 tmpfs 에 두고 호스트 hg 7.2 가 그보다 큰 push 를 한다.
 * push 는 실패하고, 저장소는 그대로이며 남는 임시 파일이 없고, 서버는 계속 살아 작은 push 를 받아야 한다.
 */
@Tag("serial")
class NoSpaceDockerTest {
    private static final String LIST = "cd /small/r && find . -type f | grep -v -e '^./.hg/cache' -e '^./.hg/wcache' | sort | xargs md5sum";

    private void scene(String size, int pushBytes) throws Exception {
        scene(size, pushBytes, "");
    }

    private void scene(String size, int pushBytes, String config) throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("nospace");
        try {
            Path src = EnvRepos.linear(work, "src");
            Path base = work.resolve("base");
            List<String> clone = new ArrayList<>(List.of("clone", "-U"));
            if (!config.isEmpty()) {
                clone.addAll(List.of("--pull", "--config", config, "--config", "storage.revlog.persistent-nodemap.slow-path=allow"));
            }
            clone.addAll(List.of(src.toString(), base.toString()));
            boolean lfs = config.startsWith("extensions.lfs");
            if (lfs) {
                clone = new ArrayList<>(List.of("clone", "-U", src.toString(), base.toString()));
            }
            EnvRepos.hg(work, clone.toArray(String[]::new));
            if (lfs) {
                for (Path repo : List.of(src, base)) {
                    java.nio.file.Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = all()\n",
                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                }
            }
            EnvRepos.commit(work, src, "big", pushBytes, 9);
            List<String> opts = new ArrayList<>(DockerEnv.cpMount());
            opts.addAll(List.of("--tmpfs", "/small:size=" + size + ",mode=1777", "-v", base + ":/base:ro"));
            try (DockerEnv.Box box = new DockerEnv.Box(DockerEnv.JRE, opts)) {
                box.sh("cp -r /base /small/r");
                DockerEnv.ok(DockerEnv.docker("exec", "-d", box.name, "sh", "-c",
                        DockerEnv.probe("serve /small/r 8000") + " > /tmp/log 2>&1"));
                for (int i = 0; i < 300 && box.exec(null, "grep -q READY /tmp/log").code() != 0; i++) {
                    Thread.sleep(200);
                }
                String url = "http://" + box.ip() + ":8000/";
                String before = box.sh(LIST);
                DockerEnv.Run push = DockerEnv.hg(work, "-R", src.toString(), "push", url);
                System.out.println("ENOSPC " + size + " push=" + pushBytes + ": rc=" + push.code() + " " + push.all()
                        + "\n server log: " + box.sh("grep -i -e space -e Exception /tmp/log | head -5 || true"));
                assertThat(push.code()).isNotZero();
                assertThat(box.sh(LIST)).isEqualTo(before);
                assertThat(box.sh("ls /small/r/.hg /small/r/.hg/store")).doesNotContain("journal").doesNotContain(".tmp")
                        .doesNotContain("lock");
                Path small = work.resolve("small");
                DockerEnv.Run again = lfs
                        ? DockerEnv.hg(work, "clone", "--config", "extensions.lfs=", url, small.toString())
                        : DockerEnv.hg(work, "clone", url, small.toString());
                assertThat(again.code()).as(again.all() + box.sh("grep -v '^.at ' /tmp/log | tail -30; ls -la /small /small/r/.hg/store; df /small")).isZero();
                EnvRepos.commit(work, small, "tiny", 10, 3);
                EnvRepos.hg(work, "-R", small.toString(), "push", url);
                assertThat(box.sh("ls /small/r/.hg/store/data")).contains("tiny.i");
            }
        } finally {
            DockerEnv.delete(work);
        }
    }

    @Test
    void spoolingTheRequestRunsOutOfSpace() throws Exception {
        scene("1m", 3 * 1024 * 1024);
    }

    @Test
    void applyingTheChangegroupRunsOutOfSpace() throws Exception {
        // 받은 몸통은 들어가지만(약 3 MiB) 저장소에 쓰면 모자란다
        scene("4m", 3 * 1024 * 1024);
    }

    /** 566번 12303: persistent-nodemap 저장소의 적용 중 가득 참. */
    @Test
    void applyingIntoANodemapRepositoryRunsOutOfSpace() throws Exception {
        scene("4m", 3 * 1024 * 1024, "format.use-persistent-nodemap=yes");
    }

    /** 566번 12303: LFS 객체 올리기 중 가득 참. */
    @Test
    void uploadingAnLfsObjectRunsOutOfSpace() throws Exception {
        scene("1m", 3 * 1024 * 1024, "extensions.lfs=");
    }

    /** LFS 객체를 올리다 디스크가 차면 push 는 실패하고 객체, 임시 파일이 남지 않는다. */
    @Test
    void pushingAnLfsObjectOverHttpRunsOutOfSpace() throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("nospace-lfs");
        try {
            Path src = EnvRepos.linear(work, "src");
            Path base = work.resolve("base");
            EnvRepos.hg(work, "clone", "-U", src.toString(), base.toString());
            Files.writeString(base.resolve(".hg/hgrc"), "[extensions]\nlfs =\n");
            Files.writeString(src.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = all()\n");
            EnvRepos.commit(work, src, "big", 3 * 1024 * 1024, 9);
            List<String> opts = new ArrayList<>(DockerEnv.cpMount());
            opts.addAll(List.of("--tmpfs", "/small:size=1m,mode=1777", "-v", base + ":/base:ro"));
            try (DockerEnv.Box box = new DockerEnv.Box(DockerEnv.JRE, opts)) {
                box.sh("cp -r /base /small/r");
                DockerEnv.ok(DockerEnv.docker("exec", "-d", box.name, "sh", "-c",
                        DockerEnv.probe("serve /small/r 8000") + " > /tmp/log 2>&1"));
                for (int i = 0; i < 300 && box.exec(null, "grep -q READY /tmp/log").code() != 0; i++) {
                    Thread.sleep(200);
                }
                String before = box.sh(LIST);
                DockerEnv.Run push = DockerEnv.hg(work, "-R", src.toString(), "push", "http://" + box.ip() + ":8000/");
                System.out.println("ENOSPC LFS: rc=" + push.code() + " " + push.all());
                assertThat(push.code()).isNotZero();
                assertThat(box.sh(LIST)).isEqualTo(before);
                assertThat(box.sh("find /small/r/.hg -name '*.tmp' -o -name journal -o -name '*lock'")).isBlank();
            }
        } finally {
            DockerEnv.delete(work);
        }
    }

    /** 원격 pull 로 받다가, 그리고 persistent-nodemap 과 marker 를 싣는 push 를 받다가 디스크가 찬다. */
    @Test
    void remotePullAndAPushWithNodemapAndMarkersRunOutOfSpace() throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("nospace-pull");
        try {
            String rc = "[format]\nuse-persistent-nodemap = yes\n[storage]\nrevlog.persistent-nodemap.slow-path = allow\n"
                    + "[experimental]\nevolution = all\n";
            Path src = work.resolve("src");
            EnvRepos.hg(work, "init", "--config", "format.use-persistent-nodemap=yes", "--config",
                    "storage.revlog.persistent-nodemap.slow-path=allow", src.toString());
            Files.writeString(src.resolve(".hg/hgrc"), rc);
            EnvRepos.commit(work, src, "a", 100, 1);
            Path base = work.resolve("base");
            EnvRepos.hg(work, "clone", "-U", "--pull", "--config", "format.use-persistent-nodemap=yes", "--config",
                    "storage.revlog.persistent-nodemap.slow-path=allow", src.toString(), base.toString());
            Files.writeString(base.resolve(".hg/hgrc"), rc);
            EnvRepos.commit(work, src, "big", 3 * 1024 * 1024, 9);
            EnvRepos.hg(work, "-R", src.toString(), "commit", "--amend", "-m", "amended", "-u", "t");
            List<String> opts = new ArrayList<>(DockerEnv.cpMount());
            opts.addAll(List.of("--tmpfs", "/small:size=4m,mode=1777", "-v", base + ":/base:ro", "-v", src + ":/src:ro"));
            try (DockerEnv.Box box = new DockerEnv.Box(DockerEnv.JRE, opts)) {
                box.sh("cp -r /base /small/r && cp -r /src /tmp/src");
                DockerEnv.ok(DockerEnv.docker("exec", "-d", box.name, "sh", "-c",
                        DockerEnv.probe("serve /tmp/src 8001") + " > /tmp/srclog 2>&1"));
                DockerEnv.ok(DockerEnv.docker("exec", "-d", box.name, "sh", "-c",
                        DockerEnv.probe("serve /small/r 8000") + " > /tmp/log 2>&1"));
                for (int i = 0; i < 300 && box.exec(null, "grep -q READY /tmp/log && grep -q READY /tmp/srclog").code() != 0; i++) {
                    Thread.sleep(200);
                }
                String before = box.sh(LIST);
                String pull = box.sh(DockerEnv.probe("pull /small/r http://127.0.0.1:8001/"));
                System.out.println("ENOSPC pull: " + pull);
                assertThat(pull).contains("pull: ").doesNotContain("pull: OK");
                assertThat(box.sh(LIST)).isEqualTo(before);
                assertThat(box.sh("find /small/r/.hg -name '*.tmp' -o -name journal -o -name '*lock'")).isBlank();
                DockerEnv.Run push = DockerEnv.hg(work, "-R", src.toString(), "push", "-f", "http://" + box.ip() + ":8000/");
                System.out.println("ENOSPC nodemap push: rc=" + push.code() + " " + push.all());
                assertThat(push.code()).isNotZero();
                assertThat(box.sh(LIST)).isEqualTo(before);
                assertThat(box.sh("find /small/r/.hg -name '*.tmp' -o -name journal -o -name '*lock'")).isBlank();
            }
        } finally {
            DockerEnv.delete(work);
        }
    }

    @Test
    void uploadingALargefileRunsOutOfSpace() throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("nospace-lf");
        try {
            Path src = EnvRepos.linear(work, "src");
            Path base = work.resolve("base");
            EnvRepos.hg(work, "clone", "-U", src.toString(), base.toString());
            Files.writeString(base.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n");
            Files.writeString(src.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\nusercache = " + work.resolve("cache") + "\n");
            byte[] big = new byte[3 * 1024 * 1024];
            new java.util.Random(9).nextBytes(big);
            Files.write(src.resolve("big"), big);
            EnvRepos.hg(work, "-R", src.toString(), "add", "--large", src.resolve("big").toString());
            EnvRepos.hg(work, "-R", src.toString(), "commit", "-m", "big", "-u", "t");
            List<String> opts = new ArrayList<>(DockerEnv.cpMount());
            opts.addAll(List.of("--tmpfs", "/small:size=1m,mode=1777", "-v", base + ":/base:ro"));
            try (DockerEnv.Box box = new DockerEnv.Box(DockerEnv.JRE, opts)) {
                box.sh("cp -r /base /small/r");
                DockerEnv.ok(DockerEnv.docker("exec", "-d", box.name, "sh", "-c",
                        DockerEnv.probe("serve /small/r 8000") + " > /tmp/log 2>&1"));
                for (int i = 0; i < 300 && box.exec(null, "grep -q READY /tmp/log").code() != 0; i++) {
                    Thread.sleep(200);
                }
                String before = box.sh(LIST);
                DockerEnv.Run push = DockerEnv.hg(work, "-R", src.toString(), "push", "http://" + box.ip() + ":8000/");
                System.out.println("ENOSPC largefile: rc=" + push.code() + " " + push.all());
                assertThat(push.code()).isNotZero();
                assertThat(box.sh(LIST)).isEqualTo(before);
                assertThat(box.sh("find /small/r/.hg -name '*.tmp' -o -name journal -o -name '*lock'")).isBlank();
            }
        } finally {
            DockerEnv.delete(work);
        }
    }
}
