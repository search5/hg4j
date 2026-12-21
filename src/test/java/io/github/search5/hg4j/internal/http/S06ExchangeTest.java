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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.ssh.SshBridge;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Exchange in which a real hg client (standard 7.2) connects to our server (S06 section 11 tests): over HTTP and over SSH, each with {@code --debug --traceback}, the client runs
 * clone, pull (receiving another client's push), push and identify; the test checks that the client output has no errors, warnings or tracebacks and that the server state is correct.
 * User resolution (HTTP) and post-event Java hooks are verified as well.
 */
class S06ExchangeTest {
    private static S06Scenes.Run hg(Path dir, Path cwd, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--debug", "--traceback", "--config", "format.use-persistent-nodemap=false", "--config",
                "storage.revlog.persistent-nodemap.slow-path=allow"));
        a.addAll(List.of(args));
        return S06Scenes.hg(S06Scenes.HG, dir, cwd, a, 180);
    }

    private static void clean(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
        String all = r.out() + r.err();
        assertThat(all).as(what).doesNotContain("Traceback").doesNotContain("abort:").doesNotContain("warning:");
    }

    private static void commit(Path dir, Path clone, String name, String date) throws Exception {
        Files.writeString(clone.resolve(name), name + "\n");
        clean(hg(dir, clone, "-R", clone.toString(), "commit", "-Am", name, "-d", date, "-q"), "commit " + name);
    }

    private void exchange(boolean http) throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path repo = S06Scenes.unpack(Map.of("repo", "W1-linear", "hgrc", ServerFixture.BASE_RC), S06Scenes.repos());
        Path dir = repo.getParent();
        AtomicInteger pushed = new AtomicInteger();
        HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().onPostChangegroup(c -> pushed.addAndGet(c.nodes().size())).build())
                .build();
        try (Hg hg = Hg.open(repo)) {
            AutoCloseable server;
            String url;
            List<String> cfg = new ArrayList<>();
            if (http) {
                MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(hg, policy).enforceWebPermissions(true)
                        .remoteUser(r -> "alice").build().service(req, res));
                server = c;
                url = "http://127.0.0.1:" + c.port() + "/";
            } else {
                SshBridge b = new SshBridge(hg, Map.of(), dir, true, policy);
                server = b;
                url = "ssh://u@h/repo";
                cfg.addAll(List.of("--config", "ui.ssh=" + b.uiSsh(), "--config", "ui.remotecmd=hg"));
            }
            try {
                Path one = dir.resolve("one");
                Path two = dir.resolve("two");
                List<String> cl = new ArrayList<>(List.of("clone", url, one.toString()));
                cl.addAll(cfg);
                S06Scenes.Run r = hg(dir, dir, cl.toArray(String[]::new));
                clean(r, "clone");
                assertThat(r.out() + r.err()).contains("added 5 changesets");
                cl = new ArrayList<>(List.of("clone", url, two.toString()));
                cl.addAll(cfg);
                clean(hg(dir, dir, cl.toArray(String[]::new)), "second clone");
                commit(dir, one, "new1", "0 0");
                List<String> push = new ArrayList<>(List.of("-R", one.toString(), "push", "-f", url));
                push.addAll(cfg);
                r = hg(dir, one, push.toArray(String[]::new));
                assertThat(r.code()).as(r.out() + r.err()).isZero();
                assertThat(r.out() + r.err()).contains("added 1 changesets with 1 changes to 1 files").doesNotContain("Traceback");
                assertThat(pushed.get()).as("사후 Java 훅").isEqualTo(1);
                List<String> pull = new ArrayList<>(List.of("-R", two.toString(), "pull", url));
                pull.addAll(cfg);
                r = hg(dir, two, pull.toArray(String[]::new));
                clean(r, "pull");
                assertThat(r.out() + r.err()).contains("added 1 changesets with 1 changes to 1 files");
                List<String> id = new ArrayList<>(List.of("identify", url));
                id.addAll(cfg);
                r = hg(dir, dir, id.toArray(String[]::new));
                clean(r, "identify");
                List<String> inc = new ArrayList<>(List.of("-R", one.toString(), "incoming", url));
                inc.addAll(cfg);
                assertThat(hg(dir, one, inc.toArray(String[]::new)).out()).contains("no changes found");
                S06Scenes.Run log = S06Scenes.hg(S06Scenes.HG, dir, null, List.of("-R", repo.toString(), "log", "-T", "{desc} "), 60);
                assertThat(log.out()).contains("new1");
            } finally {
                server.close();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void realHgClientsExchangeOverHttp() throws Exception {
        exchange(true);
    }

    @Test
    void realHgClientsExchangeOverSsh() throws Exception {
        exchange(false);
    }
}
