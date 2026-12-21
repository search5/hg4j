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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.RemoteFixtures;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import io.github.search5.hg4j.internal.http.MiniContainer;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 받기 도중의 죽음의 남은 길과 저장 배치(9801): 이 라이브러리의 HTTP push 받기, bundle2 SSH push 받기, HTTP 원격 pull(보통, stream)
 * 과 persistent-nodemap, share, obsolete marker, LFS, largefiles 배치의 pull 을 N 번째 파일 변경 호출에서 SIGKILL 로 죽인다. 판정은 hg 와
 * 라이브러리의 {@code recover} 뒤 작업 전과 같음, {@code hg verify}, 다시 받기이다. 한 상황은 폴더 하나이며 받는 저장소는 그 안의 {@code repo}
 * (share 이면 원본 {@code base} 도)다.
 */
@Tag("serial")
class ReceiveKillShapesTest {
    private static final int POINTS = Integer.getInteger("kill.points", 24);
    private static Path root;

    @BeforeAll
    static void setUp() throws Exception {
        assumeThat(ProcSupport.hgAvailable() && ProcSupport.straceAvailable()).isTrue();
        root = SafeFiles.newTempDir("rks");
        Files.createDirectories(root.resolve("home"));
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    // ---- 상황 ----

    /** {@code scene/repo} 가 받는 쪽, {@code src} 가 보내는 쪽. {@code config} 는 두 저장소의 hgrc. */
    private record Scene(String name, Path scene, Path src) {
        Path repo() {
            return scene.resolve("repo");
        }
    }

    private static Scene scene(String name, String config, String sourceExtra, boolean share, boolean empty) throws Exception {
        Path scene = root.resolve(name + "-scene");
        Path src = root.resolve(name + "-src");
        Path base = scene.resolve(share ? "base" : "repo");
        Files.createDirectories(base);
        String rc = "[web]\nallow-push = *\npush_ssl = false\n[largefiles]\nusercache = " + root.resolve("lf-cache")
                + "\n[lfs]\nusercache = " + root.resolve("lfs-cache") + "\n" + config;
        sh(root, "hg init " + base + " " + flags(config));
        Files.writeString(base.resolve(".hg/hgrc"), rc);
        sh(base, "head -c 100000 /dev/urandom > a && echo b > b && hg add -q && hg commit -qm one && hg phase -q -p . "
                + "&& echo b2 >> b && hg commit -qm two");
        sh(root, "hg init " + src + " " + flags(config));
        Files.writeString(src.resolve(".hg/hgrc"), rc);
        sh(src, "hg pull -q " + base + " && hg up -q && head -c 100000 /dev/urandom > a && mkdir -p S Deep && echo small > S/New "
                + "&& for i in $(seq 1 6); do echo $i > Deep/F$i; done && hg add -q && hg commit -qm three "
                + "&& head -c 200000 /dev/urandom > S/New && echo b3 >> b && hg commit -qm four " + sourceExtra
                + " && hg bookmark -r tip mark && hg phase -q -p tip");
        if (empty) {
            SafeFiles.deleteTree(base);
            sh(root, "hg init " + base + " " + flags(config));
            Files.writeString(base.resolve(".hg/hgrc"), rc);
        }
        if (share) {
            sh(scene, "hg --config extensions.share= share --relative -U base repo");
            Files.writeString(scene.resolve("repo/.hg/hgrc"), rc);
        }
        return new Scene(name, scene, src);
    }

    private static String flags(String config) {
        if (config.contains("usestore")) {
            return "--config format.usestore=no";
        }
        return config.contains("use-persistent-nodemap") ? "--config format.use-persistent-nodemap=yes "
                + "--config storage.revlog.persistent-nodemap.slow-path=allow" : "";
    }

    private static final String NODEMAP = "[format]\nuse-persistent-nodemap = yes\n[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";
    private static final String MARKERS = "[experimental]\nevolution = all\n";
    private static final String LFS = "[extensions]\nlfs =\n[lfs]\ntrack = size('>150KB')\n";
    private static final String LARGEFILES = "[extensions]\nlargefiles =\n";
    private static final String AMEND = "&& echo x >> b && hg commit -qm five && echo y >> b && hg commit -q --amend -m five2 ";
    private static final String LARGE = "&& head -c 300000 /dev/urandom > big && hg add -q --large big && hg commit -qm big ";

    private static final String HOOKS = "[hooks]\nprechangegroup = true\npretxnchangegroup = true\npretxnclose = true\n"
            + "txnclose = echo closed >> hooklog\nchangegroup = true\nincoming = true\n";
    private static final String NOSTORE = "[format]\nusestore = no\n";
    private static final String HUGE = "&& head -c 4000000 /dev/urandom > huge && hg add -q huge && hg commit -qm huge ";
    private static final String HUGE_STREAMED = "&& head -c 9000000 /dev/urandom > huge && hg add -q huge && hg commit -qm huge ";
    private static final String HUGE_LARGE = "&& head -c 4000000 /dev/urandom > huge && hg add -q --large huge && hg commit -qm huge ";

    /** 받는 쪽의 largefiles 사용자 캐시를 보내는 쪽과 나눈다. 같으면 서버가 이미 가졌다고 답해 올리지 않는다. */
    private static Scene ownCache(Scene s) throws IOException {
        Path rc = s.repo().resolve(".hg/hgrc");
        Files.writeString(rc, Files.readString(rc).replace("/lf-cache", "/lf-cache-" + s.name()));
        return s;
    }

    // ---- 죽이는 시험 ----

    @Test
    void httpPushWithPersistentNodemapKilled() throws Exception {
        sweepHttpPush(scene("push-nodemap", NODEMAP, "", false, false));
    }

    @Test
    void sshPushIntoShareKilled() throws Exception {
        sweepSshPush(scene("sshpush-share", "", "", true, false));
    }

    @Test
    void httpPushIntoShareKilled() throws Exception {
        sweepHttpPush(scene("push-share", "", "", true, false));
    }

    @Test
    void httpPushWithHooksKilled() throws Exception {
        sweepHttpPush(scene("push-hooks", HOOKS, "", false, false));
        // 13103: 죽이지 않은 실행에서 훅이 실제로 돌았다
        assertThat(root.resolve("push-hooks-count/repo/hooklog")).content().contains("closed");
    }

    /** LFS PUT(4 MB 객체)과 그 뒤의 받기 도중. */
    @Test
    void httpPushWithLfsKilled() throws Exception {
        sweepHttpPush(scene("push-lfs", LFS, HUGE, false, false));
        assertThat(objectTemps).as("객체를 쓰는 중에 죽은 지점").isPositive();
    }

    /** HTTP putlfile(4 MB 객체)과 그 뒤의 받기 도중. */
    @Test
    void httpPushWithLargefilesKilled() throws Exception {
        sweepHttpPush(ownCache(scene("push-lf", LARGEFILES, HUGE_LARGE, false, false)));
        assertThat(objectTemps).as("객체를 쓰는 중에 죽은 지점").isPositive();
    }

    @Test
    void sshPushWithLargefilesKilled() throws Exception {
        sweepSshPush(ownCache(scene("sshpush-lf", LARGEFILES, HUGE_LARGE, false, false)));
        assertThat(objectTemps).as("객체를 쓰는 중에 죽은 지점").isPositive();
    }

    @Test
    void httpPushWithoutStoreKilled() throws Exception {
        sweepHttpPush(scene("push-nostore", NOSTORE, "", false, false));
    }

    @Test
    void pullWithoutStoreKilled() throws Exception {
        sweepPull(scene("nostore", NOSTORE, "", false, false));
    }

    @Test
    void sshRemotePullKilled() throws Exception {
        sweepSshPull(scene("sshpull", "", "", false, false));
    }

    private void sweepSshPull(Scene s) throws Exception {
        try (Hg src = Hg.open(s.src(), ProcSupport.options());
                RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(Files.createDirectories(root.resolve(s.name() + "-keys")),
                        (cmd, in, out, err) -> HgSshServer.builder(src, HgServerPolicy.defaults()).build().handle(in, out, err, false))) {
            sweep(s, (work, log, k) -> ProcSupport.run(env(new ProcessBuilder(ProcSupport.straceCommand(log, k,
                    ProcSupport.javaCommand(Child.class, "pullssh", work.toString(), Integer.toString(ssh.port),
                            ssh.clientKeyFile.toString(), ssh.hostFingerprint))), work), 120));
        }
    }

    @Test
    void cloneBundlePullKilled() throws Exception {
        Scene s = scene("clonebundle", "", "", false, true);
        Path bundle = root.resolve("clonebundle.hg");
        sh(s.src(), "hg bundle -q --all -t none-v2 " + bundle);
        var served = new java.util.concurrent.atomic.AtomicInteger();
        var http = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", x -> {
            served.incrementAndGet();
            x.sendResponseHeaders(200, Files.size(bundle));
            try (var o = x.getResponseBody()) {
                Files.copy(bundle, o);
            }
        });
        http.start();
        try {
            Files.writeString(s.src().resolve(".hg/clonebundles.manifest"),
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/b.hg BUNDLESPEC=none-v2\n");
            useCloneBundles = true;
            serveExtra = List.of("--config", "extensions.clonebundles=");
            sweepHttpPull(s, false);
            assertThat(served.get()).isPositive();
        } finally {
            useCloneBundles = false;
            serveExtra = List.of();
            http.stop(0);
        }
    }

