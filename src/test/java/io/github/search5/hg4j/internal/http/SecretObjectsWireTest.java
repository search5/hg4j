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
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.LfsServing;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * An object referenced only by a secret changeset is answered as nonexistent even at the end of a real HTTP request
 * ({@code statlfile}, {@code batch}, {@code getlfile}, and LFS batch and GET).
 */
class SecretObjectsWireTest {
    private static final String PUBLIC = "public body\n";
    private static final String SECRET = "secret body\n";

    private static String hash(String algorithm, String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static void hg(Path cwd, String... args) throws Exception {
        TestHg.Out out = TestHg.run(cwd, args);
        assertThat(out.rc()).as(out.out()).isZero();
    }

    private static Path repo(Path dir, String name, String hgrc, String... add) throws Exception {
        Path r = dir.resolve(name);
        hg(dir, "init", r.toString());
        Files.writeString(r.resolve(".hg/hgrc"), hgrc);
        for (String[] c : new String[][] {{"pub", PUBLIC}, {"sec", SECRET}}) {
            Files.writeString(r.resolve(c[0]), c[1]);
            List<String> args = new ArrayList<>(List.of("add"));
            args.addAll(List.of(add));
            args.add(c[0]);
            hg(r, args.toArray(String[]::new));
            hg(r, "ci", "-qm", c[0], "-d", "2 0", "--config", "phases.new-commit=" + (c[0].equals("sec") ? "secret" : "draft"));
        }
        return r;
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.ISO_8859_1));
        }
    }

    private static MiniContainer serve(Hg hg) throws Exception {
        HgHttpServer server = HgHttpServer.builder(hg, HgServerPolicy.defaults()).lfsServing(LfsServing.ENABLED).build();
        return new MiniContainer(server::service);
    }

    @Test
    void largefileCommandsHideSecretOnlyObjects() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path dir = SafeFiles.newTempDir("secwire-");
        try {
            Path r = repo(dir, "large", "[extensions]\nlargefiles=\n[largefiles]\nusercache=" + dir.resolve("cache") + "\n", "--large");
            String pub = hash("SHA-1", PUBLIC);
            String sec = hash("SHA-1", SECRET);
            try (Hg hg = Hg.open(r); MiniContainer c = serve(hg)) {
                String base = "http://127.0.0.1:" + c.port() + "/?cmd=";
                assertThat(send(HttpRequest.newBuilder(URI.create(base + "statlfile&sha=" + pub))).body()).isEqualTo("0\n");
                assertThat(send(HttpRequest.newBuilder(URI.create(base + "statlfile&sha=" + sec))).body()).isEqualTo("2\n");
                String cmds = URLEncoder.encode("statlfile sha=" + sec + ";statlfile sha=" + pub + ";statlfile sha=" + sec,
                        StandardCharsets.UTF_8);
                assertThat(send(HttpRequest.newBuilder(URI.create(base + "batch&cmds=" + cmds))).body()).isEqualTo("2\n;0\n;2\n");
                assertThat(send(HttpRequest.newBuilder(URI.create(base + "getlfile&sha=" + pub))).body()).endsWith(PUBLIC);
                assertThat(send(HttpRequest.newBuilder(URI.create(base + "getlfile&sha=" + sec))).body()).doesNotContain(SECRET);
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void lfsEndpointsHideSecretOnlyObjects() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path dir = SafeFiles.newTempDir("secwire-");
        try {
            Path r = repo(dir, "lfs", "[extensions]\nlfs=\n[lfs]\ntrack=all()\n[experimental]\nlfs.disableusercache=true\n");
            String pub = hash("SHA-256", PUBLIC);
            String sec = hash("SHA-256", SECRET);
            try (Hg hg = Hg.open(r); MiniContainer c = serve(hg)) {
                String base = "http://127.0.0.1:" + c.port();
                String request = "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + sec + "\",\"size\":" + SECRET.length()
                        + "},{\"oid\":\"" + pub + "\",\"size\":" + PUBLIC.length() + "}]}";
                String answer = send(HttpRequest.newBuilder(URI.create(base + "/.git/info/lfs/objects/batch"))
                        .header("Accept", "application/vnd.git-lfs+json").header("Content-Type", "application/vnd.git-lfs+json")
                        .POST(HttpRequest.BodyPublishers.ofString(request))).body();
                assertThat(answer).contains("/.hg/lfs/objects/" + pub).doesNotContain("/.hg/lfs/objects/" + sec);
                assertThat(send(HttpRequest.newBuilder(URI.create(base + "/.hg/lfs/objects/" + pub))).body()).isEqualTo(PUBLIC);
                HttpResponse<String> hidden = send(HttpRequest.newBuilder(URI.create(base + "/.hg/lfs/objects/" + sec)));
                assertThat(hidden.statusCode()).isEqualTo(404);
                assertThat(hidden.body()).doesNotContain(SECRET);
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
