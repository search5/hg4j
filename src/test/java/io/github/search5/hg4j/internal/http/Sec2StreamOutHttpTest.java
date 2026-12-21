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

import vectors.SafeFiles;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.LfsServing;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** S04 E-61a (U-S04-9): while HTTP {@code stream_out} is being sent, an inline filelog that is split afterwards does not change what is served; the content as of the file-list snapshot is sent. */
class Sec2StreamOutHttpTest {
    private static void hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c = in.read(); c >= 0 && c != '\n' && c != 0; c = in.read()) {
            b.write(c);
        }
        return b.toString(StandardCharsets.ISO_8859_1);
    }

    @Test
    void stream_out_중에_inline_분리가_일어나도_목록_시점의_바이트가_간다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("sec2stream-");
        try {
            Path repo = work.resolve("r");
            hg(work, "init", repo.toString());
            Files.writeString(repo.resolve(".hg/hgrc"), ServerFixture.BASE_RC);
            byte[] big = new byte[24 << 20];
            new Random(1).nextBytes(big);
            Files.write(repo.resolve("a"), big);
            Files.writeString(repo.resolve("z"), "small\n");
            hg(repo, "commit", "-q", "-A", "-m", "one", "-u", "t", "-d", "0 0");
            Path zi = repo.resolve(".hg/store/data/z.i");
            byte[] before = Files.readAllBytes(zi);
            try (ContainerFx fx = ContainerFx.open((app, base, hl) -> ContainerHost.tomcat(app, base, hl), repo, null, 0,
                    LfsServing.FOLLOW_CONFIG)) {
                HttpResponse<InputStream> r = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create(fx.url() + "?cmd=stream_out")).build(),
                        HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = r.body()) {
                    assertThat(line(in)).isEqualTo("0");
                    int count = Integer.parseInt(line(in).split(" ")[0]);
                    byte[] more = new byte[300_000];
                    new Random(2).nextBytes(more);
                    Files.write(repo.resolve("z"), more);
                    hg(repo, "commit", "-q", "-m", "two", "-u", "t", "-d", "0 0");
                    assertThat(Files.exists(repo.resolve(".hg/store/data/z.d"))).as("inline 이 갈라졌다").isTrue();
                    Map<String, byte[]> got = new LinkedHashMap<>();
                    for (int i = 0; i < count; i++) {
                        String name = line(in);
                        int size = Integer.parseInt(line(in));
                        got.put(name, in.readNBytes(size));
                        assertThat(got.get(name)).as(name).hasSize(size);
                    }
                    assertThat(in.read()).isEqualTo(-1);
                    assertThat(got).containsKey("data/z.i").doesNotContainKey("data/z.d");
                    assertThat(got.get("data/z.i")).isEqualTo(before);
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