    /** bundle2 를 광고하지 않는 원본의 stream(v1, {@code stream_out}). */
    @Test
    void httpStreamV1PullIntoEmptyKilled() throws Exception {
        serveExtra = List.of("--config", "experimental.bundle2-advertise=false");
        try {
            sweepHttpPull(scene("streamv1", "", "", false, true), true);
        } finally {
            serveExtra = List.of();
        }
    }

    /** 565번 13103(9802): 4 MB 개정을 싣는 HTTP 원격 pull. */
    @Test
    void httpPullOfALargeRevisionKilled() throws Exception {
        sweepHttpPull(scene("httppull-huge", "", HUGE, false, false), false);
    }

    /** 565번 13103(9802): 4 MB 개정을 싣는 SSH 원격 pull. */
    @Test
    void sshRemotePullOfALargeRevisionKilled() throws Exception {
        sweepSshPull(scene("sshpull-huge", "", HUGE, false, false));
    }

    @Test
    void httpPushReceiverKilled() throws Exception {
        sweepHttpPush(scene("httppush", "", "", false, false));
    }

    @Test
    void sshBundle2PushReceiverKilled() throws Exception {
        sweepSshPush(scene("sshpush2", "", "", false, false));
    }

    /** 491번(10002): SSH push 한 요청이 바꾼 changeset, bookmark, phase 를 rollback 한 번이 모두 되돌린다. */
    @Test
    void oneRollbackUndoesAnSshPush() throws Exception {
        Scene s = scene("sshrollback", "", "", false, false);
        Path work = fresh(s.scene(), "sshrollback-work");
        Map<String, byte[]> before = snapshot(work);
        Path ssh = root.resolve("sshrollback-ssh");
        StringBuilder sb = new StringBuilder("#!/bin/bash\nulimit -v 8000000\nexec");
        for (String part : ProcSupport.javaCommand(Child.class, "sshserve", work.resolve("repo").toString())) {
            sb.append(" '").append(part).append('\'');
        }
        Files.writeString(ssh, sb.append('\n').toString());
        ssh.toFile().setExecutable(true);
        ProcSupport.run(env(new ProcessBuilder(ProcSupport.hgCommand("-R", s.src().toString(), "push", "-q", "-f", "-B", "mark", "-e",
                ssh.toString(), "ssh://u@h/x")), root), 60);
        Map<String, byte[]> pushed = snapshot(work);
        assertThat(pushed.get(changelogKey(s))).isNotEqualTo(before.get(changelogKey(s)));
        assertThat(pushed.keySet()).contains("repo/bookmarks");

        try (Hg hg = Hg.open(work.resolve("repo"), ProcSupport.options())) {
            assertThat(hg.rollback().call().applied()).isTrue();
        }

        assertThat(diff(before, snapshot(work), false)).isNull();
        List<String> failures = new ArrayList<>();
        verify("rollback 뒤", work.resolve("repo"), failures);
        assertThat(failures).isEmpty();
    }

