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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.http.MiniContainer;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * The 46 scenes of the S07 reference vectors that carry a {@code client} entry: a real hg client pushes to our
 * {@code HgHttpServer}, and its output, exit code and the final server state are compared with the recording. The vectors
 * contain no recipe for building the client repository, so it is reconstructed from the recorded request body: the body's
 * changegroup (and obsmarkers) is applied to a copy of the server repository, and the body's bookmark moves, phase
 * publication (for a non-publishing server), largefiles and LFS objects are restored. Requires a real hg executable
 * ({@code S07Replay.HG}); the test is skipped without it. Set {@code S07_ONLY} to run a single scene.
 */
@Order(3)
@Tag("slow")
class S07ClientReplayTest {
    @Test
    void clientPushesMatchTheVectors() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        Map<String, Object> root = Json.map(Vectors.json("S07", "expected.json.xz"));
        RepoBundle repos = Vectors.bundle("S07", "repos.tar.xz");
        String only = System.getenv("S07_ONLY");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            String name = Json.str(sc.get("name"));
            if (sc.get("client") == null || only != null && !name.contains(only)) {
                continue;
            }
            total++;
            Path work = SafeFiles.newTempDir("s07c-");
            try {
                for (String bad : scenario(sc, repos, work)) {
                    failures.add(name + " " + bad);
                }
            } catch (Throwable t) {
                failures.add(name + ": 예외 " + t);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        if (only == null) {
            assertThat(total).isEqualTo(46);
        }
        assertThat(failures).as("%s", String.join("\n", failures)).isEmpty();
    }

    private static List<String> scenario(Map<String, Object> sc, RepoBundle repos, Path work) throws Exception {
        Map<String, Object> client = Json.map(sc.get("client"));
        Path serverDir = Files.createDirectories(work.resolve("s"));
        Path home = Files.createDirectories(work.resolve("home"));
        // For LFS scenes, files holds server-side objects used for request replay; in a real client flow the client owns them and uploads them
        Map<String, Object> serverScene = new LinkedHashMap<>(sc);
        boolean lfs = client.get("lfs") != null;
        if (lfs) {
            serverScene.remove("files");
        }
        Path repo = S07VectorTest.prepare(serverScene, repos, serverDir);
        Path local = prepareClient(sc, repos, work, home);

        List<String> bad = new ArrayList<>();
        String name = Json.str(sc.get("name"));
        List<Object> steps = Json.list(sc.get("steps"));
        String before = nodes(home, List.of("-R", repo.toString())).toString();
        List<String> requests = Collections.synchronizedList(new ArrayList<>());
        List<String> got;
        int code;
        try (Hg hg = Hg.open(repo)) {
            HgHttpServer server = HgHttpServer.builder(hg, HgServerPolicy.defaults()).enforceWebPermissions(true)
                    .remoteUser(r -> "alice").build();
            try (MiniContainer c = new MiniContainer((req, res) -> {
                String uri = req.getRequestURI();
                if (uri.contains("lfs")) {
                    requests.add(req.getMethod() + " " + uri);
                }
                server.service(req, res);
            })) {
                String url = "http://127.0.0.1:" + c.port() + "/";
                List<String> args = new ArrayList<>(List.of("-R", local.toString()));
                for (Object cfg : Json.list(client.get("cfg"))) {
                    args.add("--config");
                    args.add(Json.str(cfg).replace("$WORK", work.toString()));
                }
                args.add("push");
                Json.list(client.get("args")).forEach(a -> args.add(Json.str(a)));
                args.add(url);
                Done done = hg(home, args);
                code = done.rc();
                got = done.out().replace(url, "http://127.0.0.1:PORT/").lines().map(String::stripTrailing).toList();
            }
        }
        List<String> want = Json.list(client.get("out")).stream().map(x -> Json.str(x).stripTrailing()).toList();
        // Scene whose step expects a rejection (rc-obs-markers-only, S07 R-50, R-52): this server does not advertise obsmarkers, so
        // the client sends no markers. The marker notice lines an hg server would print are absent, and the server repository is untouched.
        long wantRc = Json.num(client.get("rc"));
        // S07 R-17: for single-head-per-branch scenes the reference state and server reply are those of an hg without that config line, so the expected client lines are rebuilt from the server output of the reference step
        if (name.startsWith("rc-single-head")) {
            List<String> lines = new ArrayList<>(want.subList(0, 2));
            Json.str(Json.map(Json.map(steps.get(0)).get("reply")).get("output")).lines().forEach(l -> lines.add("remote: " + l));
            want = lines;
            wantRc = 0;
        }
        boolean noMarkers = name.equals("rc-obs-markers-only");
        if (noMarkers) {
            want = want.stream().filter(l -> !l.startsWith("remote: ")).toList();
            if (!obsolete(repo).isEmpty()) {
                bad.add("서버에 marker 가 생김");
            }
        }
        if (code != wantRc || !got.equals(want)) {
            bad.add("출력: want " + wantRc + " " + want + " got " + code + " " + got);
        }
        if (lfs) {
            List<String> wl = Json.list(client.get("lfs")).stream()
                    .map(x -> Json.str(Json.list(x).get(0)) + " " + Json.str(Json.list(x).get(1))).toList();
            if (!requests.equals(wl)) {
                bad.add("LFS 요청: want " + wl + " got " + requests);
            }
        }
        if (noMarkers && !nodes(home, List.of("-R", repo.toString())).toString().equals(before)) {
            bad.add("서버 저장소가 바뀜");
        }
        Map<String, Object> last = Json.map(steps.get(steps.size() - 1));
        if (Json.str(last.get("expect")).equals("same") && last.get("state") != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> wantState = (Map<String, Object>) last.get("state");
            String d = S07Replay.stateDiff(wantState, S07Replay.state(repo), S07Replay.STATE_KEYS);
            if (!d.isEmpty()) {
                bad.add("상태: " + d);
            }
        }
        return bad;
    }

