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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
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
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Checks that the retry decision of S09 L-64 (3) is the same for resets over TLS and for resets through a proxy. Uses a fake server. */
class LfsRetryTlsProxyTest {
    private static final byte[] BODY = "hello lfs".getBytes(StandardCharsets.UTF_8);

    private Path work;
    private ServerSocket server;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("lfsretrytls");
        assertThat(TestHg.run(work, "init", "dst", "--config", "format.use-persistent-nodemap=false").rc()).isZero();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (server != null) {
            server.close();
        }
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aResetBodyOverTlsIsRepeated() throws Exception {
        TlsCerts.Identity ca = TlsCerts.ca("hg4j test ca");
        TlsCerts.Identity id = TlsCerts.server(ca, "hg4j test server", TlsFx.DEFAULT_SANS);
        Path pem = TlsCerts.writePem(work.resolve("ca.pem"), ca);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(TlsCerts.keystore(work.resolve("s.p12"), id))) {
            ks.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(kmf.getKeyManagers(), null, null);
        AtomicInteger gets = start(tls, 2);
        String base = "https://127.0.0.1:" + server.getLocalPort();
        ObjectFetch.Result r = fetch("[web]\ncacerts = " + pem + "\n[lfs]\nretry = 2\n", base);
        assertThat(r.failures()).isEmpty();
        assertThat(gets.get()).isEqualTo(3);
    }

    @Test
    void aResetBodyThroughAProxyIsRepeated() throws Exception {
        AtomicInteger gets = start(null, 2);
        String proxy = "127.0.0.1:" + server.getLocalPort();
        // if the request goes through the proxy, it never connects to the target address (closed port 1)
        ObjectFetch.Result r = fetch("[http_proxy]\nhost = " + proxy + "\nalways = true\n[lfs]\nretry = 2\n", "http://127.0.0.1:1");
        assertThat(r.failures()).isEmpty();
        assertThat(gets.get()).isEqualTo(3);
    }

    private ObjectFetch.Result fetch(String hgrc, String base) throws Exception {
        Files.writeString(work.resolve("dst/.hg/hgrc"), hgrc);
        HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        OpenRepo repo = OpenRepo.open(work.resolve("dst"), env);
        try {
            var p = new RemotePull.Params(repo, RemoteUrl.parse(base + "/"));
            p.policy = AddressPolicy.builder().allow("127.0.0.1").build();
            p.lfsUrl = base + "/lfs";
            this.href = base + "/o";
            return RemotePull.fetchObjects(p, List.of(new ObjectFetch.Want(false, oid(), BODY.length, new byte[] {'a'}, null)));
        } finally {
            repo.close();
        }
    }

    private volatile String href;

    private static String oid() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(BODY));
    }

    /** The first {@code failures} object requests are reset at the TCP level after the first body byte. Returns the number of object requests. */
    private AtomicInteger start(SSLContext tls, int failures) throws Exception {
        AtomicInteger gets = new AtomicInteger();
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        ServerSocket listening = server;
        Thread accept = new Thread(() -> {
            while (!listening.isClosed()) {
                try {
                    Socket c = listening.accept();
                    Thread t = new Thread(() -> answer(c, tls, gets, failures));
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        accept.setDaemon(true);
        accept.start();
        return gets;
    }

    private void answer(Socket raw, SSLContext tls, AtomicInteger gets, int failures) {
        try (raw) {
            Socket c = raw;
            if (tls != null) {
                SSLSocket s = (SSLSocket) tls.getSocketFactory().createSocket(raw, null, false);
                s.setUseClientMode(false);
                c = s;
            }
            InputStream in = c.getInputStream();
            StringBuilder head = new StringBuilder();
            while (head.indexOf("\r\n\r\n") < 0) {
                int b = in.read();
                if (b < 0) {
                    return;
                }
                head.append((char) b);
            }
            var length = java.util.regex.Pattern.compile("(?i)content-length: *(\\d+)").matcher(head);
            if (length.find()) {
                in.readNBytes(Integer.parseInt(length.group(1)));
            }
            OutputStream out = c.getOutputStream();
            if (head.toString().startsWith("POST")) {
                byte[] body = ("{\"objects\":[{\"oid\":\"" + oid() + "\",\"size\":" + BODY.length
                        + ",\"actions\":{\"download\":{\"href\":\"" + href + "\"}}}]}").getBytes(StandardCharsets.UTF_8);
                reply(out, body.length, body);
            } else if (gets.incrementAndGet() > failures) {
                reply(out, BODY.length, BODY);
            } else {
                reply(out, BODY.length, new byte[] {'h'});
                Thread.sleep(100);
                // drop the TCP connection without a TLS close_notify
                raw.setSoLinger(true, 0);
                raw.close();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // the client hung up first
        }
    }

    private static void reply(OutputStream out, int length, byte[] body) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + length + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