    @Test
    void httpPushWithMarkersKilled() throws Exception {
        sweepHttpPush(scene("httpmarker", MARKERS, AMEND, false, false));
    }

    /** 8 MiB 를 넘는 개정(흘림 길)을 SSH, HTTP pull 로 받다가 죽음. */
    @Test
    void sshRemotePullOfAHugeRevisionKilled() throws Exception {
        Scene s = scene("sshpull-huge-streamed", "", HUGE_STREAMED, false, false);
        try (Hg src = Hg.open(s.src(), ProcSupport.options());
                RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(Files.createDirectories(root.resolve("sshpull-huge-streamed-keys")),
                        (cmd, in, out, err) -> HgSshServer.builder(src, HgServerPolicy.defaults()).build().handle(in, out, err, false))) {
            sweep(s, (work, log, k) -> ProcSupport.run(env(new ProcessBuilder(ProcSupport.straceCommand(log, k,
                    ProcSupport.javaCommand(Child.class, "pullssh", work.toString(), Integer.toString(ssh.port),
                            ssh.clientKeyFile.toString(), ssh.hostFingerprint))), work), 120));
        }
    }

    @Test
    void httpPullOfAHugeRevisionKilled() throws Exception {
        sweepHttpPull(scene("httppull-huge-streamed", "", HUGE_STREAMED, false, false), false);
    }

