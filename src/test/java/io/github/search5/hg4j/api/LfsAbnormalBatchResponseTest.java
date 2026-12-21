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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.remote.RemotePull;
import io.github.search5.hg4j.internal.remote.RemoteUrl;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * An abnormal LFS batch response from the remote only fails the fetch of the objects; it does not cancel the pull. A socket is used
 * instead of {@code HttpServer} so that the response can be sent byte for byte.
 */
class LfsAbnormalBatchResponseTest {
    private static final byte[] BODY = "hello lfs".getBytes(StandardCharsets.UTF_8);

    private Path work;
    private ServerSocket server;

    @BeforeEach
    void setUp() throws Exception {
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        work = SafeFiles.newTempDir("lfsbatch-");
        S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    }

    @AfterEach
    void tearDown() throws IOException {
        server.close();
        SafeFiles.deleteTree(work);
    }

    private static String oid() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(BODY));
    }

    private String base() {
        return "http://127.0.0.1:" + server.getLocalPort();
    }

    /** A server that reads a request line and builds the response bytes. It sends one response and closes the connection. */
    private void serve(Function<String, byte[]> answer) {
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    InputStream in = s.getInputStream();
                    StringBuilder head = new StringBuilder();
                    int c;
                    while (head.indexOf("\r\n\r\n") < 0 && (c = in.read()) >= 0) {
                        head.append((char) c);
                    }
                    for (String line : head.toString().split("\r\n")) {
                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                            in.readNBytes(Integer.parseInt(line.substring(15).strip()));
                        }
                    }
                    OutputStream out = s.getOutputStream();
                    out.write(answer.apply(head.substring(0, Math.max(0, head.indexOf("\r\n")))));
                    out.flush();
                    s.shutdownOutput();
                } catch (IOException e) {
                    // closing, or the peer hung up first
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static byte[] response(String headers, String body) {
        return ("HTTP/1.1 200 OK\r\nConnection: close\r\n" + headers + "\r\n" + body).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] ok(String body) {
        return response("Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n", body);
    }

    private String batchJson(String download) throws Exception {
        return "{\"objects\":[{\"oid\":\"" + oid() + "\",\"size\":" + BODY.length + ",\"actions\":{\"download\":" + download + "}}]}";
    }

    private ObjectFetch.Result fetch() throws Exception {
        Files.writeString(work.resolve("dst/.hg/hgrc"), "[lfs]\nretry=1\n");
        HgEnvironment env = HgEnvironment.builder().environmentVariables(java.util.Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        OpenRepo repo = OpenRepo.open(work.resolve("dst"), env);
        try {
            var p = new RemotePull.Params(repo, RemoteUrl.parse(base() + "/"));
            p.policy = AddressPolicy.builder().allow("127.0.0.1").build();
            p.lfsUrl = base() + "/lfs";
            return RemotePull.fetchObjects(p, List.of(new ObjectFetch.Want(false, oid(), BODY.length, new byte[] {'a'}, null)));
        } finally {
            repo.close();
        }
    }

    private void assertListed() throws Exception {
        ObjectFetch.Result r = fetch();
        assertThat(r.fetchedCount()).isZero();
        assertThat(r.failures()).extracting(f -> f.reason().name()).containsExactly("NOT_AVAILABLE");
    }

    @Test
    void aHugeDeclaredLengthWithAShortBodyListsTheObject() throws Exception {
        serve(line -> response("Content-Length: 1099511627776\r\n", "{\"objects\":[]}"));
        assertListed();
    }

    @Test
    void aTruncatedChunkedBodyListsTheObject() throws Exception {
        serve(line -> response("Transfer-Encoding: chunked\r\n", "ff\r\n{\"objects\":"));
        assertListed();
    }

    @Test
    void aMalformedLengthHeaderListsTheObject() throws Exception {
        serve(line -> response("Content-Length: many\r\n", "{}"));
        assertListed();
    }

    @Test
    void anActionHeaderNameThatIsNotATokenDoesNotStopThePull() throws Exception {
        String json = batchJson("{\"href\":\"" + base() + "/o\",\"header\":{\"a(b)\":\"v\",\"X-Ok\":\"\\u0100\"}}");
        serve(line -> line.startsWith("POST") ? ok(json) : ok(new String(BODY, StandardCharsets.UTF_8)));
        ObjectFetch.Result r = fetch();
        assertThat(r.failures()).isEmpty();
        assertThat(r.fetchedCount()).isEqualTo(1);
    }

    @Test
    void anActionAddressWithAnImpossiblePortListsTheObject() throws Exception {
        String json = batchJson("{\"href\":\"http://127.0.0.1:99999/o\"}");
        serve(line -> ok(json));
        assertListed();
    }
}
