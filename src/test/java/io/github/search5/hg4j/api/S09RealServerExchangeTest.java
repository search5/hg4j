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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.ObjectKind;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.UnfetchedObject;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V28: exchange in which this library's client receives largefile and LFS objects from a real hg (standard 7.2 and Rust 7.2.4)
 * server with the largefiles and lfs extensions enabled (HTTP: {@code hg serve}, SSH: {@code hg -R path serve --stdio}) (S08 R-90,
 * R-93). The received repository is checked with real hg and compared with what a real hg client receives from the same server.
 * hg's user caches (largefiles.usercache, lfs.usercache) and XDG_CACHE_HOME are redirected into the test folder.
 */
@Tag("serial")
class S09RealServerExchangeTest {
    private static final String PY = "/usr/bin/hg";
    private static final String RUST = TestHg.RUST;

    private static Path work;
    private static Path srv;
    private static byte[] v1;
    private static byte[] v2;
    private static byte[] other;
    private static byte[] lfs1;
    private static byte[] lfs2;
    private static String shaV1;
    private static String shaV2;
    private static String shaOther;
    private static String oidLfs1;
    private static String oidLfs2;

    // ---- helpers

    private record Run(int code, String out) {}

    private static Run hg(String bin, Path cwd, Path home, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "hg", bin, "--traceback",
                "--config", "format.use-persistent-nodemap=false", "--config", "storage.revlog.persistent-nodemap.slow-path=allow",
                "--config", "extensions.largefiles=", "--config", "extensions.lfs=", "--config",
                "largefiles.usercache=" + home.resolve("lfuc"), "--config", "lfs.usercache=" + home.resolve("lfsuc"), "--config",
                "lfs.track=size('>100')", "--config", "ui.username=t"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HGRCPATH", "", "HGPLAIN", "1", "TZ", "UTC", "LC_ALL", "C.UTF-8",
                "HOME", home.toString(), "XDG_CACHE_HOME", home.resolve("xdg").toString()));
        Process p = pb.start();
        byte[] o = p.getInputStream().readAllBytes();
        if (!p.waitFor(300, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return new Run(p.exitValue(), new String(o, StandardCharsets.UTF_8));
    }

    private static String ok(Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out()).isZero();
        assertThat(r.out()).as(what).doesNotContain("Traceback");
        return r.out();
    }

    private static byte[] random(int n, long seed) {
        byte[] b = new byte[n];
        new Random(seed).nextBytes(b);
        return b;
    }

    private static String hex(String alg, byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(alg).digest(b));
    }

    private static Path home(String name) throws IOException {
        Path h = work.resolve("home-" + name);
        Files.createDirectories(h.resolve("xdg"));
        return h;
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path d = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(d);
                } else {
                    Files.copy(p, d);
                }
            }
        }
    }

    private static Set<String> names(Path dir, String regex) throws IOException {
        Set<String> out = new TreeSet<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.walk(dir)) {
                s.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).filter(n -> n.matches(regex)).forEach(out::add);
            }
        }
        return out;
    }

    /** The oids in the LFS object folder ({@code <first two characters>/<rest>}). */
    private static Set<String> oids(Path dir) throws IOException {
        Set<String> out = new TreeSet<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.walk(dir)) {
                s.filter(Files::isRegularFile).map(p -> p.getParent().getFileName().toString() + p.getFileName()).forEach(out::add);
            }
        }
        return out;
    }

    private static String serverRc(Path srvHome) {
        return "[extensions]\nlargefiles =\nlfs =\n[largefiles]\nusercache = " + srvHome.resolve("lfuc") + "\n[lfs]\nusercache = "
                + srvHome.resolve("lfsuc") + "\ntrack = size('>100')\n[web]\nallow-push = *\npush_ssl = false\n"
                + "[format]\nuse-persistent-nodemap = false\n[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";
    }

    @BeforeAll
    static void build() throws Exception {
        assumeThat(Files.isExecutable(Path.of(PY))).isTrue();
        work = SafeFiles.newTempDir("v28-");
        Path h = home("build");
        srv = work.resolve("srv");
        ok(hg(PY, work, h, "init", srv.toString()), "init");
        Files.writeString(srv.resolve(".hg/hgrc"), serverRc(h));
        v1 = random(300_000, 1);
        v2 = random(200_000, 2);
        other = random(50_000, 3);
        lfs1 = random(4000, 4);
        lfs2 = random(5000, 5);
        shaV1 = hex("SHA-1", v1);
        shaV2 = hex("SHA-1", v2);
        shaOther = hex("SHA-1", other);
        oidLfs1 = hex("SHA-256", lfs1);
        oidLfs2 = hex("SHA-256", lfs2);
        Files.write(srv.resolve("big.bin"), v1);
        Files.writeString(srv.resolve("small.txt"), "small\n");
        ok(hg(PY, srv, h, "add", "--large", "big.bin"), "add");
        ok(hg(PY, srv, h, "add", "small.txt"), "add");
        ok(hg(PY, srv, h, "commit", "-m", "one", "-d", "0 0"), "c1");
        Files.write(srv.resolve("big.bin"), v2);
        Files.write(srv.resolve("other.bin"), other);
        Files.write(srv.resolve("data.lfs"), lfs1);
        ok(hg(PY, srv, h, "add", "--large", "other.bin"), "add");
        ok(hg(PY, srv, h, "add", "data.lfs"), "add");
        ok(hg(PY, srv, h, "commit", "-m", "two", "-d", "1 0"), "c2");
        Files.write(srv.resolve("data.lfs"), lfs2);
        ok(hg(PY, srv, h, "commit", "-m", "three", "-d", "2 0"), "c3");
        // empty both user caches so the server cannot use them (only objects inside the repository are served; caches are tested separately)
        SafeFiles.deleteTree(h.resolve("lfuc"));
        SafeFiles.deleteTree(h.resolve("lfsuc"));
        assertThat(names(srv.resolve(".hg/largefiles"), "[0-9a-f]{40}")).containsExactlyInAnyOrder(shaV1, shaV2, shaOther);
        assertThat(oids(srv.resolve(".hg/store/lfs/objects"))).containsExactlyInAnyOrder(oidLfs1, oidLfs2);
    }

    @AfterAll
    static void tearDown() throws IOException {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    // ---- server copies

    /** A copy of the server repository (with its own, empty user cache folder). */
    private static Path copyOfServer(String name) throws Exception {
        Path dst = work.resolve(name);
        copyTree(srv, dst);
        Files.writeString(dst.resolve(".hg/hgrc"), serverRc(home("srv-" + name)));
        return dst;
    }

    private interface Remote extends AutoCloseable {
        String url();

        String lfsUrl();

        @Override
        void close();
    }

    private static Remote http(String bin, Path repo) throws Exception {
        RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(bin, work, repo, List.of());
        return new Remote() {
            public String url() {
                return "http://127.0.0.1:" + serve.port + "/";
            }

            public String lfsUrl() {
                return null;
            }

            public void close() {
                serve.close();
            }
        };
    }

    private static final class Ssh implements Remote {
        final RemoteFixtures.SshHg ssh;
        final RemoteFixtures.HgServe lfsServe;
        final String rel;

        Ssh(String bin, Path repo) throws Exception {
            ssh = new RemoteFixtures.SshHg(work);
            ssh.hgBinary = bin;
            lfsServe = new RemoteFixtures.HgServe(bin, work, repo, List.of());
            rel = work.relativize(repo).toString();
        }

        public String url() {
            return "ssh://u@127.0.0.1:" + ssh.port + "/" + rel;
        }

        /** LFS objects do not travel over SSH (L-39), so the HTTP server address of the same repository is supplied. */
        public String lfsUrl() {
            return "http://127.0.0.1:" + lfsServe.port + "/.git/info/lfs";
        }

        public void close() {
            ssh.close();
            lfsServe.close();
        }
    }

    // ---- our client

    private static PullResult ourPull(Remote remote, Path target) throws Exception {
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        io.github.search5.hg4j.api.Hg.init().setDirectory(target).call().close();
        try (io.github.search5.hg4j.api.Hg h = io.github.search5.hg4j.api.Hg.open(target, OpenOptions.defaults().environment(env))) {
            PullCommand c = h.pull().setSource(remote.url()).setFetchObjects(true).setTimeout(Duration.ofSeconds(120));
            if (remote instanceof Ssh s) {
                c.setCredentials(Credentials.sshKey("u", s.ssh.clientKeyFile, null,
                        new SshHostVerification.PinnedFingerprints(Set.of(s.ssh.hostFingerprint))));
                c.setLfsUrl(remote.lfsUrl());
            }
            return c.call();
        }
    }

    private static void check(String bin, boolean overSsh, Path repo, Set<String> expectLf, Set<String> expectLfs) throws Exception {
        Path target = work.resolve("t-" + (bin.equals(PY) ? "py" : "rust") + (overSsh ? "-ssh" : "-http") + "-" + repo.getFileName());
        PullResult r;
        try (Remote remote = overSsh ? new Ssh(bin, repo) : http(bin, repo)) {
            r = ourPull(remote, target);
        }
        assertThat(r.newNodes()).hasSize(3);
        assertThat(r.unfetchedObjects()).as("못 받은 객체").isEmpty();
        assertThat(names(target.resolve(".hg/largefiles"), "[0-9a-f]{40}")).isEqualTo(expectLf);
        assertThat(oids(target.resolve(".hg/store/lfs/objects"))).isEqualTo(expectLfs);
        for (String sha : expectLf) {
            assertThat(hex("SHA-1", Files.readAllBytes(target.resolve(".hg/largefiles").resolve(sha)))).isEqualTo(sha);
        }
        // real hg reads the received repository: verify and the largefiles check; updating produces the content (the cache is in the test folder)
        Path h = home("client-" + target.getFileName());
        ok(hg(PY, target, h, "-R", target.toString(), "verify", "-q"), "verify");
        ok(hg(PY, target, h, "-R", target.toString(), "verify", "--large", "--lfa", "-q"), "verify --large --lfa");
        ok(hg(PY, target, h, "-R", target.toString(), "update", "-r", "tip"), "update");
        assertThat(Files.readAllBytes(target.resolve("big.bin"))).isEqualTo(v2);
        assertThat(Files.readAllBytes(target.resolve("other.bin"))).isEqualTo(other);
        assertThat(Files.readAllBytes(target.resolve("data.lfs"))).isEqualTo(lfs2);
        ok(hg(PY, target, h, "-R", target.toString(), "update", "-r", "0"), "update 0");
        assertThat(Files.readAllBytes(target.resolve("big.bin"))).isEqualTo(v1);
    }

    private static Set<String> set(String... s) {
        return new TreeSet<>(List.of(s));
    }

    // ---- tests

    @Test
    void ourClientReceivesLargefilesAndLfsFromPythonServeOverHttp() throws Exception {
        check(PY, false, srv, set(shaV1, shaV2, shaOther), set(oidLfs1, oidLfs2));
    }

    @Test
    void ourClientReceivesLargefilesAndLfsFromPythonServeStdioOverSsh() throws Exception {
        check(PY, true, srv, set(shaV1, shaV2, shaOther), set(oidLfs1, oidLfs2));
    }

    @Test
    void ourClientReceivesLargefilesAndLfsFromRustServeOverHttp() throws Exception {
        assumeThat(Files.isExecutable(Path.of(RUST))).isTrue();
        check(RUST, false, srv, set(shaV1, shaV2, shaOther), set(oidLfs1, oidLfs2));
    }

    @Test
    void ourClientReceivesLargefilesAndLfsFromRustServeStdioOverSsh() throws Exception {
        assumeThat(Files.isExecutable(Path.of(RUST))).isTrue();
        check(RUST, true, srv, set(shaV1, shaV2, shaOther), set(oidLfs1, oidLfs2));
    }

    /** What a real hg client receives from the same server (the objects used by the top revision) is a subset of what we received. */
    @Test
    void realClientsReceiveASubsetOfWhatOurClientReceives() throws Exception {
        for (String bin : new String[] {PY, RUST}) {
            if (!Files.isExecutable(Path.of(bin))) {
                continue;
            }
            try (Remote remote = http(bin, srv)) {
                Path dst = work.resolve("real-" + (bin.equals(PY) ? "py" : "rust"));
                Path h = home("real-" + dst.getFileName());
                ok(hg(bin, work, h, "clone", remote.url(), dst.toString()), "clone");
                assertThat(Files.readAllBytes(dst.resolve("big.bin"))).isEqualTo(v2);
                assertThat(Files.readAllBytes(dst.resolve("data.lfs"))).isEqualTo(lfs2);
                assertThat(names(dst.resolve(".hg/largefiles"), "[0-9a-f]{40}")).isSubsetOf(set(shaV1, shaV2, shaOther))
                        .contains(shaV2, shaOther);
                assertThat(oids(dst.resolve(".hg/store/lfs/objects"))).isSubsetOf(set(oidLfs1, oidLfs2))
                        .contains(oidLfs2);
            }
        }
    }

    /** When the server lacks one largefile (statlfile answers 1), only that object is reported as not received and the pull succeeds. */
    @Test
    void aLargefileMissingOnTheServerIsListedAndTheRestIsReceived() throws Exception {
        Path bad = copyOfServer("srv-missing");
        Files.delete(bad.resolve(".hg/largefiles").resolve(shaV1));
        for (boolean overSsh : new boolean[] {false, true}) {
            Path target = work.resolve("t-missing-" + overSsh);
            PullResult r;
            try (Remote remote = overSsh ? new Ssh(PY, bad) : http(PY, bad)) {
                r = ourPull(remote, target);
            }
            assertThat(r.newNodes()).hasSize(3);
            assertThat(r.unfetchedObjects()).extracting(UnfetchedObject::kind, UnfetchedObject::id, UnfetchedObject::reason)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(ObjectKind.LARGEFILE, shaV1,
                            UnfetchedObject.Reason.MISSING_AT_SOURCE));
            assertThat(names(target.resolve(".hg/largefiles"), "[0-9a-f]{40}")).isEqualTo(set(shaV2, shaOther));
            assertThat(names(target.resolve(".hg/largefiles"), ".*\\.tmp.*|.*part.*")).isEmpty();
        }
    }

    /** When the server's largefile content differs from its hash, the receiver rejects it by SHA-1 and leaves nothing in the repository. */
    @Test
    void aCorruptLargefileOnTheServerIsRejectedByTheClientAndNotKept() throws Exception {
        Path bad = copyOfServer("srv-corrupt");
        Path f = bad.resolve(".hg/largefiles").resolve(shaV2);
        byte[] c = Files.readAllBytes(f);
        c[10] ^= 0x55;
        Files.write(f, c);
        for (boolean overSsh : new boolean[] {false, true}) {
            Path target = work.resolve("t-corrupt-" + overSsh);
            PullResult r;
            try (Remote remote = overSsh ? new Ssh(PY, bad) : http(PY, bad)) {
                r = ourPull(remote, target);
            }
            assertThat(r.newNodes()).hasSize(3);
            assertThat(r.unfetchedObjects()).extracting(UnfetchedObject::id, UnfetchedObject::reason)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(shaV2, UnfetchedObject.Reason.MISMATCH));
            assertThat(names(target.resolve(".hg/largefiles"), "[0-9a-f]{40}")).isEqualTo(set(shaV1, shaOther));
        }
    }

    /** When the server has no LFS object, batch answers with a per-object error and only that object is reported as not received. */
    @Test
    void anLfsObjectMissingOnTheServerIsListed() throws Exception {
        Path bad = copyOfServer("srv-lfsmissing");
        Files.delete(bad.resolve(".hg/store/lfs/objects").resolve(oidLfs1.substring(0, 2)).resolve(oidLfs1.substring(2)));
        Path target = work.resolve("t-lfsmissing");
        PullResult r;
        try (Remote remote = http(PY, bad)) {
            r = ourPull(remote, target);
        }
        assertThat(r.newNodes()).hasSize(3);
        assertThat(r.unfetchedObjects()).extracting(UnfetchedObject::kind, UnfetchedObject::id)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(ObjectKind.LFS, oidLfs1));
        assertThat(oids(target.resolve(".hg/store/lfs/objects"))).isEqualTo(set(oidLfs2));
    }

    // ---- interruptions while receiving, changes on the server side, concurrent receiving, the lfpull set

    private static HgEnvironment localEnv() {
        return HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
    }

    private static io.github.search5.hg4j.model.FetchObjectsResult fetch(Path target, String url) throws Exception {
        try (io.github.search5.hg4j.api.Hg h = io.github.search5.hg4j.api.Hg.open(target, OpenOptions.defaults().environment(localEnv()))) {
            return h.fetchObjects().setSource(url).setTimeout(Duration.ofSeconds(120)).call();
        }
    }

    private static Path pullWithoutObjects(String url, String name) throws Exception {
        Path target = work.resolve(name);
        io.github.search5.hg4j.api.Hg.init().setDirectory(target).call().close();
        try (io.github.search5.hg4j.api.Hg h = io.github.search5.hg4j.api.Hg.open(target, OpenOptions.defaults().environment(localEnv()))) {
            h.pull().setSource(url).setFetchObjects(false).call();
        }
        return target;
    }

    private static List<String> allFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    /** When the getlfile body of a real hg server is cut off midway, only that object is DISCONNECTED and the rest are received; receiving again fills it in. */
    @Test
    void aGetlfileCutInTheMiddleIsReportedAsDisconnectedAndARetryWorks() throws Exception {
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(PY, work, srv, List.of());
                TamperProxy proxy = new TamperProxy(serve.port, Set.of("batch"), Map.of(), "getlfile", 20_000).cutOneConnectionOnly()) {
            String url = "http://127.0.0.1:" + proxy.port + "/";
            Path target = pullWithoutObjects(url, "t-cut");
            var r = fetch(target, url);
            assertThat(r.unfetchedObjects()).extracting(UnfetchedObject::kind, UnfetchedObject::reason)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(ObjectKind.LARGEFILE, UnfetchedObject.Reason.DISCONNECTED));
            String failed = r.unfetchedObjects().get(0).id();
            Set<String> rest = set(shaV1, shaV2, shaOther);
            rest.remove(failed);
            assertThat(allFiles(target.resolve(".hg/largefiles"))).containsExactlyElementsOf(rest);
            assertThat(fetch(target, url).unfetchedObjects()).isEmpty();
            assertThat(allFiles(target.resolve(".hg/largefiles"))).containsExactlyElementsOf(set(shaV1, shaV2, shaOther));
        }
    }

    /** When the getlfile body is cut off midway over SSH, no wrong content remains and all objects not received are reported; receiving again fills them in. */
    @Test
    void aGetlfileCutInTheMiddleOverSshKeepsNothingWrongAndARetryWorks() throws Exception {
        java.util.concurrent.atomic.AtomicLong allowance = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
        RemoteFixtures.Backend backend = (cmd, in, out, err) -> {
            ProcessBuilder pb = new ProcessBuilder(PY, "-R", srv.toString(), "serve", "--stdio");
            pb.environment().put("HGRCPATH", "/dev/null");
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process p = pb.start();
            Thread feed = new Thread(() -> {
                try (var to = p.getOutputStream()) {
                    byte[] b = new byte[4096];
                    for (int n; (n = in.read(b)) >= 0;) {
                        to.write(b, 0, n);
                        to.flush();
                    }
                } catch (IOException e) {
                    // the connection closed
                }
            });
            feed.setDaemon(true);
            feed.start();
            try {
                byte[] b = new byte[4096];
                long sent = 0;
                for (int n; (n = p.getInputStream().read(b)) >= 0;) {
                    int pass = (int) Math.min(n, allowance.get() - sent);
                    out.write(b, 0, pass);
                    out.flush();
                    sent += pass;
                    if (pass < n) {
                        return;
                    }
                }
            } finally {
                p.destroyForcibly();
            }
        };
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, backend)) {
            Credentials key = Credentials.sshKey("u", ssh.clientKeyFile, null,
                    new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
            String url = "ssh://u@127.0.0.1:" + ssh.port + "/srv";
            Path target = work.resolve("t-sshcut");
            io.github.search5.hg4j.api.Hg.init().setDirectory(target).call().close();
            try (var h = io.github.search5.hg4j.api.Hg.open(target, OpenOptions.defaults().environment(localEnv()))) {
                h.pull().setSource(url).setCredentials(key).setFetchObjects(false).call();
                allowance.set(60_000); // cut inside the body of the first largefile (200,000 bytes or more)
                var cut = h.fetchObjects().setSource(url).setCredentials(key).setTimeout(Duration.ofSeconds(60)).call();
                List<String> kept = allFiles(target.resolve(".hg/largefiles"));
                for (String name : kept) {
                    assertThat(hex("SHA-1", Files.readAllBytes(target.resolve(".hg/largefiles").resolve(name)))).isEqualTo(name);
                }
                Set<String> accounted = new java.util.HashSet<>(kept);
                cut.unfetchedObjects().stream().filter(u -> u.kind() == ObjectKind.LARGEFILE).forEach(u -> accounted.add(u.id()));
                assertThat(accounted).isEqualTo(set(shaV1, shaV2, shaOther));
                assertThat(kept).hasSizeLessThan(3);
                allowance.set(Long.MAX_VALUE);
                h.fetchObjects().setSource(url).setCredentials(key).setTimeout(Duration.ofSeconds(60)).call();
                assertThat(allFiles(target.resolve(".hg/largefiles"))).containsExactlyElementsOf(set(shaV1, shaV2, shaOther));
            }
        }
    }

    /** If the server's object becomes shorter, changes or disappears between statlfile and getlfile, no wrong content remains and only that object is not received. */
    @Test
    void aLargefileChangedOnTheServerWhileBeingReceivedIsNeverKept() throws Exception {
        for (String how : new String[] {"shorter", "longer", "other", "gone"}) {
            Path repo = copyOfServer("srv-change-" + how);
            Path victim = repo.resolve(".hg/largefiles").resolve(shaV2);
            Runnable change = () -> {
                try {
                    if (!Files.exists(victim)) {
                        return;
                    }
                    switch (how) {
                        case "shorter" -> Files.write(victim, java.util.Arrays.copyOf(v2, 100));
                        case "longer" -> Files.write(victim, java.util.Arrays.copyOf(v2, v2.length + 7));
                        case "other" -> Files.write(victim, random(v2.length, 99));
                        default -> Files.delete(victim);
                    }
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            };
            // the change is made before getlfile, not before the first statlfile; it also fires for getlfile calls other than v2, but the v2 statlfile answer may already be 0
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(PY, work, repo, List.of());
                    TamperProxy proxy = new TamperProxy(serve.port, Set.of("batch"), Map.of(), null, 0).before("getlfile", change)) {
                String url = "http://127.0.0.1:" + proxy.port + "/";
                Path target = pullWithoutObjects(url, "t-change-" + how);
                var r = fetch(target, url);
                assertThat(r.unfetchedObjects()).as(how).extracting(UnfetchedObject::id).containsExactly(shaV2);
                assertThat(allFiles(target.resolve(".hg/largefiles"))).as(how).containsExactlyElementsOf(set(shaV1, shaOther));
            }
        }
    }

    /** When two calls receive the same objects into the same repository concurrently, both succeed, the objects are intact and no temporary file remains. */
    @Test
    void twoConcurrentFetchesOfTheSameObjectsFromARealServerBothSucceed() throws Exception {
        try (Remote remote = http(PY, srv)) {
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                for (int round = 0; round < 5; round++) {
                    Path target = pullWithoutObjects(remote.url(), "t-both-" + round);
                    java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
                    java.util.concurrent.Callable<List<UnfetchedObject>> one = () -> {
                        start.await(60, TimeUnit.SECONDS);
                        return fetch(target, remote.url()).unfetchedObjects();
                    };
                    for (var f : pool.invokeAll(List.of(one, one), 180, TimeUnit.SECONDS)) {
                        assertThat(f.get()).isEmpty();
                    }
                    assertThat(allFiles(target.resolve(".hg/largefiles"))).containsExactlyElementsOf(set(shaV1, shaV2, shaOther));
                    assertThat(allFiles(target.resolve(".hg/store/lfs"))).containsExactlyInAnyOrder(oidLfs1.substring(2),
                            oidLfs2.substring(2));
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /** The set of largefiles received by real hg's {@code lfpull -r "all()"} equals the set of largefiles of {@code fetchObjects}. */
    @Test
    void lfpullOfAllRevisionsReceivesTheSameLargefilesAsFetchObjects() throws Exception {
        try (Remote remote = http(PY, srv)) {
            Path h = home("lfpull");
            Path dst = work.resolve("real-lfpull");
            ok(hg(PY, work, h, "clone", "-U", remote.url(), dst.toString()), "clone -U");
            ok(hg(PY, dst, h, "lfpull", "-r", "all()"), "lfpull");
            Path target = pullWithoutObjects(remote.url(), "t-lfpull");
            assertThat(fetch(target, remote.url()).unfetchedObjects()).isEmpty();
            assertThat(names(target.resolve(".hg/largefiles"), "[0-9a-f]{40}"))
                    .isEqualTo(names(dst.resolve(".hg/largefiles"), "[0-9a-f]{40}")).hasSize(3);
        }
    }

    // ---- wire comparison: the same SSH input is sent to two versions of hg and to our server, and the standard outputs are compared

    private static String frame(String cmd, String... kv) {
        StringBuilder s = new StringBuilder(cmd + "\n");
        for (int i = 0; i < kv.length; i += 2) {
            s.append(kv[i]).append(' ').append(kv[i + 1].length()).append('\n').append(kv[i + 1]);
        }
        return s.toString();
    }

    private static byte[] realStdio(String bin, Path repo, String input) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" -R \"$1\" serve --stdio", bin,
                repo.toString()));
        Path h = home("wire-" + (bin.equals(PY) ? "py" : "rust"));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile());
        pb.environment().clear();
        pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HGRCPATH", "", "HGPLAIN", "1", "LC_ALL", "C", "HOME", h.toString(),
                "XDG_CACHE_HOME", h.resolve("xdg").toString()));
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        p.getOutputStream().write(input.getBytes(StandardCharsets.ISO_8859_1));
        p.getOutputStream().close();
        byte[] o = p.getInputStream().readAllBytes();
        p.waitFor(60, TimeUnit.SECONDS);
        return o;
    }

    private static byte[] ourStdio(Path repo, String input) throws Exception {
        try (io.github.search5.hg4j.api.Hg h = io.github.search5.hg4j.api.Hg.open(repo)) {
            var server = io.github.search5.hg4j.server.HgSshServer.builder(h, io.github.search5.hg4j.server.HgServerPolicy.defaults())
                    .build();
            var out = new java.io.ByteArrayOutputStream();
            server.handle(new java.io.ByteArrayInputStream(input.getBytes(StandardCharsets.ISO_8859_1)), out,
                    new java.io.ByteArrayOutputStream(), false);
            return out.toByteArray();
        }
    }

    /**
     * For objects that the real largefiles server has, lacks, or holds with corrupted content, the bytes of the answers to {@code statlfile},
     * {@code getlfile}, {@code lheads} and {@code heads} are the same for the two hg versions and our server (S05 W-45 to W-47, S09
     * section G). There are two intentional differences: for an object with corrupted content, {@code statlfile} is 0 in hg and 2 in
     * ours (D-13); and on a case-insensitive file system, {@code statlfile} for an upper-case hash is 0 in hg and 2 in ours.
     */
    @Test
    void largefilesWireAnswersAreByteIdenticalToBothHgBuilds() throws Exception {
        Path repo = copyOfServer("srv-wire");
        Path corrupt = repo.resolve(".hg/largefiles").resolve(shaV2);
        byte[] c = Files.readAllBytes(corrupt);
        c[7] ^= 0x33;
        Files.write(corrupt, c);
        String zero = "0".repeat(40);
        Map<String, String> in = new java.util.LinkedHashMap<>();
        in.put("heads", "heads\n");
        in.put("lheads", "lheads\nheads\n");
        in.put("statlfile-present", frame("statlfile", "sha", shaV1) + "heads\n");
        in.put("statlfile-missing", frame("statlfile", "sha", zero) + "heads\n");
        in.put("statlfile-corrupt", frame("statlfile", "sha", shaV2) + "heads\n");
        in.put("statlfile-short", frame("statlfile", "sha", "abc") + "heads\n");
        in.put("statlfile-upper", frame("statlfile", "sha", shaV1.toUpperCase(java.util.Locale.ROOT)) + "heads\n");
        in.put("getlfile-present", frame("getlfile", "sha", shaOther) + "heads\n");
        in.put("getlfile-corrupt", frame("getlfile", "sha", shaV2) + "heads\n");
        in.put("getlfile-missing", frame("getlfile", "sha", zero) + "heads\n");
        in.put("getlfile-short", frame("getlfile", "sha", "abc") + "heads\n");
        in.put("hello-capabilities", "hello\ncapabilities\n");
        List<String> diffs = new ArrayList<>();
        for (Map.Entry<String, String> e : in.entrySet()) {
            byte[] py = realStdio(PY, repo, e.getValue());
            byte[] us = ourStdio(repo, e.getValue());
            if (e.getKey().equals("statlfile-corrupt")) {
                // settled intentional difference D-13: hg does not look at the hash and answers 0, we verify the content and answer 2
                assertThat(show(py)).isEqualTo("5B:2\\n0\\n\\n");
                assertThat(show(us)).isEqualTo("5B:2\\n2\\n\\n");
            } else if (e.getKey().equals("statlfile-upper") && Files.exists(repo.resolve(".HG"))) {
                // on a case-insensitive file system hg finds the file for an upper-case hash too and answers 0, whereas we treat only lower case as the name regardless of the file system and answer 2 (section 181)
                assertThat(show(py)).isEqualTo("5B:2\\n0\\n\\n");
                assertThat(show(us)).isEqualTo("5B:2\\n2\\n\\n");
            } else if (!java.util.Arrays.equals(py, us)) {
                diffs.add(e.getKey() + ": py=" + show(py) + " ours=" + show(us));
            }
            if (Files.isExecutable(Path.of(RUST))) {
                byte[] rs = realStdio(RUST, repo, e.getValue());
                if (!java.util.Arrays.equals(py, rs)) {
                    diffs.add(e.getKey() + ": py=" + show(py) + " rust=" + show(rs));
                }
            }
        }
        assertThat(diffs).isEmpty();
    }

    private static String show(byte[] b) {
        String s = new String(b, 0, Math.min(b.length, 160), StandardCharsets.ISO_8859_1).replace("\n", "\\n");
        return b.length + "B:" + s;
    }
}