    @Test
    void httpPullKilled() throws Exception {
        sweepHttpPull(scene("httppull", "", "", false, false), false);
    }

    @Test
    void httpStreamPullIntoEmptyKilled() throws Exception {
        sweepHttpPull(scene("httpstream", "", "", false, true), true);
    }

    @Test
    void pullWithPersistentNodemapKilled() throws Exception {
        sweepPull(scene("nodemap", NODEMAP, "", false, false));
    }

    @Test
    void pullIntoShareKilled() throws Exception {
        sweepPull(scene("share", "", "", true, false));
    }

    @Test
    void pullWithMarkersKilled() throws Exception {
        sweepPull(scene("marker", MARKERS, AMEND, false, false));
    }

    @Test
    void pullWithLfsKilled() throws Exception {
        sweepPull(scene("lfs", LFS, "", false, false));
    }

    @Test
    void pullWithLargefilesKilled() throws Exception {
        sweepPull(scene("largefiles", LARGEFILES, LARGE, false, false));
    }

    private void sweepPull(Scene s) throws Exception {
        sweep(s, (work, log, k) -> {
            ProcSupport.run(env(new ProcessBuilder(ProcSupport.straceCommand(log, k,
                    ProcSupport.javaCommand(Child.class, "pull", work.toString(), s.src().toString()))), work), 120);
        });
    }

    private void sweepHttpPull(Scene s, boolean stream) throws Exception {
        Path serveLog = root.resolve(s.name() + "-serve.log");
        ProcessBuilder pb = env(new ProcessBuilder(ProcSupport.hgCommand("-R", s.src().toString(), "serve", "-p", "0", "-a", "127.0.0.1",
                "-v", "--config", "server.uncompressed=true", "-A", "/dev/null")), root);
        pb.command().addAll(serveExtra);
        pb.environment().put("PYTHONUNBUFFERED", "1");
        Process server = pb.redirectOutput(serveLog.toFile()).start();
        try {
            String url = null;
            for (int i = 0; i < 400 && url == null; i++) {
                var m = java.util.regex.Pattern.compile("bound to [^:]+:(\\d+)").matcher(Files.readString(serveLog));
                if (m.find()) {
                    url = "http://127.0.0.1:" + m.group(1) + "/";
                } else {
                    Thread.sleep(25);
                }
            }
            assertThat(url).as(Files.readString(serveLog)).isNotNull();
            String u = url;
            sweep(s, (work, log, k) -> ProcSupport.run(env(new ProcessBuilder(ProcSupport.straceCommand(log, k,
                    ProcSupport.javaCommand(Child.class, "pullurl", work.toString(), u, Boolean.toString(stream), Boolean.toString(useCloneBundles)))), work), 120));
        } finally {
            server.destroy();
            if (!server.waitFor(10, TimeUnit.SECONDS)) {
                server.destroyForcibly();
            }
        }
    }

