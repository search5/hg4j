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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgHttpServer;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S06 T-24d, S09 L-34e: without injecting anything, a batch body close to the 32 MiB limit is sent to a server JVM with a small {@code -Xmx} (16 MiB) to really
 * exhaust the heap. When collecting several hundred thousand objects ends in {@code OutOfMemoryError}, the response is 503 with {@code Retry-After: 1} and an empty body,
 * the error does not escape to the servlet, and the same JVM goes on to answer normal requests (batch, object GET). The body size and the heap differ by a wide margin
 * (body of about 31 MB (29.6 MiB), whose collected objects need several times that in heap), so the outcome does not vary between runs.
 */
class LfsRealHeapTest {
    private static final String LFSJSON = "application/vnd.git-lfs+json";
    private static final int OBJECTS = 370_000;

    private static byte[] bigBatch() {
        StringBuilder head = new StringBuilder("{\"operation\":\"download\",\"transfers\":[\"basic\"],\"objects\":[");
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(OBJECTS * 84 + 256);
        out.writeBytes(head.toString().getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < OBJECTS; i++) {
            if (i > 0) {
                out.write(',');
            }
            out.writeBytes(("{\"oid\":\"" + String.format("%064x", i + 1L) + "\",\"size\":1}").getBytes(StandardCharsets.US_ASCII));
        }
        out.writeBytes("]}".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    private static final List<String[]> HEADERS = List.of(new String[] {"Accept", LFSJSON}, new String[] {"Content-Type", LFSJSON});

    @Test
    void aRealHeapExhaustionOnTheLfsPathIs503AndTheServerKeepsAnswering() throws Exception {
        Path work = SafeFiles.newTempDir("lfsheap-");
        Process p = null;
        try {
            Path copy = Vectors.bundle("S09", "repos.tar.xz").freshCopy("lfs");
            Path repo = work.resolve("r");
            Files.move(copy.resolve("lfs"), repo);
            Files.writeString(repo.resolve(".hg/hgrc"), S09Support.LFS_RC.replace("{usercache}", work.resolve("usercache").toString()),
                    StandardCharsets.UTF_8);
            // for the text response (listkeys): several hundred thousand bookmarks, too many to build the listing and body in a small heap
            String tipHex;
            try (Hg hg = Hg.open(repo)) {
                tipHex = hg.tip().call().toString();
            }
            p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx16m",
                    "-XX:-UsePerfData", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"), LfsRealHeapTest.class.getName(), repo.toString())
                    .redirectErrorStream(true).start();
            BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String first = out.readLine();
            assertThat(first).startsWith("PORT ");
            int port = Integer.parseInt(first.substring(5));
            String small = "{\"operation\":\"download\",\"transfers\":[\"basic\"],\"objects\":[]}";
            RawHttp.Response base = RawHttp.send(port, "POST", "/.git/info/lfs/objects/batch", HEADERS, small.getBytes(StandardCharsets.UTF_8));
            assertThat(base.status()).as("고갈 전").isEqualTo(200);
            byte[] big = bigBatch();
            for (int round = 0; round < 3; round++) {
                RawHttp.Response r = RawHttp.send(port, "POST", "/.git/info/lfs/objects/batch", HEADERS, big);
                assertThat(r.status()).as("고갈 " + round).isEqualTo(503);
                assertThat(r.header("retry-after")).isEqualTo("1");
                assertThat(r.body()).as("내부 정보 없는 빈 본문").isEmpty();
                RawHttp.Response after = RawHttp.send(port, "POST", "/.git/info/lfs/objects/batch", HEADERS, small.getBytes(StandardCharsets.UTF_8));
                assertThat(after.status()).as("고갈 뒤 같은 JVM 이 정상: " + round).isEqualTo(200);
                assertThat(RawHttp.get(port, "/.hg/lfs/objects/" + "0".repeat(63) + "1").status()).as("없는 객체").isEqualTo(404);
            }
            // grow the bookmarks while the server JVM keeps running (the open handle re-reads them)
            StringBuilder marks = new StringBuilder();
            for (int i = 0; i < 400_000; i++) {
                marks.append(tipHex).append(" bookmark-number-").append(i).append('\n');
            }
            Files.writeString(repo.resolve(".hg/bookmarks"), marks, StandardCharsets.US_ASCII);
            // text response: running out of heap while building the listing and body gives 503 with Retry-After: 1 under the same body convention, and the same JVM keeps answering
            for (int round = 0; round < 3; round++) {
                RawHttp.Response r = RawHttp.get(port, "/?cmd=listkeys&namespace=bookmarks");
                assertThat(r.status()).as("글 응답의 고갈 " + round).isEqualTo(503);
                assertThat(r.header("retry-after")).isEqualTo("1");
                assertThat(r.text()).isEqualTo("0\nserver busy\n");
            }
            Files.delete(repo.resolve(".hg/bookmarks"));
            assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("글 응답 고갈 뒤 같은 JVM 이 정상").isEqualTo(200);
            assertThat(RawHttp.get(port, "/?cmd=listkeys&namespace=bookmarks").status()).isEqualTo(200);
            // tell the child to finish and collect whether any error escaped to the servlet
            try (BufferedWriter in = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8))) {
                in.write("done\n");
            }
            String last;
            String logged = ""; // the server's warning log is mixed into the same output
            while ((last = out.readLine()) != null && !last.startsWith("ESCAPED")) {
                logged += last + "\n";
            }
            assertThat(last).as(logged).isEqualTo("ESCAPED none");
            assertThat(logged).as("고갈이 실제로 서버 기록에 남았다").contains("LFS request failed");
            assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            if (p != null) {
                p.destroyForcibly();
            }
            SafeFiles.deleteTree(work);
        }
    }

    /** Separate JVM: starts the server, reports its port and stays alive until standard input arrives. Records any {@code Error} that escaped to the servlet. */
    public static void main(String[] args) throws Exception {
        AtomicReference<Throwable> escaped = new AtomicReference<>();
        try (Hg hg = Hg.open(Path.of(args[0]))) {
            HgHttpServer server = S06HttpVectorTest.buildServer(hg, Map.of("enforce", 1L, "anon", 1L));
            try (MiniContainer c = new MiniContainer((req, res) -> {
                try {
                    server.service(req, res);
                } catch (Error e) {
                    escaped.set(e);
                    throw e;
                }
            })) {
                System.out.println("PORT " + c.port());
                System.out.flush();
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            }
        }
        System.out.println(escaped.get() == null ? "ESCAPED none" : "ESCAPED " + escaped.get());
        System.out.flush();
        System.exit(0);
    }
}
