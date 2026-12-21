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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.ssh.SshBridge;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.LfsServing;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * T-WIRE: end-to-end checks between a real hg client and this library's HTTP and SSH servers. Tagged {@code slow};
 * the scenarios skip themselves when no hg executable is available.
 */
@Tag("slow")
@SuppressWarnings("try")
class TwireExchangeTest {
    private static final String BIN = S06Scenes.HG;

    private static S06Scenes.Run hg(Path dir, Path cwd, List<String> cfg, String... args) throws Exception {
        List<String> a = new ArrayList<>(cfg);
        a.addAll(List.of(args));
        return ContainerFx.hg(BIN, dir, cwd, a.toArray(String[]::new));
    }

    private static void ok(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
    }

    /** Creates an empty server repository at {@code <work>/srv}. */
    private static Path serverRepo(Path work, String extraRc) throws Exception {
        Path repo = work.resolve("srv");
        ok(hg(work, work, List.of(), "init", repo.toString()), "init");
        Files.writeString(repo.resolve(".hg/hgrc"), ServerFixture.BASE_RC + extraRc, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return repo;
    }

    /** Creates a client repository containing {@code n} revisions. */
    private static Path clientRepo(Path work, String name, int n) throws Exception {
        Path c = work.resolve(name);
        ok(hg(work, work, List.of(), "init", c.toString()), "init " + name);
        for (int i = 0; i < n; i++) {
            Files.writeString(c.resolve("f" + i), name + i + "\n");
            ok(hg(work, c, List.of(), "-R", c.toString(), "commit", "-Am", name + i, "-d", i + " 0"), "commit " + i);
        }
        return c;
    }

    private static String nodes(Path work, Path repo) throws Exception {
        S06Scenes.Run r = S06Scenes.hg(BIN, work, null, List.of("-R", repo.toString(), "log", "--hidden", "-T", "{node}\\n"), 60);
        ok(r, "log");
        return r.out();
    }

    /** A server exposed over one transport route, either an HTTP container or an SSH bridge. */
    private record Served(String url, List<String> cfg, AutoCloseable server) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            server.close();
        }
    }

    private static Served serve(Hg hg, Path work, boolean ssh) throws Exception {
        if (ssh) {
            SshBridge b = new SshBridge(hg, Map.of(), work, true, HgServerPolicy.defaults());
            return new Served("ssh://u@h/repo", List.of("--config", "ui.ssh=" + b.uiSsh(), "--config", "ui.remotecmd=hg"), b);
        }
        HgHttpServer server = HgHttpServer.builder(hg, HgServerPolicy.defaults()).remoteUser(r -> "alice").build();
        MiniContainer c = new MiniContainer(server::service);
        return new Served("http://127.0.0.1:" + c.port() + "/", List.of(), c);
    }

    // ------------------------------------------------------------------ kinds of limit rejection

    /**
     * R3b1-32: a push that exceeds a limit is reported to the client as a failure (non-zero exit, no success line)
     * and leaves the server repository unchanged, over HTTP and SSH and with both bundle2 and bundle1. The boundary at
     * exactly the limit is covered by {@code ExchangeLimitsWiringTest}.
     */
    @Test
    void overLimitPushIsRefusedOnEveryRoute() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        Map<String, HgLimits> limits = new LinkedHashMap<>();
        limits.put("revision", HgLimits.builder().revisionMaxBytes(1L).build());
        limits.put("inflated", HgLimits.builder().inflatedMaxBytes(1L).build());
        limits.put("partsTotal", HgLimits.builder().memoryPartsTotalMaxBytes(1L).build());
        limits.put("partCount", HgLimits.builder().partCountMax(1).build());
        List<String> bad = new ArrayList<>();
        for (Map.Entry<String, HgLimits> l : limits.entrySet()) {
            for (boolean ssh : new boolean[] {false, true}) {
                for (boolean bundle1 : new boolean[] {false, true}) {
                    // Part limits exist only for bundle2; bundle1 has no parts
                    if (bundle1 && l.getKey().startsWith("part")) {
                        continue;
                    }
                    String tag = l.getKey() + (ssh ? " ssh" : " http") + (bundle1 ? " bundle1" : " bundle2");
                    Path work = SafeFiles.newTempDir("twl-");
                    try {
                        Path srv = serverRepo(work, "");
                        Path c = clientRepo(work, "c", 1);
                        OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder().limits(l.getValue()).build());
                        try (Hg server = Hg.open(srv, o); Served s = serve(server, work, ssh)) {
                            List<String> cfg = new ArrayList<>(s.cfg());
                            if (bundle1) {
                                cfg.addAll(List.of("--config", "devel.legacy.exchange=bundle1"));
                            }
                            S06Scenes.Run r = S06Scenes.hg(BIN, work, c,
                                    concat(cfg, "-R", c.toString(), "push", s.url()), 120);
                            String all = r.out() + r.err();
                            if (r.code() == 0 || r.code() == -1 || all.contains("added 1 changesets") || all.contains("Traceback")) {
                                bad.add(tag + " code=" + r.code() + " " + all);
                            }
                            System.out.println("T-WIRE 181 " + tag + " code=" + r.code() + " " + all.replace('\n', '|'));
                        }
                        if (!nodes(work, srv).isEmpty()) {
                            bad.add(tag + " 저장소가 바뀜");
                        }
                        try (var files = Files.list(srv.resolve(".hg"))) {
                            if (files.anyMatch(p -> p.getFileName().toString().startsWith("push-recv-"))) {
                                bad.add(tag + " 임시 파일이 남음");
                            }
                        }
                    } finally {
                        SafeFiles.deleteTree(work);
                    }
                }
            }
        }
        assertThat(bad).isEmpty();
    }

    private static List<String> concat(List<String> a, String... more) {
        List<String> r = new ArrayList<>(a);
        r.addAll(List.of(more));
        return r;
    }

    // ------------------------------------------------------------------ bookmarks after a stream clone

    @Test
    void realClientStreamCloneReceivesBookmarksWithoutReservedNames() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        for (boolean ssh : new boolean[] {false, true}) {
            Path work = SafeFiles.newTempDir("twsc-");
            try {
                Path srv = clientRepo(work, "srv", 3);
                Files.writeString(srv.resolve(".hg/hgrc"), ServerFixture.BASE_RC);
                for (String[] b : new String[][] {{"0", "first"}, {"2", "last"}, {"1", "yona/pull/1/head"}}) {
                    ok(hg(work, srv, List.of(), "-R", srv.toString(), "bookmark", "-r", b[0], b[1]), "bookmark");
                }
                OpenOptions o = OpenOptions.defaults()
                        .environment(HgEnvironment.builder().bookmarkExclusion(n -> n.startsWith("yona/")).build());
                try (Hg server = Hg.open(srv, o); Served s = serve(server, work, ssh)) {
                    Path d = work.resolve("d");
                    S06Scenes.Run r = hg(work, work, s.cfg(), "clone", "--stream", s.url(), d.toString());
                    ok(r, "clone --stream");
                    assertThat(r.out()).as("stream 으로 받아야 한다").contains("streaming all changes");
                    S06Scenes.Run bm = S06Scenes.hg(BIN, work, null, List.of("-R", d.toString(), "bookmarks", "-T", "{bookmark} {rev}\\n"), 60);
                    ok(bm, "bookmarks");
                    assertThat(bm.out().lines().toList()).as(ssh ? "ssh" : "http").containsExactly("first 0", "last 2");
                    assertThat(nodes(work, d)).isEqualTo(nodes(work, srv));
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    // ------------------------------------------------------------------ clone bundle check after a push received by the server

    @Test
    void pushReceivedOverHttpAndSshTriggersTheCloneBundleCheck() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        String rc = "[extensions]\nclonebundles=\n[clone-bundles]\nauto-generate.formats=gzip-v2\n"
                + "auto-generate.on-change=true\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n";
        for (boolean ssh : new boolean[] {false, true}) {
            Path work = SafeFiles.newTempDir("twcb-");
            try {
                Path srv = serverRepo(work, rc);
                Path c = clientRepo(work, "c", 2);
                AtomicInteger published = new AtomicInteger();
                OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                        .cloneBundlePublisher(CloneBundlePublisher.of(b -> published.incrementAndGet(), b -> { })).build());
                try (Hg server = Hg.open(srv, o); Served s = serve(server, work, ssh)) {
                    assertThat(published.get()).isZero();
                    ok(hg(work, c, s.cfg(), "-R", c.toString(), "push", s.url()), "push");
                    await(published, 1, ssh ? "ssh push 뒤" : "http push 뒤");
                    Path manifest = srv.resolve(".hg/clonebundles.manifest");
                    for (int i = 0; i < 600 && !Files.exists(manifest); i++) {
                        Thread.sleep(50);
                    }
                    assertThat(Files.readString(manifest)).startsWith("https://cdn.example/").contains("BUNDLESPEC=gzip-v2");
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /** The clone bundle check also runs after rollback and recover: a repository that has no generated bundle yet publishes its first bundle in that check. */
    @Test
    void rollbackAndRecoverRunTheCloneBundleCheck() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        String rc = "[extensions]\nclonebundles=\n[clone-bundles]\nauto-generate.formats=gzip-v2\n"
                + "auto-generate.on-change=true\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n";
        for (boolean recover : new boolean[] {false, true}) {
            Path work = SafeFiles.newTempDir("twrb-");
            try {
                Path repo = clientRepo(work, "r", 3);
                if (recover) {
                    // An abandoned transaction: a journal with no entries
                    Files.createFile(repo.resolve(".hg/store/journal"));
                }
                Files.writeString(repo.resolve(".hg/hgrc"), rc);
                AtomicInteger published = new AtomicInteger();
                OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                        .cloneBundlePublisher(CloneBundlePublisher.of(b -> published.incrementAndGet(), b -> { })).build());
                try (Hg hg = Hg.open(repo, o)) {
                    assertThat(published.get()).isZero();
                    if (recover) {
                        hg.recover().call();
                    } else {
                        assertThat(hg.rollback().call().applied()).isTrue();
                    }
                    await(published, 1, recover ? "recover 뒤" : "rollback 뒤");
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    private static void await(AtomicInteger n, int atLeast, String what) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (n.get() < atLeast && System.nanoTime() < end) {
            Thread.sleep(50);
        }
        assertThat(n.get()).as(what).isGreaterThanOrEqualTo(atLeast);
    }

    // ------------------------------------------------------------------ wire server and required extensions

    /**
     * S03 C-24b: for a repository that requires an extension which cannot be loaded, the handle needed to build a wire
     * server cannot even be opened (both the HTTP and the SSH server are built from an {@link Hg}). The real hg behaves
     * the same way: {@code serve --stdio} exits with status 255.
     */
    @Test
    void requiredExtensionFailureStopsTheWireServerBeforeItStarts() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        Path work = SafeFiles.newTempDir("twreq-");
        try {
            Path srv = serverRepo(work, "[extensions]\nnosuch=\nnosuch:required=true\n");
            S06Scenes.Run real = S06Scenes.hg(BIN, work, null, List.of("-R", srv.toString(), "serve", "--stdio"), 60);
            assertThat(real.code()).isEqualTo(255);
            assertThat(real.err()).contains("failed to import extension \"nosuch\"");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> Hg.open(srv).close())
                    .isInstanceOf(io.github.search5.hg4j.errors.HgRepositoryException.class)
                    .hasMessageContaining("failed to import extension \"nosuch\"");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    // ------------------------------------------------------------------ pushkey, lookup and pull bundle on a real container

    @Test
    void pushkeyLookupAndPullBundleOnRealContainers() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        List<ContainerFx.Maker> makers = List.of(new TomcatContainerTest().maker(), new JettyContainerTest().maker());
        for (ContainerFx.Maker maker : makers) {
            Path work = SafeFiles.newTempDir("twpk-");
            Path srv = clientRepo(work, "srv", 3);
            Files.writeString(srv.resolve(".hg/hgrc"), ServerFixture.BASE_RC + "[server]\npullbundle = true\n[phases]\npublish = false\n");
            ok(hg(work, srv, List.of(), "-R", srv.toString(), "bundle", "--type", "none-v2", "--base", "null", "-r", "tip",
                    srv.resolve(".hg/pb.hg").toString()), "bundle");
            String tip = nodes(work, srv).lines().findFirst().orElseThrow();
            Files.writeString(srv.resolve(".hg/pullbundles.manifest"), "pb.hg BUNDLESPEC=none-v2 heads=" + tip + "\n");
            try (ContainerFx fx = ContainerFx.open(maker, srv, null, 0, LfsServing.FOLLOW_CONFIG)) {
                Path d = fx.dir.resolve("d");
                S06Scenes.Run clone = hg(fx.dir, fx.dir, List.of(), "clone", "-U", fx.url("alice"), d.toString());
                ok(clone, "clone");
                // Unlike a getbundle answer, a pull bundle file has no phase-heads part (compare with the answer without the manifest below)
                assertThat(clone.out()).as("pull bundle 로 받아야 한다").doesNotContain("\"phase-heads\"").doesNotContain("\"listkeys\"");
                assertThat(nodes(fx.dir, d)).isEqualTo(nodes(fx.dir, srv));
                Files.move(srv.resolve(".hg/pullbundles.manifest"), srv.resolve(".hg/pullbundles.off"));
                S06Scenes.Run plain = hg(fx.dir, fx.dir, List.of(), "clone", "-U", fx.url("alice"), fx.dir.resolve("plain").toString());
                ok(plain, "clone without manifest");
                assertThat(plain.out()).containsAnyOf("\"phase-heads\"", "\"listkeys\"");
                S06Scenes.Run id = hg(fx.dir, fx.dir, List.of(), "identify", "--debug", "-r", "1", fx.url("alice"));
                ok(id, "identify(lookup)");
                assertThat(id.out()).contains(nodes(fx.dir, srv).lines().toList().get(1));
                ok(hg(fx.dir, d, List.of(), "-R", d.toString(), "bookmark", "-r", "tip", "mk"), "bookmark");
                S06Scenes.Run push = hg(fx.dir, d, List.of("--config", "devel.legacy.exchange=bookmarks,phases"), "-R", d.toString(), "push",
                        "-B", "mk", fx.url("alice"));
                assertThat(push.out() + push.err()).contains("exporting bookmark mk");
                S06Scenes.Run bm = S06Scenes.hg(BIN, fx.dir, null, List.of("-R", srv.toString(), "bookmarks", "-T", "{bookmark} {rev}\\n"), 60);
                assertThat(bm.out()).isEqualTo("mk 2\n");
                assertThat(fx.app.failures).isEmpty();
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    // ------------------------------------------------------------------ two X-HgArg headers with the same name

    @Test
    void duplicateHgArgHeadersDoNotBreakTheServer() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        for (ContainerFx.Maker maker : List.of(new TomcatContainerTest().maker(), new JettyContainerTest().maker())) {
            Path work = SafeFiles.newTempDir("twarg-");
            Path srv = clientRepo(work, "srv", 2);
            Files.writeString(srv.resolve(".hg/hgrc"), ServerFixture.BASE_RC);
            try (ContainerFx fx = ContainerFx.open(maker, srv, null, 0, LfsServing.FOLLOW_CONFIG)) {
                RawHttp.Response one = RawHttp.send(fx.port(), "GET", "/?cmd=lookup",
                        List.<String[]>of(new String[] {"X-HgArg-1", "key=0"}), null);
                RawHttp.Response two = RawHttp.send(fx.port(), "GET", "/?cmd=lookup",
                        List.of(new String[] {"X-HgArg-1", "key=0"}, new String[] {"X-HgArg-1", "key=1"}), null);
                // The servlet getHeader returns the first header on both containers, so the server answers with the first value
                assertThat(two.text()).isEqualTo(one.text()).startsWith("1 ");
                assertThat(fx.app.failures).isEmpty();
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    // ------------------------------------------------------------------ wire path for long names and non-UTF-8 names

    /** Passes a name containing arbitrary bytes to hg as an argument through the shell's {@code printf} ({@code $1} is the printf format). */
    private static S06Scenes.Run named(Path work, String printf, List<String> args) throws Exception {
        List<String> a = new ArrayList<>(List.of("-c", "ulimit -v 4000000; n=$(printf \"$1\"); shift; exec " + BIN + " \"$@\" \"$n\"", "x", printf));
        a.addAll(args);
        return S06Scenes.hg("/bin/bash", work, null, a, 120);
    }

    @Test
    void longAndNonAsciiBookmarkNamesTravelOverHttpAndSshWithBothExchanges() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        Map<String, String> names = new LinkedHashMap<>();
        names.put("long", "n".repeat(60_000));
        // In a UTF-8 environment the hg 7.2 client itself rejects a push whose name has non-UTF-8 bytes ("decoding near"), so a long name made of multi-byte characters is used here.
        // Names with non-UTF-8 bytes are covered by NonUtf8NamesClientExchangeTest and NonUtf8BookmarkNamesBundle2Test
        names.put("multibyte", "\\303\\251".repeat(3000));
        for (Map.Entry<String, String> name : names.entrySet()) {
            for (boolean ssh : new boolean[] {false, true}) {
                for (boolean legacy : new boolean[] {false, true}) {
                    String tag = name.getKey() + (ssh ? " ssh" : " http") + (legacy ? " pushkey" : " bundle2");
                    Path work = SafeFiles.newTempDir("twnm-");
                    try {
                        Path srv = serverRepo(work, "");
                        Path c = clientRepo(work, "c", 1);
                        ok(named(work, name.getValue(), List.of("-R", c.toString(), "bookmark", "--")), tag + " bookmark");
                        try (Hg server = Hg.open(srv); Served s = serve(server, work, ssh)) {
                            List<String> push = new ArrayList<>(s.cfg());
                            if (legacy) {
                                // The pushkey command route: with the pushkey part (devel.legacy.exchange=bookmarks) the hg client crashes on names longer than 255 bytes, so bundle1 is forced instead
                                push.addAll(List.of("--config", "devel.legacy.exchange=bundle1"));
                            }
                            push.addAll(List.of("-R", c.toString(), "push", s.url(), "-B"));
                            S06Scenes.Run r = named(work, name.getValue(), push);
                            ok(r, tag + " push");
                            assertThat(Files.readAllBytes(srv.resolve(".hg/bookmarks"))).as(tag + " 서버 파일")
                                    .isEqualTo(Files.readAllBytes(c.resolve(".hg/bookmarks")));
                            Path d = work.resolve("d");
                            ok(hg(work, work, s.cfg(), "clone", "-U", s.url(), d.toString()), tag + " clone");
                            assertThat(Files.readAllBytes(d.resolve(".hg/bookmarks"))).as(tag + " 받은 파일")
                                    .isEqualTo(Files.readAllBytes(c.resolve(".hg/bookmarks")));
                        }
                    } finally {
                        SafeFiles.deleteTree(work);
                    }
                }
            }
        }
    }
}