    private static Path prepareClient(Map<String, Object> sc, RepoBundle repos, Path work, Path home) throws Exception {
        String name = Json.str(sc.get("repo"));
        Path local = work.resolve("local");
        Files.move(repos.freshCopy(name).resolve(name), local);
        Map<String, Object> client = Json.map(sc.get("client"));
        Files.writeString(local.resolve(".hg/hgrc"), "");
        List<String> base = new ArrayList<>(List.of("-R", local.toString()));
        for (Object cfg : Json.list(client.get("cfg"))) {
            if (!Json.str(cfg).startsWith("devel.")) {
                base.add("--config");
                base.add(Json.str(cfg).replace("$WORK", work.toString()));
            }
        }
        if (!run(home, base, "log", "-r", "secret()", "-T", "{node}").out().isBlank()) {
            run(home, base, "phase", "-d", "-f", "-r", "secret()");
        }
        boolean nonPublishing = Json.str(sc.get("hgrc")).contains("publish = false")
                && !Json.list(client.get("args")).contains("--publish");
        Map<String, String> marks = new LinkedHashMap<>();
        List<String> publics = new ArrayList<>();
        int n = 0;
        for (Object so : Json.list(sc.get("steps"))) {
            Map<String, Object> step = Json.map(so);
            String cmd = Json.str(step.get("cmd"));
            byte[] body = step.get("body") == null ? new byte[0] : Base64.getDecoder().decode(Json.str(step.get("body")));
            if (cmd.equals("putlfile")) {
                Path cache = Files.createDirectories(work.resolve("lfcache"));
                Files.write(cache.resolve(arg(step, "sha")), body);
            } else if (cmd.equals("pushkey")) {
                pushkey(marks, publics, arg(step, "namespace"), arg(step, "key"), arg(step, "new"));
            } else if (cmd.equals("unbundle")) {
                byte[] apply = body;
                if (body.length > 4 && new String(body, 0, 4, StandardCharsets.US_ASCII).equals("HG20")) {
                    List<S07Replay.Part> keep = new ArrayList<>();
                    for (S07Replay.Part p : S07Replay.parseBundle2(body)) {
                        String kind = p.kind();
                        if (kind.equals("changegroup") || kind.equals("obsmarkers")) {
                            keep.add(p);
                        } else if (kind.equals("bookmarks")) {
                            ByteBuffer b = ByteBuffer.wrap(p.body());
                            while (b.hasRemaining()) {
                                byte[] node = new byte[20];
                                b.get(node);
                                byte[] mark = new byte[b.getShort()];
                                b.get(mark);
                                marks.put(new String(mark, StandardCharsets.UTF_8), S07Replay.HEX.formatHex(node));
                            }
                        } else if (kind.equals("phase-heads")) {
                            ByteBuffer b = ByteBuffer.wrap(p.body());
                            while (b.hasRemaining()) {
                                int phase = b.getInt();
                                byte[] node = new byte[20];
                                b.get(node);
                                if (phase == 0 && nonPublishing) {
                                    publics.add(S07Replay.HEX.formatHex(node));
                                }
                            }
                        } else if (kind.equals("pushkey")) {
                            pushkey(marks, publics, p.params().get("namespace"), p.params().get("key"), p.params().get("new"));
                        }
                    }
                    apply = keep.isEmpty() ? null : encode(keep);
                }
                if (apply != null) {
                    List<String> before = nodes(home, base);
                    Path f = work.resolve("b" + n++ + ".hg");
                    Files.write(f, apply);
                    run(home, base, "unbundle", f.toString());
                    for (String node : nodes(home, base)) {
                        if (!before.contains(node)) {
                            run(home, base, "phase", "-d", "-f", "-r", node);
                        }
                    }
                }
            }
        }
        for (String node : publics) {
            run(home, base, "phase", "-p", "-r", node);
        }
        // Scenes with an amending client: a marker saying the new revision replaces the old revision of the server bookmark must exist, or the client will not move the bookmark
        boolean evolution = Json.list(client.get("cfg")).contains("experimental.evolution=true");
        for (Map.Entry<String, String> m : marks.entrySet()) {
            if (evolution && !m.getValue().isEmpty()) {
                String old = run(home, base, "log", "-r", m.getKey(), "-T", "{node}").out().strip();
                run(home, base, "debugobsolete", old, m.getValue());
                run(home, base, "update", "-C", "-r", m.getValue()); // the working copy parent of an amending client is the new revision
            }
            if (m.getValue().isEmpty() || m.getValue().equals("f".repeat(40))) {
                run(home, base, "bookmark", "-d", m.getKey());
            } else {
                run(home, base, "bookmark", "-f", "-r", m.getValue(), m.getKey());
            }
        }
        if (client.get("lfs") != null) {
            for (Map.Entry<String, Object> e : Json.map(sc.get("files")).entrySet()) {
                Path p = local.resolve(e.getKey());
                Files.createDirectories(p.getParent());
                Files.writeString(p, Json.str(e.getValue()), StandardCharsets.UTF_8);
            }
        }
        return local;
    }

