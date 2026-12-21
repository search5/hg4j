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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Exhausts the heap for real, with a small {@code -Xmx} rather than fault injection, during commit, tag, bookmark,
 * SSH push and LFS batch. Each operation must end either in success or in {@code RESOURCE} (for SSH, a rejection
 * answer), no {@code OutOfMemoryError} may escape, and no lock or journal may be left behind.
 */
@Tag("heavy")
class WriteRealHeapHeavyTest {
    @Test
    void writesAndSshPushEndCleanlyWhenTheHeapReallyRunsOut() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("wrh-");
        try {
            Path src = work.resolve("src");
            assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
            byte[] content = new byte[24 << 20];
            new Random(1).nextBytes(content);
            Files.write(src.resolve("big"), content);
            assertThat(TestHg.run(src, "commit", "-A", "-q", "-m", "0", "-u", "t", "-d", "0 0").rc()).isZero();
            content[5] ^= 1;
            Files.write(src.resolve("big"), content);
            assertThat(TestHg.run(src, "commit", "-q", "-m", "1", "-u", "t", "-d", "0 0").rc()).isZero();
            Path bundle = work.resolve("big.hg");
            assertThat(TestHg.run(src, "bundle", "--all", "-t", "none-v1", bundle.toString()).rc()).isZero();
            StringBuilder seen = new StringBuilder();
            for (String mode : List.of("commit", "ssh", "lfs")) {
                for (String xmx : new String[] {"16m", "32m", "64m", "256m"}) {
                    Path repo = work.resolve(mode + xmx);
                    assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
                    Files.writeString(repo.resolve(".hg/hgrc"), ServerFixture.BASE_RC + (mode.equals("lfs") ? "[extensions]\nlfs =\n" : ""));
                    Path log = work.resolve(mode + xmx + ".log");
                    Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx" + xmx,
                            "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                            WriteRealHeapHeavyTest.class.getName(), mode, repo.toString(), bundle.toString())
                            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                    boolean done = p.waitFor(3, TimeUnit.MINUTES);
                    p.destroyForcibly();
                    String out = Files.readString(log);
                    assertThat(done).as(mode + xmx + out).isTrue();
                    assertThat(p.exitValue()).as(mode + xmx + out).isZero();
                    seen.append(mode).append(' ').append(xmx).append(": ").append(out.strip()).append('\n');
                    assertThat(TestHg.run(repo, "verify", "-q").rc()).as(seen.toString()).isZero();
                    assertThat(repo.resolve(".hg/store/journal")).doesNotExist();
                    assertThat(Files.exists(repo.resolve(".hg/store/lock"), LinkOption.NOFOLLOW_LINKS)).isFalse();
                }
            }
            System.out.println(seen);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Entry point of the separate JVM; the arguments are the mode, the repository and the bundle. An unexpected outcome ends the process with a non-zero status. */
    public static void main(String[] args) throws Exception {
        Path repo = Path.of(args[1]);
        try (Hg hg = Hg.open(repo)) {
            if (args[0].equals("commit")) {
                try {
                    NodeId n = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@x>")).setMessage("m")
                            .setDate(OffsetDateTime.of(2023, 11, 14, 0, 0, 0, 0, ZoneOffset.UTC))
                            .addChange(new FileChange.Put("big", content(), null)).call().node();
                    hg.tag().setParent(new ParentSpec.Node(n)).setUser(new HgUser("t <t@x>")).setMessage("t").setNames(List.of("v1"))
                            .setTarget(n).call();
                    hg.bookmark().setName("m").setTarget(n).call();
                    System.out.println("ok");
                } catch (HgException e) {
                    if (e.kind() != HgErrorKind.RESOURCE) {
                        throw e;
                    }
                    System.out.println("resource");
                }
            } else if (args[0].equals("lfs")) {
                lfsBatch(hg);
            } else {
                byte[] head = "unbundle\nheads 10\n666f726365".getBytes(StandardCharsets.US_ASCII);
                Path bundle = Path.of(args[2]);
                InputStream in = new SequenceInputStream(Collections.enumeration(List.of(
                        new ByteArrayInputStream(head),
                        new ByteArrayInputStream((Files.size(bundle) + "\n").getBytes(StandardCharsets.US_ASCII)),
                        Files.newInputStream(bundle),
                        new ByteArrayInputStream("0\nheads\n".getBytes(StandardCharsets.US_ASCII)))));
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(in, out, err, false);
                System.out.println("out=" + out.toString(StandardCharsets.UTF_8).replace('\n', '|') + " err="
                        + err.toString(StandardCharsets.UTF_8).replace('\n', '|'));
            }
        }
        System.exit(0);
    }

    /** After a single LFS batch request listing 100,000 objects (about 8 MB), the server still answers and no error escapes into the servlet. */
    private static void lfsBatch(Hg hg) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Throwable> escaped = new java.util.concurrent.atomic.AtomicReference<>();
        io.github.search5.hg4j.server.HgHttpServer server = io.github.search5.hg4j.server.HgHttpServer
                .builder(hg, HgServerPolicy.defaults()).build();
        // Build the request body as a file and stream it so the client side does not use heap
        Path body = Files.createTempFile("batch", ".json");
        body.toFile().deleteOnExit();
        try (var w = Files.newBufferedWriter(body, StandardCharsets.US_ASCII)) {
            w.write("{\"operation\":\"download\",\"objects\":[");
            for (int i = 0; i < 100_000; i++) {
                w.write((i == 0 ? "" : ",") + "{\"oid\":\"" + String.format("%064x", i) + "\",\"size\":1}");
            }
            w.write("]}");
        }
        try (MiniContainer c = new MiniContainer((req, res) -> {
            try {
                server.service(req, res);
            } catch (Error e) {
                escaped.set(e);
                throw e;
            }
        })) {
            try (java.net.Socket s = new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), c.port())) {
                s.setSoTimeout(60_000);
                var o = s.getOutputStream();
                o.write(("POST /.git/info/lfs/objects/batch HTTP/1.1\r\nHost: x\r\nConnection: close\r\nAccept: application/vnd.git-lfs+json\r\n"
                        + "Content-Type: application/vnd.git-lfs+json\r\nContent-Length: " + Files.size(body) + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                try {
                    Files.copy(body, o);
                } catch (java.io.IOException e) {
                    // The server may answer before the whole body is sent
                }
                byte[] status = s.getInputStream().readNBytes(12);
                System.out.println("batch=" + new String(status, StandardCharsets.US_ASCII));
                try {
                    s.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
                } catch (java.io.IOException e) {
                    // Connection dropped
                }
            }
            if (RawHttp.get(c.port(), "/?cmd=heads").status() != 200) {
                throw new AssertionError("heads");
            }
        }
        if (escaped.get() != null) {
            throw new AssertionError("escaped", escaped.get());
        }
    }

    private static FileContent content() {
        return () -> {
            byte[] data = new byte[8 << 20];
            new Random(2).nextBytes(data);
            return new ByteArrayInputStream(data);
        };
    }
}
