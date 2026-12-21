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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.config.ConfigLoader;
import io.github.search5.hg4j.internal.config.RepoFacts;
import io.github.search5.hg4j.internal.config.ServerCapabilities;
import io.github.search5.hg4j.internal.config.ServerSettings;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.repo.ServerFeatures;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Pins down places where the documentation claims {@code hg 7.2} behavior but no test compared it with hg directly. Every test runs a real hg 7.2 as a black box, one process at a time,
 * under {@code ulimit -v 4000000} with {@code HGRCPATH=}; where this library has a corresponding behavior, the same input is compared, otherwise only the hg observation is pinned.
 * Wherever the documentation names an intentional difference, the difference is asserted explicitly (marked by {@code Intentionally} in the test name or by the assertion description).
 *
 * <p>Source references: A S08 R-6 and the phase description of PullCommand, B S08 R-52 and S09 R-90a (D-23), D S02 A-64 and A-66a, E S13 W-1,
 * F S06 4.2 (C-1), G S08 R-86 (D-15), H S08 R3b2-20, I S12 S-12, J S11 H-7b, K S11 H-6 and section 3, L S03 5.2 and S05 W-24, M S03 5.2 and S04 section 10,
 * N S03 258, O wording items of the individual units, P S12 S-16.
 */
class DocClaimsHgTest {
    private static final String HG = "/usr/bin/hg";

    private record Out(int rc, String out) {}

    private static void assumeHg() {
        assumeTrue(Files.isExecutable(Path.of(HG)));
    }

    // ---- helpers

    private static Out hg(Path cwd, String... args) throws Exception {
        return hgEnv(cwd, Map.of(), args);
    }

    private static Out hgEnv(Path cwd, Map<String, String> env, String... args) throws Exception {
        ProcessBuilder pb = RemoteFixtures.hgProcess(cwd, List.of(args));
        pb.environment().putAll(env);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        byte[] o = p.getInputStream().readAllBytes();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return new Out(p.exitValue(), new String(o, StandardCharsets.UTF_8));
    }

    private static Out ok(Out o) {
        assertThat(o.rc()).as(o.out()).isZero();
        return o;
    }

    private static Path init(Path w, String name) throws Exception {
        ok(hg(w, "init", name));
        return w.resolve(name);
    }

    private static void commit(Path repo, String file, String content, String msg) throws Exception {
        Path f = repo.resolve(file);
        if (f.getParent() != null) {
            Files.createDirectories(f.getParent());
        }
        Files.writeString(f, content);
        ok(hg(repo, "add", file));
        ok(hg(repo, "commit", "-m", msg, "-d", "0 0"));
    }

    private static String node(Path repo, String rev) throws Exception {
        return ok(hg(repo, "log", "-r", rev, "-T", "{node}")).out().trim();
    }

    /** Returns the description and phase of every revision, sorted and joined into one line such as "A public,B draft". */
    private static String phases(Path repo) throws Exception {
        List<String> l = new ArrayList<>(ok(hg(repo, "log", "-T", "{desc} {phase}\\n")).out().lines().toList());
        Collections.sort(l);
        return String.join(",", l);
    }

