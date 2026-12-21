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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.remote.RemoteException;
import io.github.search5.hg4j.internal.remote.RemotePull;
import io.github.search5.hg4j.internal.remote.RemoteUrl;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S09 {@code lfs.url} as {@code file://} (C-1), the error for an unknown scheme (L-50), {@code lfs.retry} (S09 section 2), and their
 * relation to S08 R-90a. The recordings are black-box observations of real hg 7.2 (2026-12-06): {@code lfs.url=ftp://x/y} gives
 * {@code abort: lfs: unknown url scheme: ftp} (an upper-case scheme is kept as written); {@code file://<folder>} reads
 * {@code <folder>/<first 2 of oid>/<remaining 62>}, a missing object is a file error, and {@code lfs.retry=x} gives
 * {@code config error: lfs.retry is not a valid integer ('x')} when receiving over HTTP. In a pull of this server, {@code null://}
 * means "not configured" (R-90a, D-23).
 */
class S09LfsUrlTest {
    private static final byte[] BODY = "hello lfs".getBytes(StandardCharsets.UTF_8);

    private Path work;

    private static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    @BeforeEach
    void setUp() throws Exception {
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        work = SafeFiles.newTempDir("s09lfsurl-");
        S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
    }

    @AfterEach
    void tearDown() throws IOException {
        if (server != null) {
            server.close();
        }
        SafeFiles.deleteTree(work);
    }

    private OpenRepo open(String hgrc) throws Exception {
        Files.writeString(work.resolve("dst/.hg/hgrc"), hgrc);
        HgEnvironment env = HgEnvironment.builder().environmentVariables(java.util.Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build())
                .limits(readTimeout == null ? HgLimits.builder().build() : HgLimits.builder().readTimeout(readTimeout).build())
                .build();
        return OpenRepo.open(work.resolve("dst"), env);
    }

    private static ObjectFetch.Want want(String oid) {
        return new ObjectFetch.Want(false, oid, BODY.length, new byte[] {'a'}, null);
    }

    private static RemotePull.Params params(OpenRepo repo, String origin) throws Exception {
        var p = new RemotePull.Params(repo, RemoteUrl.parse(origin));
        p.policy = AddressPolicy.builder().allow("127.0.0.1").allowLocalSources(true).build();
        return p;
    }

    private Path objectsFolder(String oid, byte[] content) throws Exception {
        Path root = work.resolve("objs");
        Path file = root.resolve(oid.substring(0, 2)).resolve(oid.substring(2));
        Files.createDirectories(file.getParent());
        Files.write(file, content);
        return root;
    }

    @Test
    void aFileUrlIsRefusedWhenTheAddressPolicyForbidsLocalSources() throws Exception {
        String oid = sha256(BODY);
        Path root = objectsFolder(oid, BODY);
        OpenRepo repo = open("[lfs]\nurl=file://" + root + "\n");
        try {
            var p = params(repo, "ssh://u@127.0.0.1:1/repo");
            p.policy = AddressPolicy.builder().allow("127.0.0.1").build();
            assertThatThrownBy(() -> RemotePull.fetchObjects(p, List.of(want(oid))))
                    .hasMessageContaining("local file urls are not allowed");
        } finally {
            repo.close();
        }
    }

    @Test
    void aFileUrlReadsTheLocalFolderWithTheTwoLevelLayout() throws Exception {
        String oid = sha256(BODY);
        Path root = objectsFolder(oid, BODY);
        OpenRepo repo = open("[lfs]\nurl=file://" + root + "\n");
        try {
            var p = params(repo, "ssh://u@127.0.0.1:1/repo");
            ObjectFetch.Result r = RemotePull.fetchObjects(p, List.of(want(oid)));
            assertThat(r.failures()).isEmpty();
            assertThat(r.fetchedCount()).isEqualTo(1);
            assertThat(LfsObjectDir.of(repo.layout()).length(oid)).isEqualTo(BODY.length);
        } finally {
            repo.close();
        }
    }

    @Test
    void aFileUrlWithAMissingOrDamagedObjectIsListedAndNothingUnverifiedStays() throws Exception {
        String oid = sha256(BODY);
        String other = sha256("other".getBytes(StandardCharsets.UTF_8));
        Path root = objectsFolder(oid, "hello XXX".getBytes(StandardCharsets.UTF_8)); // the name and the content differ
        OpenRepo repo = open("[lfs]\nurl=file://localhost" + root + "\n");
        try {
            var p = params(repo, "ssh://u@127.0.0.1:1/repo");
            ObjectFetch.Result r = RemotePull.fetchObjects(p, List.of(want(oid), want(other)));
            assertThat(r.fetchedCount()).isZero();
            assertThat(r.failures()).extracting(f -> f.want().id() + ":" + f.reason()).containsExactlyInAnyOrder(
                    oid + ":MISMATCH", other + ":MISSING_AT_SOURCE");
            assertThat(LfsObjectDir.of(repo.layout()).length(oid)).isNegative();
        } finally {
            repo.close();
        }
    }

    @Test
    void anUnknownSchemeFailsWithTheHgText() throws Exception {
        OpenRepo repo = open("[lfs]\nurl=ftp://x/y\n");
        try {
            var p = params(repo, "ssh://u@127.0.0.1:1/repo");
            assertThatThrownBy(() -> RemotePull.fetchObjects(p, List.of(want(sha256(BODY))))).isInstanceOf(RemoteException.class)
                    .hasMessage("lfs: unknown url scheme: ftp").satisfies(e -> assertThat(((RemoteException) e).kind())
                            .isEqualTo(HgErrorKind.CONFIG));
            // an address supplied by the application is treated the same, and the case of the scheme is used as written
            p.lfsUrl = "FTP://x/y";
            assertThatThrownBy(() -> RemotePull.fetchObjects(p, List.of(want(sha256(BODY))))).hasMessage("lfs: unknown url scheme: FTP");
        } finally {
            repo.close();
        }
    }

    @Test
    void nullAndSchemelessValuesAreNoSettingSoAnSshOriginHasNoSource() throws Exception {
        for (String url : List.of("null://", "foo", "/nonexistent/dir")) {
            OpenRepo repo = open("[lfs]\nurl=" + url + "\n");
            try {
                ObjectFetch.Result r = RemotePull.fetchObjects(params(repo, "ssh://u@127.0.0.1:1/repo"), List.of(want(sha256(BODY))));
                assertThat(r.failures()).extracting(f -> f.reason().name()).as(url).containsExactly("NO_SOURCE");
            } finally {
                repo.close();
            }
        }
    }

    /** Failure shapes of an object GET (S09 L-64 (3)). Only {@code RESET}, {@code STALL} and {@code STATUS_500} are repeated; the others are not. */
    private enum Fault { RESET, STALL, SHORT_END, STATUS_500, STATUS_404, CLOSE_BEFORE_HEAD, RESET_IN_HEAD, WRONG_BODY }

    private ServerSocket server;
    private int port;
    private java.time.Duration readTimeout;

    private AtomicInteger startFlaky(int failures) throws Exception {
        return startFlaky(failures, Fault.RESET);
    }

    /** A server that spoils the first {@code failures} object requests with the {@code fault} shape. The returned value is the number of object requests. */
    private AtomicInteger startFlaky(int failures, Fault fault) throws Exception {
        AtomicInteger gets = new AtomicInteger();
        server = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        String oid = sha256(BODY);
        ServerSocket listening = server;
        Thread accept = new Thread(() -> {
            while (!listening.isClosed()) {
                try {
                    Socket c = listening.accept();
                    Thread t = new Thread(() -> answer(c, oid, gets, failures, fault));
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

    private void answer(Socket c, String oid, AtomicInteger gets, int failures, Fault fault) {
        try (c) {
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
                byte[] body = ("{\"objects\":[{\"oid\":\"" + oid + "\",\"size\":" + BODY.length
                        + ",\"actions\":{\"download\":{\"href\":\"http://127.0.0.1:" + port + "/o/" + oid + "\"}}}]}")
                        .getBytes(StandardCharsets.UTF_8);
                reply(out, "200 OK", body.length, body);
                return;
            }
            if (gets.incrementAndGet() > failures) {
                reply(out, "200 OK", BODY.length, BODY);
                return;
            }
            switch (fault) {
                case RESET -> {
                    reply(out, "200 OK", BODY.length, new byte[] {'h'});
                    Thread.sleep(100);
                    c.setSoLinger(true, 0);
                }
                case STALL -> {
                    reply(out, "200 OK", BODY.length, new byte[] {'h'});
                    Thread.sleep(1500);
                }
                case SHORT_END -> reply(out, "200 OK", BODY.length, new byte[] {'h'});
                case STATUS_500 -> reply(out, "500 Internal Server Error", 0, new byte[0]);
                case STATUS_404 -> reply(out, "404 Not Found", 0, new byte[0]);
                case CLOSE_BEFORE_HEAD -> { }
                case RESET_IN_HEAD -> {
                    out.write("HTTP/1.1 200 OK\r\nContent-Le".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    Thread.sleep(100);
                    c.setSoLinger(true, 0);
                }
                case WRONG_BODY -> reply(out, "200 OK", BODY.length, new byte[BODY.length]);
            }
        } catch (IOException e) {
            // the client closed the connection first
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void reply(OutputStream out, String status, int length, byte[] body) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Length: " + length + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    @Test
    void aStalledBodyIsRepeated() throws Exception {
        readTimeout = java.time.Duration.ofMillis(400);
        AtomicInteger gets = startFlaky(1, Fault.STALL);
        assertThat(fetchOverHttp("retry=2\n").failures()).isEmpty();
        assertThat(gets.get()).isEqualTo(2);
    }

    /** S09 L-64: a 5xx status is retried. */
    @Test
    void aServerErrorStatusIsRepeated() throws Exception {
        AtomicInteger gets = startFlaky(2, Fault.STATUS_500);
        assertThat(fetchOverHttp("retry=2\n").failures()).isEmpty();
        assertThat(gets.get()).isEqualTo(3);
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"SHORT_END", "STATUS_404", "CLOSE_BEFORE_HEAD", "RESET_IN_HEAD", "WRONG_BODY"})
    void otherFailuresAreNotRepeated(Fault fault) throws Exception {
        AtomicInteger gets = startFlaky(10, fault);
        assertThat(fetchOverHttp("retry=3\n").failures()).hasSize(1);
        // a GET closed before the response headers may be sent once more by the JDK HttpClient on its own (unrelated to the library's lfs.retry)
        assertThat(gets.get()).isBetween(1, fault == Fault.CLOSE_BEFORE_HEAD ? 2 : 1);
    }

    private ObjectFetch.Result fetchOverHttp(String retryLine) throws Exception {
        OpenRepo repo = open("[lfs]\n" + retryLine);
        try {
            var p = params(repo, "http://127.0.0.1:" + port + "/");
            p.lfsUrl = "http://127.0.0.1:" + port + "/lfs";
            return RemotePull.fetchObjects(p, List.of(want(sha256(BODY))));
        } finally {
            repo.close();
        }
    }

    @Test
    void lfsRetryCountsTheRepeatsOfOneObjectTransfer() throws Exception {
        AtomicInteger gets = startFlaky(2);
        ObjectFetch.Result r = fetchOverHttp("retry=2\n");
        assertThat(r.failures()).isEmpty();
        assertThat(gets.get()).isEqualTo(3);
    }

    @Test
    void whenTheRetriesRunOutTheObjectIsListed() throws Exception {
        AtomicInteger gets = startFlaky(10);
        ObjectFetch.Result r = fetchOverHttp("retry=1\n");
        assertThat(r.failures()).hasSize(1);
        assertThat(gets.get()).isEqualTo(2);
    }

    @Test
    void zeroAndNegativeRetryMeanOneTry() throws Exception {
        AtomicInteger gets = startFlaky(10);
        assertThat(fetchOverHttp("retry=0\n").failures()).hasSize(1);
        assertThat(fetchOverHttp("retry=-3\n").failures()).hasSize(1);
        assertThat(gets.get()).isEqualTo(2);
    }

    @Test
    void theDefaultIsFiveRetries() throws Exception {
        AtomicInteger gets = startFlaky(5);
        assertThat(fetchOverHttp("").failures()).isEmpty();
        assertThat(gets.get()).isEqualTo(6);
    }

    @Test
    void theDefaultStopsAfterFiveRetries() throws Exception {
        AtomicInteger gets = startFlaky(6);
        assertThat(fetchOverHttp("").failures()).hasSize(1);
        assertThat(gets.get()).isEqualTo(6);
    }

    // L-64 (3): an I/O error in local storage (writing the received object into the folder) is not a transfer failure, so it is not retried
    @Test
    void aLocalStoreWriteFailureIsNotRetried() throws Exception {
        AtomicInteger gets = startFlaky(0);
        OpenRepo repo = open("[lfs]\nretry=3\n");
        Path objects = LfsObjectDir.of(repo.layout()).root();
        Files.createDirectories(objects);
        java.nio.file.Files.setPosixFilePermissions(objects, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        try {
            var p = params(repo, "http://127.0.0.1:" + port + "/");
            p.lfsUrl = "http://127.0.0.1:" + port + "/lfs";
            assertThat(RemotePull.fetchObjects(p, List.of(want(sha256(BODY)))).failures()).hasSize(1);
            assertThat(gets.get()).as("객체 요청 한 번").isEqualTo(1);
        } finally {
            java.nio.file.Files.setPosixFilePermissions(objects, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            repo.close();
        }
    }

    // L-64 (1): hg 7.2 accepts file://localhost/.. and rejects any other host (black-box observation)
    @Test
    void aFileUrlWithAnotherHostIsRefusedAndLocalhostIsAccepted() throws Exception {
        String oid = sha256(BODY);
        Path root = objectsFolder(oid, BODY);
        OpenRepo repo = open("[lfs]\nurl=file://otherhost" + root + "\n");
        try {
            var p = params(repo, "ssh://u@127.0.0.1:1/repo");
            assertThatThrownBy(() -> RemotePull.fetchObjects(p, List.of(want(oid)))).isInstanceOf(RemoteException.class)
                    .hasMessage("file:// URLs can only refer to localhost");
        } finally {
            repo.close();
        }
        for (String host : List.of("LOCALHOST", "127.0.0.1", "localhost:80", "u@localhost")) {
            assertRefused("file://" + host + root, oid, "file:// URLs can only refer to localhost");
        }
    }

    private void assertRefused(String url, String oid, String message) throws Exception {
        OpenRepo repo = open("");
        try {
            var p = params(repo, "ssh://u@127.0.0.1:1/repo");
            p.lfsUrl = url;
            assertThatThrownBy(() -> RemotePull.fetchObjects(p, List.of(want(oid)))).as(url).isInstanceOf(RemoteException.class)
                    .hasMessage(message);
        } finally {
            repo.close();
        }
    }

    @Test
    void fileUrlPathsAreDecodedOnceAndCutAtHashAndQuery() throws Exception {
        String oid = sha256(BODY);
        for (String[] c : new String[][] {{"sp ace", "sp%20ace"}, {"sp ace", "sp ace"}, {"%20", "%2520"}, {"\uD55C", "%ED%95%9C"},
                {"\uD55C", "\uD55C"}, {"%zz", "%zz"}, {"h", "h#x"}, {"h", "h?x"}, {"#", "%23"}}) {
            Path root = work.resolve("u/" + c[0]);
            Path file = root.resolve(oid.substring(0, 2)).resolve(oid.substring(2));
            Files.createDirectories(file.getParent());
            Files.write(file, BODY);
            String base = work.resolve("u").toString();
            for (String url : List.of("file://" + base + "/" + c[1], "file:" + base + "/" + c[1], "file:///" + base + "/" + c[1])) {
                SafeFiles.deleteTree(work.resolve("dst/.hg/store/lfs"));
                OpenRepo repo = open("");
                try {
                    var p = params(repo, "ssh://u@127.0.0.1:1/repo");
                    p.lfsUrl = url;
                    assertThat(RemotePull.fetchObjects(p, List.of(want(oid))).failures()).as(url).isEmpty();
                } finally {
                    repo.close();
                }
            }
            SafeFiles.deleteTree(work.resolve("u"));
        }
    }

    @Test
    void relativeAndEmptyFilePathsAreRefusedAndUpperCaseFileIsUnknown() throws Exception {
        String oid = sha256(BODY);
        for (String url : List.of("file:rel", "file:./rel", "file://", "file:", "file://localhost")) {
            assertRefused(url, oid, "lfs: invalid file url");
        }
        assertRefused("FILE:///tmp", oid, "lfs: unknown url scheme: FILE");
    }

    @Test
    void anInvalidRetryIsAConfigErrorOverHttpButIgnoredForAFolder() throws Exception {
        startFlaky(0);
        assertThatThrownBy(() -> fetchOverHttp("retry=x\n")).isInstanceOf(RemoteException.class)
                .hasMessage("config error: lfs.retry is not a valid integer ('x')");
        String oid = sha256(BODY);
        Path root = objectsFolder(oid, BODY);
        OpenRepo repo = open("[lfs]\nretry=x\nurl=file://" + root + "\n");
        try {
            assertThat(RemotePull.fetchObjects(params(repo, "ssh://u@127.0.0.1:1/repo"), List.of(want(oid))).failures()).isEmpty();
        } finally {
            repo.close();
        }
    }
}
