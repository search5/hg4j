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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.http.ServerFixture;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Fills the S03 test gaps: H-19 (hook output of an SSH push without an error channel), J-2 (pushkey inside a batch, and
 * the phase), J-12 (a push of bookmarks only).
 */
class GaptSshHookRulesTest {
    private static TestHg.Out hg(Path cwd, String... args) throws Exception {
        return TestHg.run(cwd, args);
    }

    private static void must(Path cwd, String... args) throws Exception {
        TestHg.Out o = hg(cwd, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static Path serverAndClient(Path work) throws Exception {
        Path srv = work.resolve("server");
        must(work, "init", srv.toString());
        Files.writeString(srv.resolve("a"), "a\n");
        must(srv, "-R", srv.toString(), "--cwd", srv.toString(), "commit", "-Aqm", "a", "-u", "t");
        must(work, "clone", "-q", srv.toString(), work.resolve("client").toString());
        return srv;
    }

    @Test
    void H19_오류_채널이_없는_SSH_의_bundle2_push_는_훅_출력을_output_파트에_담는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("gapt-h19");
        try {
            Path srv = serverAndClient(work);
            Files.writeString(srv.resolve(".hg/hgrc"), "[web]\nallow-push = *\n[hooks]\nprechangegroup = echo HOOKLINE-19\n");
            Path cli = work.resolve("client");
            Files.writeString(cli.resolve("b"), "b\n");
            must(cli, "-R", cli.toString(), "--cwd", cli.toString(), "commit", "-Aqm", "b", "-u", "t");
            try (Hg h = Hg.open(srv); SshBridge ssh = new SshBridge(h, Map.of(), work, false, HgServerPolicy.defaults())) {
                TestHg.Out o = hg(cli, "-R", cli.toString(), "push", "--config", "ui.ssh=" + ssh.uiSsh(), "ssh://u@host/repo");
                assertThat(o.rc()).as(o.out()).isZero();
                assertThat(o.out()).contains("remote: HOOKLINE-19");
                assertThat(ssh.failures).isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void J12_preChangegroup_거절은_bookmark_만_바꾸는_push_도_막는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("gapt-j12");
        try {
            Path srv = serverAndClient(work);
            Files.writeString(srv.resolve(".hg/hgrc"), "[web]\nallow-push = *\n");
            Path cli = work.resolve("client");
            must(cli, "-R", cli.toString(), "bookmark", "-r", "0", "mark");
            AtomicInteger calls = new AtomicInteger();
            HgServerPolicy deny = HgServerPolicy.builder().hooks(HgHooks.builder().onPreChangegroup(c -> {
                calls.incrementAndGet();
                return false;
            }).build()).build();
            try (Hg h = Hg.open(srv); SshBridge ssh = new SshBridge(h, Map.of(), work, true, deny)) {
                TestHg.Out o = hg(cli, "-R", cli.toString(), "push", "-B", "mark", "--config", "ui.ssh=" + ssh.uiSsh(), "ssh://u@host/repo");
                assertThat(o.rc()).as(o.out()).isNotZero();
            }
            assertThat(calls.get()).isEqualTo(1);
            assertThat(Files.exists(srv.resolve(".hg/bookmarks"))).isFalse();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void J2_batch_안의_pushkey_도_bookmark_와_phase_갱신마다_prePushkey_를_한_번_부른다() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            String node = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
            List<String> seen = new CopyOnWriteArrayList<>();
            HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().onPrePushkey(c -> {
                seen.add(c.env().get("HG_NAMESPACE") + " " + c.env().get("HG_KEY"));
                return true;
            }).build()).build();
            String cmds = "pushkey namespace=bookmarks,key=k1,old=,new=" + node + ";pushkey namespace=bookmarks,key=k2,old=,new=" + node
                    + ";pushkey namespace=phases,key=" + node + ",old=1,new=0";
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            HgSshServer.builder(fx.hg, policy).build().handle(new ByteArrayInputStream(
                    ("batch\n* 0\ncmds " + cmds.length() + "\n" + cmds).getBytes(StandardCharsets.ISO_8859_1)), out, null, false);
            assertThat(seen).containsExactly("bookmarks k1", "bookmarks k2", "phases " + node);
        }
    }
}
