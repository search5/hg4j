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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * SSH push 를 받는 서버(hg 7.2 {@code serve --stdio} 와 견줌)와 로컬 경로 pull(hg 7.2 {@code pull} 과 견줌)의 셸 훅이 받는 환경
 * ({@code HG_*}), 그리고 pull 에서 {@code --config} 에 해당하는 설정 덮어쓰기의 효과.
 */
class PushPullHookEnvHgTest {
    private static final List<String> HOOKS = List.of("prelistkeys", "listkeys", "preoutgoing", "outgoing", "pretxnopen", "prechangegroup",
            "pretxnchangegroup", "pretxnclose", "changegroup", "incoming", "txnclose", "prepushkey", "pushkey",
            "pretxnclose-bookmark", "txnclose-bookmark", "pretxnclose-phase", "txnclose-phase");

    private static void hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
    }

    private static String script(String hook, Path log) {
        return "{ printf '%s' " + hook + "; env | LC_ALL=C grep '^HG_' | LC_ALL=C sort | tr '\\n' ' '; echo; } >> " + log;
    }

    private static Path server(Path work, String name) throws Exception {
        Path r = work.resolve(name);
        hg(work, "init", r.toString());
        StringBuilder rc = new StringBuilder("[phases]\npublish = True\n[hooks]\n");
        for (String h : HOOKS) {
            rc.append(h).append(".t = ").append(script(h, work.resolve(name + ".log"))).append('\n');
        }
        // 덮어쓰기 대상: 하나는 다른 명령으로 바꾸고 하나는 빈 값으로 끈다
        rc.append("incoming.o = echo hgrc >> ").append(work.resolve(name + ".log")).append('\n');
        rc.append("changegroup.o = echo hgrc >> ").append(work.resolve(name + ".log")).append('\n');
        Files.writeString(r.resolve(".hg/hgrc"), rc);
        return r;
    }

    private static List<String> normalized(Path log, Path repo) throws Exception {
        List<String> out = new ArrayList<>();
        for (String l : Files.readString(log, StandardCharsets.ISO_8859_1).split("\n")) {
            out.add(l.replace(repo.toString(), "REPO").replaceAll("HG_TXNID=TXN:[0-9a-f]+", "HG_TXNID=*")
                    .replaceAll("HG_URL=(remote:ssh|serve)[^ ]*", "HG_URL=$1"));
        }
        return out;
    }

    @Test
    void SSH_push_와_로컬_pull_의_훅_환경과_설정_덮어쓰기가_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("hookenv");
        try {
            Path real = server(work, "real");
            Path mine = server(work, "ours");
            Path client = work.resolve("client");
            hg(work, "init", client.toString());
            for (String f : List.of("a", "b")) {
                Files.writeString(client.resolve(f), f + "\n");
                hg(client, "-R", client.toString(), "ci", "-qAm", f, "-u", "t", "-d", "1 0");
            }
            hg(client, "-R", client.toString(), "bookmark", "bk");
            Path ssh = work.resolve("ssh.sh");
            Files.writeString(ssh, "#!/bin/sh\nulimit -v 4000000\nexec /usr/bin/hg -R " + real + " serve --stdio\n");
            Files.setPosixFilePermissions(ssh, PosixFilePermissions.fromString("rwx------"));
            Path realCopy = work.resolve("client2");
            hg(work, "clone", "-q", client.toString(), realCopy.toString());
            hg(realCopy, "-R", realCopy.toString(), "bookmark", "bk");
            hg(client, "-R", client.toString(), "push", "-q", "-B", "bk", "--config", "ui.ssh=" + ssh, "ssh://u@h/repo");

            OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg server = Hg.open(mine, opts);
                    SshBridge b = new SshBridge(server, Map.of(), work, true, HgServerPolicy.defaults())) {
                hg(realCopy, "-R", realCopy.toString(), "push", "-q", "-B", "bk", "--config", "ui.ssh=" + b.uiSsh(),
                        "--config", "ui.remotecmd=hg", "ssh://u@h/repo");
            }
            assertThat(Files.readString(work.resolve("real.log"))).contains("pretxnchangegroupHG_", "incomingHG_", "pushkeyHG_");
            assertThat(String.join("\n", normalized(work.resolve("ours.log"), mine)))
                    .isEqualTo(String.join("\n", normalized(work.resolve("real.log"), real)));

            // pull: 받는 쪽의 훅 환경과 --config 덮어쓰기(하나는 다른 명령으로 바꾸고 하나는 빈 값으로 끈다)
            Path realDst = server(work, "realdst");
            Path ourDst = server(work, "oursdst");
            hg(realDst, "-R", realDst.toString(), "pull", "-q", "--config",
                    "hooks.incoming.o=echo over >> " + work.resolve("realdst.log"), "--config", "hooks.changegroup.o=", client.toString());
            OpenOptions over = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                    .configOverride("hooks", "incoming.o", "echo over >> " + work.resolve("oursdst.log"))
                    .configOverride("hooks", "changegroup.o", "")
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build());
            try (Hg dst = Hg.open(ourDst, over)) {
                dst.pull().setSource(client.toString()).call();
            }
            assertThat(Files.readString(work.resolve("realdst.log"))).contains("changegroupHG_", "over").doesNotContain("hgrc");
            assertThat(String.join("\n", normalized(work.resolve("oursdst.log"), ourDst).stream().map(l -> l.replace(client.toString(), "SRC")).toList()))
                    .isEqualTo(String.join("\n", normalized(work.resolve("realdst.log"), realDst).stream().map(l -> l.replace(client.toString(), "SRC")).toList()));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * 11701: 게시하지 않는 저장소와 훅이 거절하는 push 의 훅 차례와 환경, 훅의 작업 폴더와
     * {@code HG_*} 변수가 hg 와 같다. obsolete marker 는 이 서버가 받지 않으므로(S07 R-52) 견줄 장면이 없다.
     */
    @Test
    void 게시하지_않는_저장소와_거절의_훅_환경과_작업_폴더가_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("hookenv2");
        try {
            for (String scene : List.of("draft", "abort")) {
                Path dir = Files.createDirectory(work.resolve(scene));
                Path real = server(dir, "real");
                Path mine = server(dir, "ours");
                for (Path r : List.of(real, mine)) {
                    String extra = "[phases]\npublish = False\n[experimental]\nevolution = all\n[hooks]\n"
                            + "pretxnclose.w = echo cwd=$(pwd) >> " + dir.resolve(r.getFileName() + ".log") + "\n"
                            + (scene.equals("abort") ? "pretxnchangegroup.z = false\n" : "");
                    Files.writeString(r.resolve(".hg/hgrc"), extra, java.nio.file.StandardOpenOption.APPEND);
                }
                Path client = dir.resolve("client");
                hg(dir, "init", client.toString());
                Files.writeString(client.resolve("a"), "a\n");
                hg(client, "ci", "-qAm", "a", "-u", "t", "-d", "1 0");
                Path client2 = dir.resolve("client2");
                // 두 서버에 같은 클라이언트 상태에서 올린다(push 는 클라이언트의 phase 를 바꾸므로 사본)
                copyTree(client, client2);
                Path ssh = dir.resolve("ssh.sh");
                Files.writeString(ssh, "#!/bin/sh\nulimit -v 4000000\nexec /usr/bin/hg -R " + real + " serve --stdio\n");
                Files.setPosixFilePermissions(ssh, PosixFilePermissions.fromString("rwx------"));
                TestHg.Out a = TestHg.run(client, "--config", "experimental.evolution=all", "push", "-f", "--config", "ui.ssh=" + ssh,
                        "ssh://u@h/repo");
                OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                        .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
                TestHg.Out b;
                try (Hg server = Hg.open(mine, opts);
                        SshBridge bridge = new SshBridge(server, Map.of(), dir, true, HgServerPolicy.defaults())) {
                    b = TestHg.run(client2, "--config", "experimental.evolution=all", "push", "-f", "--config", "ui.ssh=" + bridge.uiSsh(),
                            "--config", "ui.remotecmd=hg", "ssh://u@h/repo");
                }
                assertThat(b.rc()).as(scene + ": " + a.out() + " / " + b.out()).isEqualTo(a.rc());
                assertThat(a.rc() == 0).as(scene + ": " + a.out()).isEqualTo(!scene.equals("abort"));
                String want = String.join("\n", normalized(dir.resolve("real.log"), real));
                assertThat(want).as(scene).contains("pretxnchangegroupHG_");
                assertThat(String.join("\n", normalized(dir.resolve("ours.log"), mine))).as(scene).isEqualTo(want);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void copyTree(Path from, Path to) throws Exception {
        try (var walk = Files.walk(from)) {
            for (Path p : walk.toList()) {
                Files.copy(p, to.resolve(from.relativize(p).toString()), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }
}
