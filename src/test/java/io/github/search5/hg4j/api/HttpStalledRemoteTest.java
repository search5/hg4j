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

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** An HTTP remote that never reads the request body or sends its answer in small pieces still ends at the deadline (S08 R-16c). */
class HttpStalledRemoteTest {
    private static final String CAPS = "capabilities lookup known batch httppostargs";
    private Path work;
    private final List<Socket> open = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        work = SafeFiles.newTempDir("httpstall-");
        S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
    }

    @AfterEach
    void tearDown() throws Exception {
        for (Socket s : open) {
            s.close();
        }
        SafeFiles.deleteTree(work);
    }

    /** Reads only the request head. */
    private static String head(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        while (b.indexOf("\r\n\r\n") < 0) {
            int c = in.read();
            if (c < 0) {
                throw new IOException("closed");
            }
            b.append((char) c);
        }
        return b.toString();
    }

    private interface Other {
        void answer(OutputStream out) throws Exception;
    }

    private void pullEnds(HgLimits limits, List<String> revisions, Other other) throws Exception {
        AtomicBoolean done = new AtomicBoolean();
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            Thread t = new Thread(() -> {
                while (!done.get()) {
                    try {
                        Socket s = server.accept();
                        open.add(s);
                        if (head(s.getInputStream()).contains("cmd=capabilities")) {
                            s.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/mercurial-0.1\r\n"
                                    + "Content-Length: " + CAPS.length() + "\r\nConnection: close\r\n\r\n" + CAPS)
                                            .getBytes(StandardCharsets.ISO_8859_1));
                            s.close();
                        } else {
                            other.answer(s.getOutputStream());
                        }
                    } catch (Exception e) {
                        // the server or the connection was closed
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build())
                    .limits(limits).build();
            try (Hg h = Hg.open(work.resolve("dst"), OpenOptions.defaults().environment(env))) {
                Assertions.assertTimeoutPreemptively(Duration.ofSeconds(40), () -> {
                    assertThatThrownBy(() -> h.pull().setSource("http://127.0.0.1:" + server.getLocalPort() + "/")
                            .setRevisions(revisions).call()).isInstanceOf(HgException.class);
                });
            } finally {
                done.set(true);
            }
        }
    }

    @Test
    void aRequestBodyThatIsNeverRead() throws Exception {
        String big = "x".repeat(4 << 20);
        pullEnds(HgLimits.builder().readTimeout(Duration.ofSeconds(3)).build(), List.of(big, big + "y"), out -> Thread.sleep(60_000));
    }

    @Test
    void anAnswerSentOneByteAtATime() throws Exception {
        pullEnds(HgLimits.builder().readTimeout(Duration.ofSeconds(3)).remoteTimeout(Duration.ofSeconds(6)).build(), List.of("tip"),
                out -> {
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/mercurial-0.1\r\nContent-Length: 100000\r\n\r\n"
                            .getBytes(StandardCharsets.ISO_8859_1));
                    while (true) {
                        out.write('0');
                        out.flush();
                        Thread.sleep(500);
                    }
                });
    }
}
