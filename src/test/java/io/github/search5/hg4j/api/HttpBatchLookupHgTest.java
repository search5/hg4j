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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.http.MiniContainer;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S05 W-38 and W-14, S11 R-5a: compares with {@code hg serve} the empty entries of {@code batch} and the answers of {@code lookup}
 * (including an {@code x} prefix that names a hidden revision) when they go through the HTTP transport layer.
 */
@Tag("serial")
class HttpBatchLookupHgTest {

    private static void hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
    }

    private static String get(HttpClient client, int port, String cmd, String args, String method) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/?cmd=" + cmd)).method(method, HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(60))
                .header("X-HgArg-1", args).header("Vary", "X-HgArg-1").header("Accept", "application/mercurial-0.1").build();
        HttpResponse<byte[]> res = client.send(r, HttpResponse.BodyHandlers.ofByteArray());
        return res.statusCode() + " " + new String(res.body(), StandardCharsets.ISO_8859_1).replace("\n", "\\n");
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    @Test
    void batch_의_빈_항목과_lookup_의_HTTP_답이_hg_serve_와_같다(@TempDir Path work) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path dir = Files.createDirectory(work.resolve("r"));
        hg(dir, "init", ".");
        for (int i = 0; i < 3; i++) {
            Files.writeString(dir.resolve("f" + i), i + "\n");
            hg(dir, "commit", "-A", "-m", "f" + i, "-u", "t", "-d", "0 0");
        }
        String shown = TestHg.run(dir, "log", "-r", "1", "-T", "{node}").out().trim();
        String gone = TestHg.run(dir, "log", "-r", "2", "-T", "{node}").out().trim();
        hg(dir, "update", "-q", "-r", "1");
        hg(dir, "--config", "experimental.evolution.createmarkers=true", "debugobsolete", gone);
        List<String[]> requests = new ArrayList<>();
        for (String cmds : new String[] {"", ";", ";heads ", "heads ;", "heads ;;heads ", "heads ", "heads ; ;heads "}) {
            requests.add(new String[] {"batch", "cmds=" + enc(cmds)});
        }
        for (String key : new String[] {shown, gone, gone.substring(0, 12), "x" + shown.substring(0, 12), "x" + gone.substring(0, 12),
                "x" + gone, "x000000", "xg", "2", "tip", "nosuch"}) {
            requests.add(new String[] {"lookup", "key=" + enc(key)});
        }
        List<String> diffs = new ArrayList<>();
        try (Hg h = Hg.open(dir, OpenOptions.defaults()); HttpClient client = HttpClient.newHttpClient()) {
            HgHttpServer server = HgHttpServer.builder(h, HgServerPolicy.defaults()).enforceWebPermissions(false).allowAnonymousPush(true)
                    .allowBatchedWrites(true).build();
            try (MiniContainer ours = new MiniContainer(server::service);
                    RemoteFixtures.HgServe theirs = new RemoteFixtures.HgServe(work, dir, List.of("web.allow-push=*"))) {
                for (String[] q : requests) {
                    // a batch that cannot be parsed is treated as a write (S06 5.2): GET would give 405, so batch is compared with POST
                    String method = q[0].equals("batch") ? "POST" : "GET";
                    String want = get(client, theirs.port, q[0], q[1], method);
                    String got = get(client, ours.port(), q[0], q[1], method);
                    if (want.startsWith("500 ") && got.startsWith("500 ")) {
                        continue; // the body of a failure is not required to match (fixed text in S06)
                    }
                    if (!want.equals(got)) {
                        diffs.add(q[0] + " " + q[1] + "\n  hg: " + want + "\n  우리: " + got);
                    }
                }
            }
        }
        assertThat(diffs).isEmpty();
    }
}