    private void sweepHttpPush(Scene s) throws Exception {
        sweep(s, (work, log, k) -> {
            Path port = work.resolveSibling(work.getFileName() + ".port");
            Files.deleteIfExists(port);
            Process server = env(new ProcessBuilder(ProcSupport.straceCommand(log, k,
                    ProcSupport.javaCommand(Child.class, "httpserve", work.toString(), port.toString()))), work)
                    .redirectOutput(work.resolveSibling("httpserve.out").toFile()).start();
            try {
                for (int i = 0; i < 800 && !Files.exists(port) && server.isAlive(); i++) {
                    Thread.sleep(25);
                }
                if (Files.exists(port)) {
                    ProcSupport.run(env(new ProcessBuilder(ProcSupport.hgCommand("-R", s.src().toString(), "push", "-q", "-f", "-B",
                            "mark", "http://127.0.0.1:" + Files.readString(port) + "/")), root), 60);
                }
            } finally {
                server.getOutputStream().close();
                if (!server.waitFor(60, TimeUnit.SECONDS)) {
                    server.destroyForcibly();
                }
            }
        });
    }

    private void sweepSshPush(Scene s) throws Exception {
        sweep(s, (work, log, k) -> {
            Path ssh = work.resolveSibling("fakessh");
            StringBuilder sb = new StringBuilder("#!/bin/bash\nulimit -v 8000000\nexec");
            for (String part : ProcSupport.straceCommand(log, k, ProcSupport.javaCommand(Child.class, "sshserve", work.toString()))) {
                sb.append(" '").append(part).append('\'');
            }
            Files.writeString(ssh, sb.append('\n').toString());
            ssh.toFile().setExecutable(true);
            ProcSupport.run(env(new ProcessBuilder(ProcSupport.hgCommand("-R", s.src().toString(), "push", "-q", "-f", "-B", "mark",
                    "-e", ssh.toString(), "ssh://u@h/x")), root), 60);
        });
    }

    // ---- 쓸기와 판정 ----

    @FunctionalInterface
    private interface Op {
        /** {@code work} 저장소에 받기를 하되 받는 프로세스를 {@code strace} 로 돌리고 {@code k} 번째 호출에서 죽인다(0 이면 죽이지 않음). */
        void run(Path work, Path log, int k) throws Exception;
    }

    private static int objectTemps;
    private static boolean useCloneBundles;
    private static List<String> serveExtra = List.of();

    /** 객체 폴더의 임시 파일과 표지(S09 L-4a). */
    private static List<String> objectTempNames(Path scene) throws IOException {
        try (Stream<Path> w = Files.walk(scene)) {
            return w.filter(p -> String.valueOf(p.getFileName()).startsWith("tmp-") && Files.isRegularFile(p))
                    .map(p -> scene.relativize(p).toString()).toList();
        }
    }

    private void sweep(Scene s, Op op) throws Exception {
        objectTemps = 0;
        Path log = root.resolve(s.name() + ".strace");
        Path counting = fresh(s.scene(), s.name() + "-count");
        Map<String, byte[]> before = snapshot(s.scene());
        op.run(counting.resolve("repo"), log, 0);
        Map<String, byte[]> done = snapshot(counting);
        assertThat(done.get(changelogKey(s))).as("죽이지 않은 실행이 받아야 함").isNotEqualTo(before.get(changelogKey(s)));
        int max = maxPerThread(log);
        int step = Math.max(1, max / POINTS);
        List<String> failures = new ArrayList<>();
        int journals = 0;
        for (int k = 1; k <= max; k += step) {
            Path work = fresh(s.scene(), s.name() + "-k");
            op.run(work.resolve("repo"), log, k);
            journals += check(s, s.name() + "@" + k + "/" + max, work, before, failures) ? 1 : 0;
        }
        System.out.println("DATA1 " + s.name() + " 지점 " + max + " journal " + journals + " 객체 임시 파일 " + objectTemps);
        assertThat(failures).isEmpty();
        assertThat(journals).isPositive();
    }