    private static OpenOptions opts() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").allowLocalSources(true).build()).build());
    }

    private static String url(RemoteFixtures.HgServe s) {
        return "http://127.0.0.1:" + s.port + "/";
    }

    // ---- A. phase transitions on pull (non-publishing server)

    @Test
    void pullFromANonPublishingRemoteMovesPhasesLikeHg() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcA-");
        try {
            Path base = init(w, "base");
            commit(base, "a", "A\n", "A");
            for (String n : List.of("B", "C", "D")) {
                ok(hg(base, "update", "-q", "-r", "null"));
                commit(base, n.toLowerCase(), n + "\n", n);
            }
            Path local = w.resolve("local");
            S08VectorTest.copyTree(base, local);
            ok(hg(local, "phase", "-p", "-r", "0"));
            ok(hg(local, "phase", "-s", "-f", "-r", "1"));
            assertThat(phases(local)).isEqualTo("A public,B secret,C draft,D draft");
            Path remote = w.resolve("remote");
            S08VectorTest.copyTree(base, remote);
            Files.writeString(remote.resolve(".hg/hgrc"), "[phases]\npublish=false\n");
            ok(hg(remote, "phase", "-p", "-r", "2", "-r", "3"));
            assertThat(phases(remote)).isEqualTo("A draft,B draft,C public,D public");
            Path viaHg = w.resolve("viaHg");
            Path viaLib = w.resolve("viaLib");
            S08VectorTest.copyTree(local, viaHg);
            S08VectorTest.copyTree(local, viaLib);
            try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, remote, List.of())) {
                ok(hg(viaHg, "pull", url(s)));
                try (Hg h = Hg.open(viaLib, opts()).includingSecret()) {
                    h.pull().setSource(url(s)).call();
                }
            }
            assertThat(phases(viaHg)).as("hg 7.2 관찰값").isEqualTo("A public,B draft,C public,D public");
            assertThat(phases(viaLib)).as("이 라이브러리").isEqualTo(phases(viaHg));
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- B. pulling from an lfs repository: lfs.url=null:// and a pull without the lfs extension

    @Test
    void lfsRepositoryPullWithNullUrlAndWithoutTheExtension() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcB-");
        try {
            Path srv = init(w, "srv");
            Files.writeString(srv.resolve(".hg/hgrc"),
                    "[extensions]\nlfs=\n[lfs]\nthreshold=5\nusercache=" + w.resolve("uc") + "\n[experimental]\nlfs.disableusercache=true\n");
            commit(srv, "a", "hello lfs content\n", "0");
            try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, srv, List.of())) {
                // without the extension the pull is refused and no revision is left in the repository
                Path c1 = init(w, "c1");
                Out o1 = hg(c1, "pull", url(s));
                assertThat(o1.rc()).isNotZero();
                assertThat(o1.out()).contains("abort: missing processor for flag '0x2000'");
                assertThat(hg(c1, "log", "-T", "{rev} ").out().trim()).isEmpty();
                // with the extension enabled the pull succeeds and lfs is added to store/requires
                Path c2 = init(w, "c2");
                ok(hg(c2, "pull", url(s), "--config", "extensions.lfs="));
                assertThat(Files.readAllLines(c2.resolve(".hg/store/requires"))).contains("lfs");
                // with lfs.url=null:// no objects are fetched and the pull succeeds, .hg/store/lfs does not exist, and reading the content fails while looking for the object
                Path c3 = init(w, "c3");
                String[] cfg = {"--config", "extensions.lfs=", "--config", "lfs.url=null://"};
                List<String> pull = new ArrayList<>(List.of("pull", url(s)));
                pull.addAll(List.of(cfg));
                ok(hg(c3, pull.toArray(String[]::new)));
                assertThat(c3.resolve(".hg/store/lfs")).doesNotExist();
                List<String> cat = new ArrayList<>(List.of("cat", "-r", "0", "a"));
                cat.addAll(List.of(cfg));
                Out o3 = hg(c3, cat.toArray(String[]::new));
                assertThat(o3.rc()).isNotZero();
                assertThat(o3.out()).contains("No such file or directory");
                // This library: pulls without any extension setting and adds the lfs requirement itself (the existing decision of S08 R-52)
                Path c4 = init(w, "c4");
                try (Hg h = Hg.open(c4, opts())) {
                    h.pull().setSource(url(s)).call();
                }
                assertThat(Files.readAllLines(c4.resolve(".hg/store/requires"))).contains("lfs");
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- D. rollback -n

    @Test
    void rollbackDryRunRunsLockHooksAndNoUndoRejectsAfterThem() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcD-");
        String hooks = "[hooks]\nprewlock = echo prewlock >> .hg/hooklog\nprelock = echo prelock >> .hg/hooklog\n";
        try {
            Path r = init(w, "r");
            commit(r, "a", "a\n", "a");
            commit(r, "b", "b\n", "b");
            Files.writeString(r.resolve(".hg/hgrc"), hooks);
            Path viaLib = w.resolve("viaLib");
            S08VectorTest.copyTree(r, viaLib);
            Out o = hg(r, "rollback", "-n");
            assertThat(o.rc()).as(o.out()).isZero();
            assertThat(Files.readAllLines(r.resolve(".hg/hooklog"))).as("hg 7.2: 시험 실행도 잠금 훅이 돈다").containsExactly("prewlock", "prelock");
            assertThat(ok(hg(r, "log", "-T", "{rev} ")).out().trim()).as("시험 실행은 저장소를 바꾸지 않는다").isEqualTo("1 0");
            Files.deleteIfExists(viaLib.resolve(".hg/hooklog"));
            try (Hg h = Hg.open(viaLib, opts())) {
                assertThat(h.rollback().setDryRun(true).call().applied()).isFalse();
            }
            assertThat(Files.readAllLines(viaLib.resolve(".hg/hooklog"))).isEqualTo(Files.readAllLines(r.resolve(".hg/hooklog")));
            // A repository with nothing to roll back: the hooks have already run and the result is NOCHANGE (message "no rollback information available", exit code 1)
            Path e = init(w, "e");
            Files.writeString(e.resolve(".hg/hgrc"), hooks);
            Out none = hg(e, "rollback", "-n");
            assertThat(none.rc()).isEqualTo(1);
            assertThat(none.out()).contains("no rollback information available");
            assertThat(Files.readAllLines(e.resolve(".hg/hooklog"))).containsExactly("prewlock", "prelock");
            Files.delete(e.resolve(".hg/hooklog"));
            try (Hg h = Hg.open(e, opts())) {
                assertThatThrownBy(() -> h.rollback().setDryRun(true).call()).isInstanceOfSatisfying(HgException.class,
                        x -> assertThat(x.kind()).isEqualTo(HgErrorKind.NOCHANGE));
            }
            assertThat(Files.readAllLines(e.resolve(".hg/hooklog"))).containsExactly("prewlock", "prelock");
            // the help text says DEPRECATED
            assertThat(ok(hg(w, "help", "rollback")).out()).contains("(DEPRECATED)");
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- E. phase of the merge result

    @Test
    void mergeResultPhaseIsTheHigherOfTheParents() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcE-");
        try {
            Path base = init(w, "base");
            commit(base, "r", "r\n", "root");
            commit(base, "x", "x\n", "X");
            ok(hg(base, "update", "-q", "-r", "0"));
            commit(base, "y", "y\n", "Y");
            ok(hg(base, "phase", "-s", "-f", "-r", "2"));
            for (String[] order : new String[][] {{"1", "2"}, {"2", "1"}}) {
                Path viaHg = w.resolve("hg" + order[0]);
                Path viaLib = w.resolve("lib" + order[0]);
                S08VectorTest.copyTree(base, viaHg);
                S08VectorTest.copyTree(base, viaLib);
                ok(hg(viaHg, "update", "-q", "-r", order[0]));
                ok(hg(viaHg, "merge", "-q", "-r", order[1]));
                ok(hg(viaHg, "commit", "-m", "m", "-d", "0 0"));
                assertThat(ok(hg(viaHg, "log", "-r", "tip", "-T", "{phase}")).out()).as("hg 7.2 p1=" + order[0]).isEqualTo("secret");
                NodeId p1 = NodeId.fromHex(node(viaLib, order[0]));
                NodeId p2 = NodeId.fromHex(node(viaLib, order[1]));
                try (Hg h = Hg.open(viaLib, opts()).includingSecret()) {
                    MergeOutcome out = h.merge().setP1(p1).setP2(p2).setUser(new HgUser("t")).setMessage("m").call();
                    assertThat(out).isInstanceOf(MergeOutcome.Created.class);
                    NodeId merged = ((MergeOutcome.Created) out).node();
                    assertThat(merged).isNotNull();
                    assertThat(ok(hg(viaLib, "log", "-r", merged.toHex(), "-T", "{phase}")).out()).as("라이브러리 p1=" + order[0])
                            .isEqualTo("secret");
                }
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- F. server.zstdlevel

    @Test
    void zstdLevelRangeCloneSucceedsUpTo22AndFailsAt23() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcF-");
        try {
            Path srv = init(w, "srv");
            commit(srv, "a", "a\n", "a");
            for (int z : new int[] {-5, -1, 0, 22, 23}) {
                try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, srv, List.of("server.zstdlevel=" + z))) {
                    Out c = hg(w, "clone", "-U", url(s), "c" + (z + 5));
                    if (z <= 22) {
                        assertThat(c.rc()).as("zstdlevel=" + z + ": " + c.out()).isZero();
                        assertThat(hg(w.resolve("c" + (z + 5)), "log", "-T", "{rev}").out()).isEqualTo("0");
                    } else {
                        assertThat(c.rc()).as("zstdlevel=" + z + ": " + c.out()).isNotZero();
                    }
                }
                // This library: the builder rejects an out-of-range value before anything is written (intentional difference, S06 4.2: hg raises a server exception in the middle of a clone)
                if (z <= 22) {
                    assertThat(ServerFeatures.builder().zstdLevel(z).build().zstdLevel()).isEqualTo(z);
                } else {
                    int bad = z;
                    assertThatThrownBy(() -> ServerFeatures.builder().zstdLevel(bad).build()).isInstanceOf(IllegalArgumentException.class);
                }
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- G. transactions when cloning from a clone bundle

    @Test
    void cloneBundleCloneRunsTwoTransactionsInHgAndOneInTheLibraryIntentionally() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcG-");
        HttpServer files = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            Path srv = init(w, "srv");
            commit(srv, "a", "a\n", "0");
            Path bundle = w.resolve("b.hg");
            ok(hg(srv, "bundle", "--all", "-t", "gzip-v2", "-q", bundle.toString()));
            commit(srv, "b", "b\n", "1");
            byte[] data = Files.readAllBytes(bundle);
            files.createContext("/b.hg", h -> {
                h.sendResponseHeaders(200, data.length);
                h.getResponseBody().write(data);
                h.close();
            });
            files.start();
            Files.writeString(srv.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n");
            Files.writeString(srv.resolve(".hg/clonebundles.manifest"),
                    "http://127.0.0.1:" + files.getAddress().getPort() + "/b.hg BUNDLESPEC=gzip-v2\n");
            String hooks = "[hooks]\npretxnclose = echo pretxnclose >> " + w + "/LOG\ntxnclose = echo txnclose >> " + w + "/LOG\n";
            try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, srv, List.of())) {
                Path log = w.resolve("LOG");
                Out c = hg(w, "clone", "-U", url(s), "viaHg", "--config", "hooks.pretxnclose=echo pretxnclose >> " + log, "--config",
                        "hooks.txnclose=echo txnclose >> " + log);
                assertThat(c.rc()).as(c.out()).isZero();
                assertThat(c.out()).contains("finished applying clone bundle");
                assertThat(Files.readAllLines(log)).as("hg 7.2: 트랜잭션 둘").containsExactlyInAnyOrder("pretxnclose", "pretxnclose",
                        "txnclose", "txnclose");
                Files.delete(log);
                Path lib = init(w, "viaLib");
                Files.writeString(lib.resolve(".hg/hgrc"), hooks);
                try (Hg h = Hg.open(lib, opts())) {
                    h.pull().setSource(url(s)).setUseCloneBundles(true).call();
                }
                assertThat(ok(hg(lib, "log", "-T", "{rev} ")).out().trim()).isEqualTo("1 0");
                assertThat(Files.readAllLines(log)).as("이 라이브러리: 의도적 차이(S08 R-86, D-15)는 한 트랜잭션")
                        .containsExactlyInAnyOrder("pretxnclose", "txnclose");
            }
        } finally {
            files.stop(0);
            SafeFiles.deleteTree(w);
        }
    }

    // ---- H. URL fragments

    @Test
    void urlFragmentsAndSchemeCaseMatchHg() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcH-");
        try {
            Path src = init(w, "src");
            commit(src, "a", "a\n", "0");
            commit(src, "b", "b\n", "1");
            String r = src.toString();
            // Reference: the list of received revisions (null on failure) and, on failure, the fragment of the hg message
            Object[][] cases = {
                    {"file://" + r + "#%30", "0", null},
                    {r + "#%30", null, "abort: unknown revision '%30'"},
                    {"file://" + r + "#", null, "repository " + r + "# not found"},
                    {r + "#", "1 0", null},
                    {"FILE://" + r, null, "abort: repository FILE://" + r + " not found"},
                    {"HTTP://127.0.0.1:1/x", null, "abort: repository HTTP://127.0.0.1:1/x not found"},
            };
            int n = 0;
            for (Object[] c : cases) {
                String source = (String) c[0];
                Path dh = init(w, "h" + n);
                Out o = hg(dh, "pull", source);
                String hgRevs = o.rc() == 0 ? ok(hg(dh, "log", "-T", "{rev} ")).out().trim() : null;
                assertThat(hgRevs).as("hg: " + source + " " + o.out()).isEqualTo(c[1]);
                if (c[2] != null) {
                    assertThat(o.out()).as(source).contains((String) c[2]);
                }
                Path dl = init(w, "l" + n);
                Throwable err = null;
                try (Hg h = Hg.open(dl, opts())) {
                    h.pull().setSource(source).call();
                } catch (Throwable t) {
                    err = t;
                }
                String libRevs = ok(hg(dl, "log", "-T", "{rev} ")).out().trim();
                if (hgRevs == null) {
                    assertThat(err).as("라이브러리: " + source).isInstanceOf(HgException.class);
                    assertThat(libRevs).isEmpty();
                } else {
                    assertThat(err).as("라이브러리: " + source).isNull();
                    assertThat(libRevs).as("라이브러리: " + source).isEqualTo(hgRevs);
                }
                n++;
            }
            // hg clone behaves the same way
            assertThat(hg(w, "clone", "-U", "file://" + r + "#", "k1").out()).contains("repository " + r + "# not found");
            ok(hg(w, "clone", "-U", r + "#", "k2"));
            assertThat(hg(w.resolve("k2"), "log", "-T", "{rev} ").out().trim()).isEqualTo("1 0");
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- I. sign -l and a leftover journal

    @Test
    void localSignWorksWithAJournalLeftOverAndNonLocalSignIsRefused() throws Exception {
        assumeHg();
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/gpg")));
        Path w = SafeFiles.newTempDir("dcI-");
        Path gnupg = w.resolve("g");
        Files.createDirectories(gnupg);
        Files.setPosixFilePermissions(gnupg, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        Map<String, String> env = Map.of("GNUPGHOME", gnupg.toString(), "LC_ALL", "C");
        try {
            exec(w, env, null, "gpg", "--batch", "--pinentry-mode", "loopback", "--passphrase", "", "--quick-generate-key",
                    "dc <dc@example.test>", "ed25519", "sign", "never");
            String fpr = new String(exec(w, env, null, "gpg", "--batch", "--with-colons", "--list-keys"), StandardCharsets.UTF_8).lines()
                    .filter(l -> l.startsWith("fpr:")).findFirst().orElseThrow().split(":")[9];
            Path base = init(w, "base");
            commit(base, "a", "a\n", "a");
            commit(base, "b", "b\n", "b");
            Files.writeString(base.resolve(".hg/store/journal"), "");
            Path viaLib = w.resolve("viaLib");
            S08VectorTest.copyTree(base, viaLib);
            Out local = hgEnv(base, env, "--config", "extensions.gpg=", "sign", "-l", "--key", fpr, "0");
            assertThat(local.rc()).as(local.out()).isZero();
            List<String> hgSigs = Files.readAllLines(base.resolve(".hg/localsigs"));
            assertThat(hgSigs).hasSize(1);
            Out plain = hgEnv(base, env, "--config", "extensions.gpg=", "sign", "--key", fpr, "0");
            assertThat(plain.rc()).isEqualTo(255);
            assertThat(plain.out()).contains("abandoned transaction found");
            // this library
            NodeId n0 = NodeId.fromHex(node(viaLib, "0"));
            try (Hg h = Hg.open(viaLib, opts())) {
                h.sign().setLocal(true).setTargets(List.of(n0)).setSigner(t -> exec(w, env, t, "gpg", "--batch", "--detach-sign",
                        "--local-user", fpr, "-o", "-")).call();
                assertThat(Files.readAllLines(viaLib.resolve(".hg/localsigs"))).hasSize(1);
                assertThat(Files.readAllLines(viaLib.resolve(".hg/localsigs")).get(0)).startsWith(hgSigs.get(0).substring(0, 41));
                assertThatThrownBy(() -> h.sign().setUser(new HgUser("t")).setTargets(List.of(n0)).setParent(new io.github.search5.hg4j.write.ParentSpec.Node(n0))
                        .setSigner(t -> exec(w, env, t, "gpg", "--batch", "--detach-sign", "--local-user", fpr, "-o", "-")).call())
                        .isInstanceOfSatisfying(HgException.class, x -> assertThat(x.kind()).isEqualTo(HgErrorKind.ABANDONED));
            }
        } finally {
            try {
                exec(w, env, null, "gpgconf", "--kill", "all");
            } catch (Exception ignored) {
                // the agent is already gone
            }
            SafeFiles.deleteTree(w);
        }
    }

    private static byte[] exec(Path cwd, Map<String, String> env, byte[] stdin, String... cmd) throws Exception {
        List<String> full = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\""));
        full.addAll(List.of(cmd));
        ProcessBuilder pb = new ProcessBuilder(full).directory(cwd.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().putAll(env);
        Process p = pb.start();
        if (stdin != null) {
            p.getOutputStream().write(stdin);
        }
        p.getOutputStream().close();
        byte[] out = p.getInputStream().readAllBytes();
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return out;
    }

    // ---- J. normalization of path input

    @Test
    void pathInputFormsAreNormalizedLikeHg() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcJ-");
        try {
            Path r = init(w, "r");
            commit(r, "d/f", "ff\n", "0");
            Files.writeString(r.resolve("d/g"), "gg\n");
            ok(hg(r, "add", "d/g"));
            ok(hg(r, "commit", "-m", "1", "-d", "0 0"));
            commit(r, "other", "o\n", "2");
            try (Hg h = Hg.open(r, opts())) {
                NodeId tip = h.tip().call();
                for (String p : new String[] {"d/f", "./d/f", "d//f", "d/./f", "d/f/"}) {
                    Out o = ok(hg(r, "cat", "-r", "0", p));
                    assertThat(o.out()).as("hg cat " + p).isEqualTo("ff\n");
                    assertThat(new String(h.cat().setRevision(new RevisionSelector.Rev(0)).setPath(p).call(), StandardCharsets.UTF_8))
                            .as("라이브러리 cat " + p).isEqualTo(o.out());
                }
                for (String p : new String[] {"d/g", "./d/g", "d//g", "d/g/"}) {
                    String hgLog = ok(hg(r, "log", "-T", "{rev}\\n", p)).out();
                    assertThat(hgLog).as("hg log " + p).isEqualTo("1\n");
                    List<String> ours = new ArrayList<>();
                    try (var cur = h.log().setStart(tip).setPath(p).call()) {
                        for (Changeset c : cur) {
                            ours.add(c.node().toHex());
                        }
                    }
                    assertThat(ours).as("라이브러리 log " + p).containsExactly(node(r, "1"));
                }
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- K. null in revsets, and log -l

    @Test
    void nullRevsetsAndLogLimitMatchHg() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcK-");
        try {
            Path r = init(w, "r");
            commit(r, "a", "a\n", "0");
            commit(r, "b", "b\n", "1");
            String[][] revsets = {{"null and ::null", "-1\n"}, {"null and ::0", ""}, {"null and ::tip", ""}, {"0 and ::0", "0\n"}};
            NodeId nul = NodeId.zero();
            NodeId n0 = NodeId.fromHex(node(r, "0"));
            NodeId tip = NodeId.fromHex(node(r, "tip"));
            try (Hg h = Hg.open(r, opts())) {
                NodeId[][] pairs = {{nul, nul}, {nul, n0}, {nul, tip}, {n0, n0}};
                for (int i = 0; i < revsets.length; i++) {
                    Out o = ok(hg(r, "log", "-r", revsets[i][0], "-T", "{rev}\\n"));
                    assertThat(o.out()).as("hg " + revsets[i][0]).isEqualTo(revsets[i][1]);
                    boolean ours = h.ancestry().setAncestor(pairs[i][0]).setDescendant(pairs[i][1]).call();
                    assertThat(ours).as("라이브러리 " + revsets[i][0]).isEqualTo(!o.out().isEmpty());
                }
                for (String limit : new String[] {"0", "-1"}) {
                    Out o = hg(r, "log", "-l", limit);
                    assertThat(o.rc()).isEqualTo(255);
                    assertThat(o.out()).contains("abort: limit must be positive");
                    int bad = Integer.parseInt(limit);
                    assertThatThrownBy(() -> h.log().setStart(tip).setMaxCount(bad)).as("라이브러리 -l " + limit)
                            .isInstanceOf(IllegalArgumentException.class);
                }
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- L. bundle1 settings

    @Test
    void bundle1SettingsOverHttpMatchTheLibrarySettings() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcL-");
        try {
            String[][] cases = { // config lines, clone allowed, push allowed
                    {"", "t", "t"}, {"bundle1=false", "f", "f"}, {"bundle1.pull=false", "f", "t"}, {"bundle1.push=false", "t", "f"},
                    {"bundle1=false\nbundle1.push=true", "f", "t"}};
            int n = 0;
            for (String[] c : cases) {
                Path srv = init(w, "srv" + n);
                commit(srv, "a", "a\n", "0");
                Files.writeString(srv.resolve(".hg/hgrc"), "[server]\n" + c[0] + "\n[web]\nallow-push=*\n");
                boolean gd = Files.readAllLines(srv.resolve(".hg/store/requires")).contains("generaldelta");
                ServerSettings st = new ServerSettings(ConfigLoader.load(Map.of("HGRCPATH", ""), srv).config());
                try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, srv, List.of())) {
                    Out clone = hg(w, "--config", "devel.legacy.exchange=bundle1", "clone", url(s), "c" + n);
                    boolean cloneOk = clone.rc() == 0;
                    assertThat(cloneOk).as("hg clone [" + c[0] + "] " + clone.out()).isEqualTo(c[1].equals("t"));
                    assertThat(st.acceptsLegacyBundle(false, gd)).as("라이브러리 pull [" + c[0] + "]").isEqualTo(cloneOk);
                    if (!cloneOk) {
                        assertThat(clone.out()).contains("bundle2 required");
                    }
                    // push must also be tested with settings that block clone, so push from a copy cloned beforehand with -U (over bundle2)
                    Path p = w.resolve("p" + n);
                    ok(hg(w, "clone", "-U", srv.toString(), "p" + n));
                    ok(hg(p, "update", "-q", "tip"));
                    commit(p, "p", "p\n", "p");
                    Out push = hg(p, "--config", "devel.legacy.exchange=bundle1", "push", url(s));
                    boolean pushOk = push.rc() == 0;
                    assertThat(pushOk).as("hg push [" + c[0] + "] " + push.out()).isEqualTo(c[2].equals("t"));
                    assertThat(st.acceptsLegacyBundle(true, gd)).as("라이브러리 push [" + c[0] + "]").isEqualTo(pushOk);
                    if (!pushOk) {
                        assertThat(push.out()).contains(c[0].equals("bundle1.push=false") ? "push" : "IncompatibleClient");
                    }
                }
                n++;
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- M. default server capabilities

    private static String capabilities(int port) throws Exception {
        HttpResponse<String> r = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/?cmd=capabilities")).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.ISO_8859_1));
        return r.body();
    }

    private static String streamWord(List<String> words) {
        return words.stream().filter(x -> x.equals("stream") || x.startsWith("streamreqs=")).findFirst().orElse("-");
    }

    private static Set<String> requiresOf(Path repo) throws IOException {
        Set<String> out = new LinkedHashSet<>();
        for (String f : new String[] {".hg/requires", ".hg/store/requires"}) {
            if (Files.isRegularFile(repo.resolve(f))) {
                out.addAll(Files.readAllLines(repo.resolve(f)));
            }
        }
        return out;
    }

    @Test
    void serverFeatureDefaultsMatchHg() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcM-");
        try {
            Path plain = init(w, "plain");
            commit(plain, "a", "a\n", "0");
            Path secret = init(w, "secret");
            commit(secret, "a", "a\n", "0");
            ok(hg(secret, "phase", "-s", "-f", "-r", "0"));
            Object[][] cases = {{plain, "", true}, {plain, "uncompressed=false", false}, {secret, "", false},
                    {secret, "uncompressedallowsecret=true", true}};
            for (Object[] c : cases) {
                Path repo = (Path) c[0];
                String cfg = (String) c[1];
                Files.writeString(repo.resolve(".hg/hgrc"), "[server]\n" + cfg + "\n");
                RepoFacts facts = new RepoFacts(requiresOf(repo), repo == secret, false, false, false);
                String hgWord;
                try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, repo, List.of())) {
                    hgWord = streamWord(List.of(capabilities(s.port).split(" ")));
                }
                assertThat(!hgWord.equals("-")).as("hg [" + cfg + "] " + repo.getFileName() + " " + hgWord).isEqualTo((Boolean) c[2]);
                List<String> ours = ServerCapabilities.words(ConfigLoader.load(Map.of("HGRCPATH", ""), repo).config(), facts,
                        ServerCapabilities.Transport.HTTP);
                assertThat(streamWord(ours)).as("라이브러리 [" + cfg + "] " + repo.getFileName()).isEqualTo(hgWord);
            }
            // after a default push the changeset is public
            Path srv = init(w, "srv");
            commit(srv, "a", "a\n", "0");
            Files.writeString(srv.resolve(".hg/hgrc"), "[web]\nallow-push=*\n");
            try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, srv, List.of())) {
                ok(hg(w, "clone", url(s), "cl"));
                commit(w.resolve("cl"), "p", "p\n", "pushed");
                assertThat(ok(hg(w.resolve("cl"), "log", "-r", "tip", "-T", "{phase}")).out()).isEqualTo("draft");
                ok(hg(w.resolve("cl"), "push", url(s)));
            }
            assertThat(ok(hg(srv, "log", "-r", "tip", "-T", "{desc} {phase}")).out()).isEqualTo("pushed public");
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- N. web permissions

    @Test
    void webPermissionsDefaultAndHyphenKeyAreAsDocumented() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcN-");
        try {
            Path srv = init(w, "srv");
            commit(srv, "a", "a\n", "0");
            try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, srv, List.of())) {
                ok(hg(w, "clone", url(s), "cl"));
                commit(w.resolve("cl"), "p", "p\n", "p");
                Out push = hg(w.resolve("cl"), "push", url(s));
                assertThat(push.rc()).isNotZero();
                assertThat(push.out()).contains("authorization failed");
            }
            // hg does not read hyphenated keys, so an anonymous clone is allowed; underscored keys are read and the clone is refused (contrast)
            try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, srv, List.of("web.allow-read=nobody"))) {
                Out c = hg(w, "clone", "-U", url(s), "hyphen");
                assertThat(c.rc()).as(c.out()).isZero();
            }
            try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(w, srv, List.of("web.allow_read=nobody"))) {
                Out c = hg(w, "clone", "-U", url(s), "underscore");
                assertThat(c.rc()).as(c.out()).isNotZero();
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- O. wording and minor behaviors

    @Test
    void messagesAndSmallBehaviors() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcO-");
        try {
            Path r = init(w, "r");
            commit(r, "a", "a\n", "0");
            commit(r, "b", "b\n", "1");
            // when there is nothing to pull
            Out pull = hg(r, "pull", r.toString());
            assertThat(pull.rc()).isZero();
            assertThat(pull.out()).contains("no changes found");
            // when there is nothing to put in a bundle no file is created (exit code 1, observed)
            Path out = w.resolve("x.hg");
            Out bundle = hg(r, "bundle", "-r", "0", "--base", "0", out.toString());
            assertThat(bundle.out()).contains("no changes found");
            assertThat(bundle.rc()).isEqualTo(1);
            assertThat(out).doesNotExist();
            NodeId n0 = NodeId.fromHex(node(r, "0"));
            try (Hg h = Hg.open(r, opts())) {
                var res = h.bundle().setOutput(out).setBase(List.of(n0)).setRevisions(List.of(new RevisionSelector.Node(n0))).call();
                assertThat(res.changesetCount()).isZero();
                assertThat(out).doesNotExist();
                // when the graft base is the same as an ancestor of the working directory
                NodeId n1 = NodeId.fromHex(node(r, "1"));
                assertThatThrownBy(() -> h.graft().setDestination(n1).setSources(List.of(n1)).setBase(n1).call())
                        .isInstanceOfSatisfying(HgException.class, x -> assertThat(x.kind()).isEqualTo(HgErrorKind.ANCESTOR));
            }
            Out graft = hg(r, "graft", "-r", "1", "--base", "1");
            assertThat(graft.rc()).isEqualTo(255);
            assertThat(graft.out()).contains("abort: merging with a working directory ancestor has no effect");
            // init with an empty path
            Out empty = hg(w, "init", "");
            assertThat(empty.rc()).isNotZero();
            // listing files of the null revision prints nothing (exit code 1)
            Out files = hg(r, "files", "-r", "null");
            assertThat(files.out()).isEmpty();
            assertThat(files.rc()).isEqualTo(1);
            // the clonebundles extension provides help for its admin command
            Out help = hg(w, "--config", "extensions.clonebundles=", "help", "admin::clone-bundles-refresh");
            assertThat(help.rc()).as(help.out()).isZero();
            assertThat(help.out()).contains("admin::clone-bundles-refresh");
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    // ---- P. .hgsigs merge

    @Test
    void hgsigsMergeIsAConflictUnlessUnionIsConfigured() throws Exception {
        assumeHg();
        Path w = SafeFiles.newTempDir("dcP-");
        try {
            Path base = init(w, "base");
            commit(base, ".hgsigs", "base 0\n", "root");
            commit(base, ".hgsigs", "base 0\nleft 1\n", "L");
            ok(hg(base, "update", "-q", "-r", "0"));
            commit(base, ".hgsigs", "base 0\nright 2\n", "R");
            NodeId left = NodeId.fromHex(node(base, "1"));
            NodeId right = NodeId.fromHex(node(base, "2"));
            // no configuration: conflict
            Path plainHg = w.resolve("plainHg");
            S08VectorTest.copyTree(base, plainHg);
            ok(hg(plainHg, "update", "-q", "-r", "1"));
            Out conflict = hg(plainHg, "merge", "-r", "2", "--tool", "internal:fail");
            assertThat(conflict.rc()).as(conflict.out()).isNotZero();
            assertThat(conflict.out()).contains("unresolved");
            // configured with union
            Path unionHg = w.resolve("unionHg");
            S08VectorTest.copyTree(base, unionHg);
            Files.writeString(unionHg.resolve(".hg/hgrc"), "[merge-patterns]\n.hgsigs = :union\n");
            ok(hg(unionHg, "update", "-q", "-r", "1"));
            ok(hg(unionHg, "merge", "-q", "-r", "2"));
            String merged = Files.readString(unionHg.resolve(".hgsigs"));
            assertThat(merged).as("hg 7.2: 조상의 줄, 이쪽 추가, 저쪽 추가").isEqualTo("base 0\nleft 1\nright 2\n");
            // this library
            Path lib = w.resolve("lib");
            S08VectorTest.copyTree(base, lib);
            try (Hg h = Hg.open(lib, opts())) {
                MergeOutcome plain = h.merge().setP1(left).setP2(right).setUser(new HgUser("t")).setMessage("m").call();
                assertThat(plain).isInstanceOf(MergeOutcome.Conflicted.class);
                MergeOutcome un = h.merge().setP1(left).setP2(right).setUser(new HgUser("t")).setMessage("m").setUnionHgsigs(true).call();
                assertThat(un).isInstanceOf(MergeOutcome.Created.class);
                NodeId m = ((MergeOutcome.Created) un).node();
                assertThat(m).isNotNull();
                assertThat(new String(h.cat().setRevision(m).setPath(".hgsigs").call(), StandardCharsets.UTF_8)).isEqualTo(merged);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