    private static String obsolete(Path repo) throws Exception {
        return hg(repo.getParent().getParent().resolve("home"), List.of("-R", repo.toString(), "debugobsolete")).out();
    }

    private static void pushkey(Map<String, String> marks, List<String> publics, String namespace, String key, String value) {
        if (namespace.equals("bookmarks")) {
            marks.put(key, value);
        } else if (value.equals("0")) {
            publics.add(key);
        }
    }

    /** Decodes the hex-encoded value of the named argument of a reference step, as UTF-8. */
    private static String arg(Map<String, Object> step, String key) {
        for (Object o : Json.list(step.get("args"))) {
            List<Object> kv = Json.list(o);
            if (Json.str(kv.get(0)).equals(key)) {
                return new String(S07Replay.HEX.parseHex(Json.str(kv.get(1))), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalArgumentException(key);
    }

    /** Encodes the given parts as an uncompressed HG20 bundle that contains only those parts. */
    private static byte[] encode(List<S07Replay.Part> parts) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(all);
        out.writeBytes("HG20");
        out.writeInt(0);
        int id = 0;
        for (S07Replay.Part p : parts) {
            ByteArrayOutputStream header = new ByteArrayOutputStream();
            DataOutputStream h = new DataOutputStream(header);
            String type = p.kind().toUpperCase(java.util.Locale.ROOT);
            h.writeByte(type.length());
            h.writeBytes(type);
            h.writeInt(id++);
            // The parameters of the two source parts are all known to hg, so every one is written in the mandatory column
            h.writeByte(p.params().size());
            h.writeByte(0);
            for (Map.Entry<String, String> kv : p.params().entrySet()) {
                h.writeByte(kv.getKey().length());
                h.writeByte(kv.getValue().length());
            }
            for (Map.Entry<String, String> kv : p.params().entrySet()) {
                h.writeBytes(kv.getKey());
                h.writeBytes(kv.getValue());
            }
            out.writeInt(header.size());
            header.writeTo(out);
            if (p.body().length > 0) {
                out.writeInt(p.body().length);
                out.write(p.body());
            }
            out.writeInt(0);
        }
        out.writeInt(0);
        return all.toByteArray();
    }

    private static List<String> nodes(Path home, List<String> base) throws Exception {
        return run(home, base, "log", "--hidden", "-T", "{node}\\n").out().lines().toList();
    }

    private static Done run(Path home, List<String> base, String... more) throws Exception {
        List<String> args = new ArrayList<>(base);
        args.add("--hidden");
        args.addAll(List.of(more));
        Done d = hg(home, args);
        // A phase command with nothing to change and an unbundle that adds nothing both exit with 1
        if (d.rc() != 0 && d.rc() != 1) {
            throw new IllegalStateException(args + " -> " + d.rc() + " " + d.out());
        }
        return d;
    }

    private record Done(int rc, String out) {}

    private static Done hg(Path home, List<String> args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "hg", S07Replay.HG, "--config",
                "storage.revlog.persistent-nodemap.slow-path=allow"));
        cmd.addAll(args);
        Path out = Files.createTempFile(home, "o", ".txt");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(home.toFile()).redirectErrorStream(true).redirectOutput(out.toFile());
        pb.environment().clear();
        pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HGRCPATH", "", "HGPLAIN", "1", "HGUSER", "t", "HGEDITOR", "true",
                "TZ", "UTC", "LC_ALL", "C.UTF-8", "HOME", home.toString()));
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        Process p = pb.start();
        if (!p.waitFor(180, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            p.waitFor(10, TimeUnit.SECONDS);
            return new Done(-1, "TIMEOUT");
        }
        return new Done(p.exitValue(), new String(Files.readAllBytes(out), StandardCharsets.UTF_8));
    }
}