    private static String changelogKey(Scene s) {
        String name = Files.isDirectory(s.scene().resolve("base")) ? "base" : "repo";
        boolean store = Files.isDirectory(s.scene().resolve(name).resolve(".hg/store"));
        return name + (store ? "/store/00changelog.i" : "/00changelog.i");
    }

    /** strace 의 {@code when} 은 스레드마다 세므로 죽일 수 있는 지점은 가장 많이 부른 스레드의 수까지다. */
    private static int maxPerThread(Path log) throws IOException {
        Map<String, Integer> n = new HashMap<>();
        try (Stream<String> s = Files.lines(log, StandardCharsets.ISO_8859_1)) {
            for (String l : (Iterable<String>) s::iterator) {
                int sp = l.indexOf(' ');
                if (sp > 0 && !l.contains("resumed>") && !l.contains("+++") && !l.contains("---") && l.indexOf('(') > sp) {
                    n.merge(l.substring(0, sp), 1, Integer::sum);
                }
            }
        }
        return n.values().stream().mapToInt(Integer::intValue).max().orElse(0);
    }

    private static Path fresh(Path from, String label) throws Exception {
        Path p = root.resolve(label);
        SafeFiles.deleteTree(p);
        ProcSupport.copyTree(from, p);
        return p;
    }

    /** {@code repo}(와 {@code base})의 {@code .hg}. LFS, largefiles 객체는 따로 검사하므로 뺀다. */
    private static Map<String, byte[]> snapshot(Path scene) throws IOException {
        Map<String, byte[]> m = new TreeMap<>();
        for (String name : List.of("base", "repo")) {
            if (Files.isDirectory(scene.resolve(name).resolve(".hg"))) {
                ProcSupport.files(scene.resolve(name)).forEach((k, v) -> m.put(name + "/" + k, v));
            }
        }
        return m;
    }

    /** 비교에서 빼는 것: 내용이 이름인 객체(따로 검사), nodemap(A-46, A-79), hg 가 모르는 이 라이브러리의 받기 임시 파일(byHg 만). */
    private static String diff(Map<String, byte[]> before, Map<String, byte[]> after, boolean byHg) {
        Map<String, byte[]> a = new TreeMap<>();
        Map<String, byte[]> b = new TreeMap<>();
        for (var e : List.of(Map.entry(before, a), Map.entry(after, b))) {
            e.getKey().forEach((k, v) -> {
                String rel = k.substring(k.indexOf('/') + 1);
                boolean object = rel.startsWith("store/lfs/") || rel.startsWith("largefiles/") || rel.startsWith("store/largefiles/");
                // recover 가 지우는 bookmarks 의 보존 사본(S02 A-92)은 hg 가 모르는 이 라이브러리의 것이다
                boolean preserved = rel.startsWith("bookmarks.rollback");
                boolean ourTemp = preserved || byHg && (rel.startsWith("pull-recv-") || rel.startsWith("push-recv-") || rel.startsWith("scratch-")
                        || rel.startsWith("recv-") || rel.startsWith("stream-fncache-"));
                if (!object && !ourTemp && !ProcSupport.volatileFile(rel)
                        && !rel.matches("store/00(changelog|manifest)(-[0-9a-f]+\\.nd|\\.n)")) {
                    e.getValue().put(k, v);
                }
            });
        }
        return ProcSupport.diff(a, b);
    }

