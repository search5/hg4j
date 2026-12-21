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
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Exchange test (S16 E-1, E-6): a real hg client (standard 7.2, or the Rust build selected with the environment variable {@code S09_HG=<hg executable>}) pushes a changeset containing non-UTF-8 file names and UTF-8 bookmark names to
 * our server (HTTP: {@code MiniContainer}, SSH: {@code SshBridge}) and fetches it back with clone and pull. The file listings of the server repository and of
 * the received repository are identical down to the bytes and pass a real hg {@code verify}. Non-UTF-8 bookmark names are not covered here because the hg client cannot send them
 * (it refuses with {@code decoding near}); that path is covered by {@code NonUtf8BookmarkNamesBundle2Test}.
 */
class NonUtf8NamesClientExchangeTest {
    private static final String SERVER_RC = "[web]\nallow-push = *\npush_ssl = false\n[format]\nuse-persistent-nodemap = false\n"
            + "[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";

    private static S06Scenes.Run hg(Path home, Path cwd, List<String> extra, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--traceback", "--encoding", "utf-8", "--config", "format.use-persistent-nodemap=false", "--config",
                "storage.revlog.persistent-nodemap.slow-path=allow"));
        a.addAll(extra);
        a.addAll(Arrays.asList(args));
        return S06Scenes.hg(System.getenv("S09_HG") != null ? System.getenv("S09_HG") : S06Scenes.HG, home, cwd, a, 300);
    }

    private static S06Scenes.Run ok(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
        assertThat(r.out() + r.err()).as(what).doesNotContain("Traceback").doesNotContain("abort:");
        return r;
    }

    /** Creates files with byte names through Python (Java arguments cannot carry non-UTF-8 bytes). */
    private static void writeRaw(Path dir, String hexName, String content) throws Exception {
        Process p = new ProcessBuilder("python3", "-I", "-c",
                "import os,sys; d=os.fsencode(sys.argv[1]); n=bytes.fromhex(sys.argv[2]); open(os.path.join(d,n),'wb').write(sys.argv[3].encode())",
                dir.toString(), hexName, content).redirectErrorStream(true).start();
        assertThat(p.waitFor()).as(new String(p.getInputStream().readAllBytes())).isZero();
    }

    private static String files(Path repo, int rev) throws Exception {
        S06Scenes.Run r = S06Scenes.hg(S06Scenes.HG, repo.getParent(), null,
                List.of("-R", repo.toString(), "log", "-r", String.valueOf(rev), "-T", "{join(files, '|')|hex}"), 60);
        return r.out().trim();
    }

    private static void roundTrip(boolean overHttp) throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("nu8ex-");
        try {
            Path srv = work.resolve("srv");
            ok(S06Scenes.hg(S06Scenes.HG, work, null, List.of("--config", "format.use-persistent-nodemap=false", "init", srv.toString()), 60), "init");
            Files.writeString(srv.resolve(".hg/hgrc"), SERVER_RC);
            Path home = Files.createDirectories(work.resolve("home"));
            HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().build()).build();
            try (Hg server = Hg.open(srv)) {
                MiniContainer c = overHttp ? new MiniContainer((req, res) -> HgHttpServer.builder(server, policy).enforceWebPermissions(true)
                        .remoteUser(r -> "alice").build().service(req, res)) : null;
                SshBridge b = overHttp ? null : new SshBridge(server, java.util.Map.of(), work, true, policy);
                try {
                    String url = overHttp ? "http://127.0.0.1:" + c.port() + "/" : "ssh://u@h/repo";
                    List<String> cfg = overHttp ? List.of() : List.of("--config", "ui.ssh=" + b.uiSsh(), "--config", "ui.remotecmd=hg");
                    Path a = work.resolve("a");
                    ok(hg(home, work, cfg, "init", a.toString()), "init a");
                    writeRaw(a, "ff61", "ff\n"); // 0xff 'a'
                    writeRaw(a, "64c328", "bad\n"); // 'd' 0xc3 '('
                    Files.writeString(a.resolve("lé.t"), "utf\n");
                    ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-A", "-m", "one", "-u", "t"), "commit");
                    ok(hg(home, a, cfg, "-R", a.toString(), "bookmark", "néw"), "bookmark");
                    ok(hg(home, a, cfg, "-R", a.toString(), "push", "-B", "néw", url), "push");
                    String want = files(a, 0);
                    assertThat(want).contains("ff61");
                    assertThat(files(srv, 0)).as("서버에 놓인 파일 목록").isEqualTo(want);
                    assertThat(Files.readAllBytes(srv.resolve(".hg/bookmarks"))).asString(java.nio.charset.StandardCharsets.UTF_8).endsWith(" néw\n");

                    Path d = work.resolve("d");
                    ok(hg(home, work, cfg, "clone", url, d.toString()), "clone");
                    assertThat(files(d, 0)).as("clone 으로 받은 파일 목록").isEqualTo(want);
                    writeRaw(a, "ff61", "ff2\n");
                    ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "two", "-u", "t"), "commit two");
                    ok(hg(home, a, cfg, "-R", a.toString(), "push", url), "push two");
                    ok(hg(home, d, cfg, "-R", d.toString(), "pull", url), "pull");
                    assertThat(files(d, 1)).isEqualTo(files(a, 1)).isEqualTo("ff61");
                } finally {
                    if (c != null) {
                        c.close();
                    }
                    if (b != null) {
                        b.close();
                    }
                }
            }
            for (String repo : List.of("srv", "d")) {
                S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, home, null, List.of("-R", work.resolve(repo).toString(), "verify", "-q"), 120);
                assertThat(v.code()).as(repo + " " + v.out() + v.err()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void nonUtf8FileNamesPushAndPullOverHttp() throws Exception {
        roundTrip(true);
    }

    @Test
    void nonUtf8FileNamesPushAndPullOverSsh() throws Exception {
        roundTrip(false);
    }
}
