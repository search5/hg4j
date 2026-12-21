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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgAuthException;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Runs the 168 HTTP and SSH recorded scenes of S08 (vectors/S08) through the public API (specification section 15). The recordings
 * come from real hg: {@code hg serve} for HTTP (behind a recording proxy) and {@code hg -R path serve --stdio} for SSH (launched
 * by a MINA SSHD server). The target repository is read with real hg and compared with the recorded answer.
 * <p>
 * Verdicts are those of S08VectorTest (ok, status, hooks, leaked text, objects not received, authentication kind, invariants,
 * rollback, source unchanged), plus the kind and order of data requests, no write requests, no use of commands that were not
 * advertised, and no request to an address that must be rejected. To run a single scene, set the environment variable
 * {@code S08R_ONLY=<part of the id>}.
 */
@Order(2)
@Tag("slow") // slow test class: replaying the recordings takes minutes, so slowTest collects it and runs it in parallel (BUILD.md)
class S08RemoteVectorTest {
    private static final Set<String> DATA_CMDS = Set.of("getbundle", "changegroup", "changegroupsubset", "stream_out",
            "get_cached_bundle_inline", "static", "lfsbatch");
    private static final Set<String> WRITE_CMDS = Set.of("pushkey", "unbundle", "putlfile");
    /**
     * Intentional difference (S08 R-80, the "recorded-answer exception" of D-12): on a {@code secret=1} pull that brings no new
     * changeset, real hg creates the remote bookmark and publishes the draft changesets, but this server's target repository must
     * stay as it was before the operation.
     */
    private static final Set<String> SECRET_NOTHING_NEW = Set.of("secret-option-nothing@http");
    /**
     * Scenes replayed with stream fetching explicitly enabled (R-88: it is off by default, so the recorded {@code stream-preferred}
     * is normally a plain pull under the default configuration). Even when enabled, the status and the order of data requests
     * match the recording (cb-stream includes {@code static}), and a single rollback restores the pre-operation state. Scenes
     * where stream does not apply (non-empty target, secret server) fall back to a plain pull and match the same recording.
     */
    private static final Set<String> STREAM_ON = Set.of("cb-stream@http", "stream-preferred@http", "stream-preferred-nonempty@http",
            "stream-preferred-secret@http");
    private static final Set<String> SECRET_NO_BOOKMARKS = Set.of("secret-option@http", "secret-option@ssh");