    private static void verify(String label, Path repo, List<String> failures) throws Exception {
        ProcSupport.Out v = hg(repo, "verify", "-q");
        if (v.rc() != 0 || v.out().contains("abort") || v.out().contains("integrity") || v.out().contains("damaged")) {
            failures.add(label + ": verify " + v.out().strip());
        }
        if (Files.exists(repo.resolve(".hg/store/00changelog.n"))) {
            ProcSupport.Out n = hg(repo, "debugnodemap", "--check");
            if (n.rc() != 0) {
                failures.add(label + ": nodemap " + n.out().strip());
            }
        }
    }

    /** 이름이 내용의 해시인 객체 파일은 어느 시점에 죽어도 내용이 맞아야 한다. */
    private static void checkObjects(String label, Path scene, List<String> failures) throws Exception {
        try (Stream<Path> s = Files.walk(scene)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = scene.relativize(p).toString();
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                String name = String.valueOf(p.getFileName());
                String want = null;
                String got = null;
                if (rel.contains("store/lfs/objects/") && name.matches("[0-9a-f]{62}")) {
                    want = p.getParent().getFileName() + name;
                    got = digest("SHA-256", p);
                } else if (rel.contains("largefiles/") && name.matches("[0-9a-f]{40}")) {
                    want = name;
                    got = digest("SHA-1", p);
                }
                if (want != null && !want.equals(got)) {
                    failures.add(label + ": 객체 내용 불일치 " + rel);
                }
            }
        }
    }

    private static String digest(String algorithm, Path p) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(Files.readAllBytes(p)));
    }

    private static boolean check(Scene s, String label, Path work, Map<String, byte[]> before, List<String> failures) throws Exception {
        checkObjects(label, work, failures);
        objectTemps += objectTempNames(work).isEmpty() ? 0 : 1;
        Path repo = work.resolve("repo");
        Path store = Files.isDirectory(work.resolve("base")) ? work.resolve("base") : repo;
        if (!Files.exists(store.resolve(".hg/store/journal")) && !Files.exists(store.resolve(".hg/journal"))) {
            Path swept = fresh(work, work.getFileName() + "-swept").resolve("repo");
            try (Hg hg = Hg.open(swept, ProcSupport.options())) {
                hg.recover().call();
            }
            leftovers(label + " journal 없음", swept, failures);
            verify(label + " journal 없음", repo, failures);
            try (Hg hg = Hg.open(repo, ProcSupport.localPullOptions())) {
                hg.pull().setSource(s.src().toString()).call();
            } catch (Exception e) {
                failures.add(label + " journal 없음: 다시 받기 " + e);
            }
            verify(label + " journal 없음 다시 받은 뒤", repo, failures);
            checkObjects(label + " journal 없음 다시 받은 뒤", work, failures);
            return false;
        }
        String id = work.getFileName().toString();
        Path byHg = fresh(work, id + "-hg").resolve("repo");
        Path byLib = fresh(work, id + "-lib").resolve("repo");
        ProcSupport.Out o = hg(byHg, "recover");
        if (o.rc() != 0) {
            failures.add(label + ": hg recover " + o.out().strip());
        }
        try (Hg hg = Hg.open(byLib, ProcSupport.options())) {
            hg.recover().call();
        } catch (Exception e) {
            failures.add(label + ": 라이브러리 recover " + e);
        }
        for (Path x : List.of(byHg, byLib)) {
            String who = label + (x.equals(byHg) ? " hg recover" : " lib recover");
            String d = diff(before, snapshot(x.getParent()), x.equals(byHg));
            if (d != null) {
                failures.add(who + " 뒤 작업 전과 다름 " + d);
            }
            verify(who, x, failures);
            if (x.equals(byLib)) {
                leftovers(who, x, failures);
            }
        }
        // 다시 받기: hg 가 되돌린 곳은 라이브러리가, 라이브러리가 되돌린 곳은 hg 가 받는다
        try (Hg hg = Hg.open(byHg, ProcSupport.localPullOptions())) {
            hg.pull().setSource(s.src().toString()).call();
        } catch (Exception e) {
            failures.add(label + ": hg recover 뒤 라이브러리 pull " + e);
        }
        ProcSupport.Out p = hg(byLib, "pull", "-q", s.src().toString());
        if (p.rc() != 0) {
            failures.add(label + ": 라이브러리 recover 뒤 hg pull " + p.out().strip());
        }
        verify(label + " 다시 받기 hg 쪽", byHg, failures);
        verify(label + " 다시 받기 lib 쪽", byLib, failures);
        checkObjects(label + " 다시 받은 뒤", byHg.getParent(), failures);
        return true;
    }

    /** 라이브러리의 recover 뒤에는 받기의 임시 파일이 없어야 한다(S08 R-111b). */
    private static void leftovers(String label, Path repo, List<String> failures) throws IOException {
        List<String> objects = objectTempNames(repo.getParent());
        if (!objects.isEmpty()) {
            failures.add(label + ": 남은 객체 임시 파일 " + objects);
        }
        try (Stream<Path> s = Files.list(repo.resolve(".hg"))) {
            List<String> left = s.map(p -> String.valueOf(p.getFileName())).filter(n -> n.endsWith(".tmp") || n.endsWith(".live")
                    || n.endsWith(".x") || n.startsWith("stream-")).toList();
            if (!left.isEmpty()) {
                failures.add(label + ": 남은 임시 파일 " + left);
            }
        }
    }

    // ---- 프로세스 ----

    private static ProcessBuilder env(ProcessBuilder pb, Path cwd) {
        ProcSupport.env(pb, cwd);
        pb.environment().put("HOME", root.resolve("home").toString());
        pb.environment().put("XDG_CACHE_HOME", root.resolve("home/cache").toString());
        return pb;
    }

    private static ProcSupport.Out hg(Path cwd, String... args) throws IOException, InterruptedException {
        return ProcSupport.run(env(new ProcessBuilder(ProcSupport.hgCommand(args)), cwd), 120);
    }

    private static void sh(Path dir, String script) throws Exception {
        ProcSupport.Out o = ProcSupport.run(env(new ProcessBuilder("bash", "-c", "ulimit -v 4000000; set -e; " + script), dir), 120);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    /** 다른 JVM: {@code pull}, {@code pullssh}, {@code pullurl}, {@code httpserve}(표준 입력이 닫히면 끝), {@code sshserve}. */
    public static final class Child {
        private Child() {}

        public static void main(String[] a) throws Exception {
            Path repo = Path.of(a[1]);
            switch (a[0]) {
                case "pull" -> {
                    try (Hg hg = Hg.open(repo, ProcSupport.localPullOptions())) {
                        hg.pull().setSource(a[2]).call();
                    }
                }
                case "pullssh" -> {
                    OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                            .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build())
                            .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
                    try (Hg hg = Hg.open(repo, o)) {
                        hg.pull().setSource("ssh://u@127.0.0.1:" + a[2] + "/repo").setCredentials(Credentials.sshKey("u", Path.of(a[3]),
                                null, new SshHostVerification.PinnedFingerprints(java.util.Set.of(a[4])))).call();
                    }
                }
                case "pullurl" -> {
                    OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                            .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build())
                            .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
                    try (Hg hg = Hg.open(repo, o)) {
                        var pull = hg.pull().setSource(a[2]).setStream(Boolean.parseBoolean(a[3]));
                        if (Boolean.parseBoolean(a[4])) {
                            pull.setUseCloneBundles(true);
                        }
                        pull.call();
                    }
                }
                case "httpserve" -> {
                    try (Hg hg = Hg.open(repo, ProcSupport.options());
                            MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(hg, HgServerPolicy.defaults())
                                    .enforceWebPermissions(false).remoteUser(r -> "u").build().service(req, res))) {
                        Path tmp = Path.of(a[2] + ".new");
                        Files.writeString(tmp, Integer.toString(c.port()));
                        Files.move(tmp, Path.of(a[2]));
                        System.in.readAllBytes();
                    }
                }
                case "sshserve" -> {
                    try (Hg hg = Hg.open(repo, ProcSupport.options())) {
                        HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(System.in, System.out, System.err, false);
                        System.out.flush();
                    }
                }
                default -> throw new IllegalArgumentException(a[0]);
            }
            System.exit(0);
        }
    }
}