    @Test
    void remoteScenariosMatchTheVectors() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(RemoteFixtures.HG)), "hg 가 없다");
        Map<String, Object> root = Json.map(Vectors.json("S08", "expected.json.xz"));
        Map<String, Object> expected = Json.map(root.get("expected"));
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        String only = System.getenv("S08R_ONLY");
        List<String> failures = new ArrayList<>();
        int total = 0;
        int passed = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            String id = Json.str(sc.get("id"));
            Map<String, Object> server = sc.get("server") == null ? null : Json.map(sc.get("server"));
            String transport = server == null ? null : Json.str(server.get("transport"));
            if (transport == null || transport.equals("local") || Boolean.TRUE.equals(sc.get("record"))) {
                continue;
            }
            if (only != null && !id.contains(only)) {
                continue;
            }
            total++;
            Path work = SafeFiles.newTempDir("s08r-");
            try {
                List<String> bad = runScenario(sc, Json.map(expected.get(id)), repos, work);
                if (bad.isEmpty()) {
                    passed++;
                } else {
                    failures.add(id + ": " + String.join(" | ", bad.subList(0, Math.min(3, bad.size()))));
                }
            } catch (Throwable t) {
                failures.add(id + ": 예외 " + t);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S08 원격 장면: " + passed + " / " + total );
        failures.forEach(f -> System.out.println("  FAIL " + (f.length() > 900 ? f.substring(0, 900) : f)));
        if (only == null) {
            assertThat(total).isEqualTo(165); // 168 scenes, of which 3 are record-only (lfs and largefiles targets without the extension) and are not executed
        }
        assertThat(failures).as("실패한 장면").isEmpty();
    }

    /** The remote of one scene (server process, proxy, SSH). */
    private static final class Remote implements AutoCloseable {
        RemoteFixtures.HgServe serve;
        RemoteFixtures.Proxy proxy;
        RemoteFixtures.Proxy second;
        RemoteFixtures.SshHg ssh;
        String url;
        final boolean isSsh;

        @SuppressWarnings("unchecked")
        Remote(Path work, Map<String, Object> spec) throws Exception {
            String repo = Json.str(spec.get("repo"));
            isSsh = Json.str(spec.get("transport")).equals("ssh");
            String manifest = spec.get("manifest") == null ? null : Json.str(spec.get("manifest"));
            if (!isSsh) {
                List<String> cfg = new ArrayList<>();
                if (spec.get("config") != null) {
                    Json.list(spec.get("config")).forEach(c -> cfg.add(Json.str(c)));
                }
                serve = new RemoteFixtures.HgServe(work, work.resolve(repo), cfg);
                Map<String, Object> opts = new HashMap<>(spec.get("proxy") == null ? Map.of() : Json.map(spec.get("proxy")));
                Map<String, byte[]> files = new HashMap<>();
                if (spec.get("files") != null) {
                    for (Map.Entry<String, Object> e : Json.map(spec.get("files")).entrySet()) {
                        files.put(e.getKey(), Files.readAllBytes(work.resolve(Json.str(e.getValue()))));
                    }
                }
                boolean red = Boolean.TRUE.equals(opts.remove("redirect_second"));
                Object rq = opts.remove("redirect_query");
                proxy = new RemoteFixtures.Proxy(serve.port, opts, files);
                if (red) {
                    second = proxy;
                    Map<String, Object> ro = new HashMap<>();
                    ro.put("redirect", "http://127.0.0.1:" + second.port + "/");
                    if (rq != null) {
                        ro.put("redirect_query", rq);
                    }
                    proxy = new RemoteFixtures.Proxy(serve.port, ro, Map.of());
                }
                url = "http://127.0.0.1:" + proxy.port + "/";
            } else {
                ssh = new RemoteFixtures.SshHg(work);
                if (spec.get("sshmode") != null) {
                    ssh.mode = Json.str(spec.get("sshmode"));
                }
                url = "ssh://u@127.0.0.1:" + ssh.port + "/" + repo;
            }
            if (manifest != null) {
                Files.writeString(work.resolve(repo).resolve(".hg/clonebundles.manifest"),
                        manifest.replace("$URL", isSsh ? "http://127.0.0.1:9/" : url), StandardCharsets.UTF_8);
            }
        }

        /** Returns the requests so far as a list of {@code [cmd]} entries and clears the log. */
        List<String> flow() {
            List<String> out = new ArrayList<>();
            if (proxy != null) {
                List<RemoteFixtures.Entry> all = new ArrayList<>(proxy.log);
                if (second != null) {
                    all.addAll(second.log);
                }
                for (RemoteFixtures.Entry e : all) {
                    if (e.path().startsWith("/static/")) {
                        out.add("static");
                    } else if (e.path().endsWith("/objects/batch")) {
                        out.add("lfsbatch");
                    } else if (e.path().contains("/.hglfs/") || e.path().contains("/.git/")) {
                        out.add("lfsobject");
                    } else if (!e.cmd().isEmpty()) {
                        out.add(e.cmd());
                    }
                }
                proxy.log.clear();
                if (second != null) {
                    second.log.clear();
                }
            } else {
                out.addAll(RemoteFixtures.parseSshCommands(RemoteFixtures.joined(ssh.received)));
                ssh.received.clear();
            }
            return out;
        }

        int attempts() {
            return proxy != null ? proxy.log.size() + (second == null ? 0 : second.log.size()) : ssh.connections.get();
        }

        @Override
        public void close() {
            if (proxy != null) {
                proxy.close();
            }
            if (second != null) {
                second.close();
            }
            if (serve != null) {
                serve.close();
            }
            if (ssh != null) {
                ssh.close();
            }
        }
    }

    private List<String> runScenario(Map<String, Object> sc, Map<String, Object> want, RepoBundle repos, Path work)
            throws Exception {
        List<String> bad = new ArrayList<>();
        for (Map.Entry<String, Object> e : Json.map(sc.get("repos")).entrySet()) {
            Path src = repos.master().resolve(Json.str(e.getValue()));
            if (Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS)) {
                S08VectorTest.copyTree(src, work.resolve(e.getKey()));
            } else {
                Files.copy(src, work.resolve(e.getKey()));
            }
        }
        if (sc.get("hgrc") != null) {
            for (Map.Entry<String, Object> e : Json.map(sc.get("hgrc")).entrySet()) {
                Files.writeString(work.resolve(e.getKey()).resolve(".hg/hgrc"),
                        Json.str(e.getValue()).replace("$WORK", work.toString()).replace("$HG", RemoteFixtures.HG),
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        }
        Map<String, Object> serverSpec = Json.map(sc.get("server"));
        String serverRepo = Json.str(serverSpec.get("repo"));
        List<Object> steps = Json.list(sc.get("steps"));
        List<Object> wantSteps = Json.list(want.get("steps"));
        try (Remote remote = new Remote(work, serverSpec)) {
            for (int i = 0; i < steps.size(); i++) {
                Map<String, Object> step = Json.map(steps.get(i));
                Map<String, Object> w = Json.map(wantSteps.get(i));
                String tag = "단계 " + i + ": ";
                String op = Json.str(step.get("op"));
                Path target = work.resolve(Json.str(step.get("repo")));
                List<List<String>> opts = new ArrayList<>();
                if (step.get("opts") != null) {
                    for (Object p : Json.list(step.get("opts"))) {
                        List<String> kv = new ArrayList<>();
                        Json.list(p).forEach(x -> kv.add(Json.str(x)));
                        opts.add(kv);
                    }
                }
                Map<String, Object> before = S08VectorTest.state(work, target);
                Map<String, String> srcBefore = S08VectorTest.treeHash(work.resolve(serverRepo));
                boolean deny = Boolean.TRUE.equals(step.get("deny")) || Boolean.TRUE.equals(step.get("norequest"));
                Map<String, Object> got = new TreeMap<>();
                boolean ok;
                String cls = null;
                String message = null;
                List<String> missing = null;
                String url = step.get("url") == null ? "$URL" : Json.str(step.get("url"));
                url = url.replace("$URL", remote.url).replace("$WORK", work.toString());
                if (remote.proxy != null) {
                    url = url.replace("$PORT", String.valueOf(remote.proxy.port));
                }
                try {
                    HgEnvironment.Builder eb = HgEnvironment.builder();
                    AddressPolicy.Builder ap = AddressPolicy.builder().allowLocalSources(!url.startsWith("http") && !url.startsWith("ssh"));
                    if (!Boolean.TRUE.equals(step.get("deny"))) {
                        ap.allow("127.0.0.1");
                    }
                    eb.addressPolicy(ap.build());
                    try (Hg h = Hg.open(target, OpenOptions.defaults().environment(eb.build()))) {
                        if (op.equals("lfsfetch")) {
                            var r = h.fetchObjects().setSource(url).call();
                            List<String> ids = new ArrayList<>();
                            r.unfetchedObjects().forEach(u -> ids.add(u.id()));
                            ids.sort(null);
                            missing = ids;
                        } else {
                            PullCommand c = h.pull().setSource(url).setTimeout(Duration.ofSeconds(60));
                            List<String> revs = new ArrayList<>();
                            List<String> bms = new ArrayList<>();
                            List<String> brs = new ArrayList<>();
                            boolean lfs = false;
                            String user = null;
                            String password = null;
                            for (List<String> kv : opts) {
                                switch (kv.get(0)) {
                                    case "rev" -> revs.add(kv.get(1));
                                    case "bookmark" -> bms.add(kv.get(1));
                                    case "branch" -> brs.add(kv.get(1));
                                    case "force" -> c.setForce(true);
                                    case "secret" -> c.setNewAsSecret(true);
                                    case "lfs" -> lfs = true;
                                    case "user" -> user = kv.get(1);
                                    case "password" -> password = kv.get(1);
                                    default -> throw new IllegalStateException("모르는 옵션 " + kv);
                                }
                            }
                            if (!revs.isEmpty()) {
                                c.setRevisions(revs);
                            }
                            if (!bms.isEmpty()) {
                                c.setBookmarks(bms);
                            }
                            if (!brs.isEmpty()) {
                                c.setBranches(brs);
                            }
                            if (user != null) {
                                c.setCredentials(Credentials.password(user, password.toCharArray()));
                            } else if (remote.isSsh) {
                                c.setCredentials(Credentials.sshKey("u", remote.ssh.clientKeyFile, null,
                                        new SshHostVerification.PinnedFingerprints(Set.of(remote.ssh.hostFingerprint))));
                            }
                            if (STREAM_ON.contains(Json.str(sc.get("id")))) {
                                c.setStream(true);
                            }
                            c.setFetchObjects(lfs); // replay rule of the recording: objects are fetched only when lfs=1 is present (R-90)
                            PullResult r = c.call();
                            if (lfs) {
                                List<String> ids = new ArrayList<>();
                                r.unfetchedObjects().forEach(u -> ids.add(u.id()));
                                ids.sort(null);
                                missing = ids;
                            }
                        }
                    }
                    ok = true;
                } catch (HgException e) {
                    ok = false;
                    cls = e instanceof HgAuthException ? "auth" : "fail";
                    message = e.getMessage();
                } catch (Exception e) {
                    ok = false;
                    cls = "fail";
                    message = e.toString();
                }
                List<String> flow = remote.flow();
                got.put("source_unchanged", S08VectorTest.treeHash(work.resolve(serverRepo)).equals(srcBefore));
                Map<String, Object> st = S08VectorTest.state(work, target);
                got.put("state", st);
                if (missing != null) {
                    got.put("missing", missing);
                }
                String hooks = S08VectorTest.read(target.resolve("hooks.log"));
                if (hooks != null) {
                    got.put("hooks", new ArrayList<>(java.util.Arrays.asList(hooks.split("\n")).stream().filter(s -> !s.isEmpty()).toList()));
                }
                if (step.get("secret_text") != null) {
                    String secret = Json.str(step.get("secret_text"));
                    boolean leak = message != null && message.contains(secret);
                    for (String p : S08VectorTest.walk(target.resolve(".hg"))) {
                        String t = S08VectorTest.read(target.resolve(".hg").resolve(p));
                        leak |= t != null && t.contains(secret);
                    }
                    got.put("leak", leak);
                }
                if (!ok) {
                    Map<String, Object> a = new TreeMap<>(st);
                    Map<String, Object> b = new TreeMap<>(before);
                    a.remove("lfs");
                    b.remove("lfs");
                    got.put("unchanged", a.equals(b));
                }
                if (op.equals("pull") && !st.equals(before)) {
                    Path probe = work.resolve("probe");
                    S08VectorTest.copyTree(target, probe);
                    S08VectorTest.Run r = S08VectorTest.hg(work, S08VectorTest.repoArgs(probe, "--config", "ui.rollback=1", "rollback", "-f"));
                    Map<String, Object> after = S08VectorTest.state(work, probe);
                    boolean same = r.rc() == 0;
                    for (String k : new String[] {"log", "bookmarks", "obsmarkers"}) {
                        same &= java.util.Objects.equals(after.get(k), before.get(k));
                    }
                    got.put("rollback", same);
                    SafeFiles.deleteTree(probe);
                }
                // comparison
                boolean wantOk = Boolean.TRUE.equals(w.get("ok"));
                if (wantOk != ok) {
                    bad.add(tag + "ok 정답 " + wantOk + " 후보 " + ok + " " + cls + " " + message);
                }
                String id = Json.str(sc.get("id"));
                for (String key : new String[] {"state", "hooks", "leak", "missing"}) {
                    if (!w.containsKey(key) || (key.equals("state") && !wantOk)) {
                        continue;
                    }
                    Object wv = w.get(key);
                    Object gv = got.get(key);
                    if (key.equals("state") && gv != null) {
                        Set<String> drop = new TreeSet<>();
                        if (step.get("ignore_state") != null) {
                            Json.list(step.get("ignore_state")).forEach(x -> drop.add(Json.str(x)));
                        }
                        Map<String, Object> wm = new TreeMap<>(SECRET_NOTHING_NEW.contains(id) ? before : Json.map(wv));
                        if (SECRET_NO_BOOKMARKS.contains(id)) {
                            wm.put("bookmarks", before.get("bookmarks")); // do not reflect the remote bookmark
                        }
                        Map<String, Object> gm = new TreeMap<>(Json.map(gv));
                        drop.forEach(k -> {
                            wm.remove(k);
                            gm.remove(k);
                        });
                        wv = wm;
                        gv = gm;
                    }
                    if (!S08VectorTest.normalize(wv).equals(S08VectorTest.normalize(gv))) {
                        bad.add(tag + key + " 정답 " + wv + " 후보 " + gv);
                    }
                }
                for (String key : new String[] {"unchanged", "rollback", "source_unchanged"}) {
                    if (Boolean.FALSE.equals(got.get(key))) {
                        bad.add(tag + key + " 거짓");
                    }
                }
                if (!wantOk && !ok && "auth".equals(w.get("class")) != "auth".equals(cls)) {
                    bad.add(tag + "실패 종류 정답 " + w.get("class") + " 후보 " + cls);
                }
                if (deny && !flow.isEmpty()) {
                    bad.add(tag + "거절해야 할 주소로 요청을 보냄 " + flow);
                }
                if (w.get("flow") != null) {
                    List<String> wd = squeeze(flowNames(w.get("flow")).stream().filter(DATA_CMDS::contains).toList());
                    List<String> gd = squeeze(flow.stream().filter(DATA_CMDS::contains).toList());
                    if (!wd.equals(gd)) {
                        bad.add(tag + "자료 요청 정답 " + wd + " 후보 " + gd);
                    }
                    if (flow.stream().anyMatch(WRITE_CMDS::contains)) {
                        bad.add(tag + "원격에 쓰기 요청을 보냄");
                    }
                    Object px = serverSpec.get("proxy") == null ? null : Json.map(serverSpec.get("proxy")).get("drop");
                    if (px != null) {
                        Set<String> used = new TreeSet<>(flow);
                        used.removeAll(flowNames(w.get("flow")));
                        List<String> dropped = new ArrayList<>();
                        Json.list(px).forEach(x -> dropped.add(Json.str(x)));
                        used.retainAll(dropped);
                        if (!used.isEmpty()) {
                            bad.add(tag + "광고하지 않은 명령 " + used);
                        }
                    }
                }
            }
        }
        return bad;
    }

    private static List<String> flowNames(Object flow) {
        List<String> out = new ArrayList<>();
        for (Object e : Json.list(flow)) {
            out.add(Json.str(Json.map(e).get("cmd")));
        }
        return out;
    }

    private static List<String> squeeze(List<String> names) {
        List<String> out = new ArrayList<>();
        for (String n : names) {
            if (!(n.equals("lfsbatch") && !out.isEmpty() && out.get(out.size() - 1).equals("lfsbatch"))) {
                out.add(n);
            }
        }
        return out;
    }
}
