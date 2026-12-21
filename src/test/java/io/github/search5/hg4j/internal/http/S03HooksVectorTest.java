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
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHookAbortException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.ssh.SshBridge;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Replays the S03 hook reference vectors (S03 section 13): the 114 scenes of {@code vectors/S03/hooks.jsonl.xz} and the 37 scenes of {@code hooks-lock.jsonl.xz}, minus the 3 obsmarker-only scenes, 148 scenes in all.
 * Replay follows the replay convention of the specification: a real hg (standard 7.2) is the client, and the server is our {@code HgHttpServer}
 * (on the minimal test servlet container) or {@code HgSshServer} ({@link SshBridge}); local scenes call unbundle, pull, bookmark and phase of {@code Hg}.
 * The {@code [hooks]} section of the server repository installs the recorder ({@code vectors/S03/hook.py}) for every hook kind. The hook calls the recorder leaves behind (order, environment variables,
 * revisions visible inside the hook, locks, working directory), the client output, the exit status and the final state are compared with the reference. Scenes marked {@code decision} in the reference are
 * records of hg behavior; they are reported but do not count toward pass or fail. To run a single scene, set the environment variable {@code S03H_ONLY=<id prefix>}. The list of failures is written to
 * {@code build/s03-hooks.txt}.
 *
 * <p>Rules covered: the per-hook environment of the S03 8.3 table (its 20 hook rows; the T-2 to T-21 labels there are row numbers, not specification item numbers), H-18, H-20 (HTTP side), H-29, H-30, J-2 (bundle2 bookmark part and pushkey command), S02 C-4
 * (the client lines of a refusal).
 */
@Tag("slow")
@Order(7)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S03HooksVectorTest {
    private static final String HG = S06Scenes.HG;
    /** The hg used as the client (the Rust build can be selected with the environment variable {@code S03H_HG=<hg>}). The hook recorder and state reading always use the standard build. */
    private static final String CLIENT_HG = System.getenv("S03H_HG") != null ? System.getenv("S03H_HG") : HG;
    private static final List<String> EVENTS = List.of("prelistkeys", "listkeys", "preoutgoing", "outgoing", "pretxnopen",
            "prechangegroup", "pretxnchangegroup", "prepushkey", "pushkey", "pretxnclose", "pretxnclose-bookmark", "pretxnclose-phase",
            "pretxncommit", "precommit", "commit", "txnclose", "txnclose-bookmark", "txnclose-phase", "txnabort", "changegroup",
            "incoming", "pretag", "tag", "preupdate", "update");

    /** hg accepts a bookmark move to a node the server does not have, whereas S07 R-114 (D-7) refuses it. The reference final state differs from the rule, so these scenes are excluded from pass or fail. */
    private static final java.util.Set<String> SPEC_DIVERGENT = java.util.Set.of("http-push-bookmark-delete", "ssh-push-bookmark-delete",
            "http-java-bookmark-delete");

    private record Out(int code, String text) {}

    private static Map<String, String> clean(Path home) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/usr/bin:/bin");
        env.put("HGPLAIN", "1");
        env.put("HGRCPATH", "");
        env.put("LC_ALL", "C.UTF-8");
        env.put("LANG", "C.UTF-8");
        env.put("PYTHONDONTWRITEBYTECODE", "1");
        env.put("HOME", home.toString());
        env.put("HGUSER", "t");
        env.put("TZ", "UTC");
        return env;
    }

    /** Runs a real hg (ulimit 4GB, standard input from /dev/null, output streams merged). */
    private static Out run(List<String> argv, Path cwd, Map<String, String> env, int seconds) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "x"));
        cmd.addAll(argv);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        pb.environment().clear();
        pb.environment().putAll(env);
        Path outFile = Files.createTempFile(SafeFiles.root(), "o", ".txt");
        pb.redirectOutput(outFile.toFile());
        Process p = pb.start();
        boolean done = p.waitFor(seconds, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            p.waitFor(10, TimeUnit.SECONDS);
        }
        String text = new String(Files.readAllBytes(outFile), StandardCharsets.UTF_8);
        Files.delete(outFile);
        return new Out(done ? p.exitValue() : -1, text);
    }

    private static Out hg(Path cwd, Map<String, String> env, String... args) throws IOException, InterruptedException {
        List<String> a = new ArrayList<>();
        a.add(HG);
        a.addAll(List.of(args));
        return run(a, cwd, env, 120);
    }

    private static void must(Out o, String what) {
        assertThat(o.code()).as(what + ": " + o.text()).isZero();
    }

    private static void commit(Path repo, Map<String, String> env, String name, String msg, int date, String bookmark) throws Exception {
        if (bookmark != null) {
            must(hg(repo, env, "bookmark", bookmark), "bookmark");
        }
        Files.writeString(repo.resolve(name), msg + "\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        hg(repo, env, "add", name);
        must(hg(repo, env, "commit", "-m", msg, "-u", "t", "-d", date + " 0"), "commit");
    }

    /** server: c0 (old) - c1 (main). client: after cloning, c2 (main moved) and c3 (new feat). behind: only the server's c0. empty: an empty repository. new.hg: the client's c2 and c3. */
    private static Path makeBase(Path root) throws Exception {
        Path base = Files.createDirectories(root.resolve("base"));
        Map<String, String> env = clean(Files.createDirectories(root.resolve("home")));
        Path srv = base.resolve("server");
        Path cli = base.resolve("client");
        must(hg(base, env, "init", "server"), "init");
        commit(srv, env, "a", "c0", 1000, null);
        must(hg(srv, env, "bookmark", "-i", "old"), "bookmark old");
        commit(srv, env, "b", "c1", 1001, "main");
        must(hg(srv, env, "phase", "--public", "-r", "1"), "phase");
        must(hg(base, env, "clone", "-U", "server", "client"), "clone");
        must(hg(cli, env, "update", "main"), "update");
        commit(cli, env, "c", "c2", 1002, null);
        commit(cli, env, "d", "c3", 1003, "feat");
        must(hg(base, env, "clone", "-U", "-r", "0", "server", "behind"), "clone behind");
        must(hg(base, env, "init", "empty"), "init empty");
        must(hg(cli, env, "bundle", "--base", "1", "-r", "tip", base.resolve("new.hg").toString()), "bundle");
        return base;
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (var w = Files.walk(from)) {
            for (Path p : (Iterable<Path>) w::iterator) {
                Path dst = to.resolve(from.relativize(p).toString());
                if (Files.isSymbolicLink(p)) {
                    Files.createSymbolicLink(dst, Files.readSymbolicLink(p));
                } else if (Files.isDirectory(p)) {
                    Files.createDirectories(dst);
                } else {
                    Files.copy(p, dst);
                }
            }
        }
    }

    // ---------------- normalization ----------------
    private static final class Norm {
        final String work;
        final String port;
        final Map<String, String> txn = new LinkedHashMap<>();
        private static final Pattern TXN = Pattern.compile("TXN:[0-9a-f]{40}");

        Norm(String work, String port) {
            this.work = work;
            this.port = port;
        }

        String apply(String s) {
            s = s.replace(work, "$T");
            if (port != null) {
                s = s.replace("127.0.0.1:" + port, "127.0.0.1:$P").replace("localhost:" + port, "localhost:$P");
            }
            Matcher m = TXN.matcher(s);
            StringBuilder b = new StringBuilder();
            while (m.find()) {
                String id = txn.computeIfAbsent(m.group(), k -> "TXN:" + txn.size());
                m.appendReplacement(b, Matcher.quoteReplacement(id));
            }
            m.appendTail(b);
            return b.toString();
        }
    }

    // ---------------- Java hooks ----------------
    private record JavaSpec(HgHooks hooks, List<Object> events) {}

    private static JavaSpec javaHooks(String spec) {
        List<Object> events = java.util.Collections.synchronizedList(new ArrayList<>());
        HgHooks.Builder b = HgHooks.builder();
        if (spec == null || spec.equals("-")) {
            return new JavaSpec(b.build(), events);
        }
        for (String part : spec.split(",")) {
            String[] kv = part.split("=", 2);
            String name = kv[0];
            String mode = kv[1];
            switch (name) {
                case "prePushkey" -> b.onPrePushkey(c -> {
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("hook", "prePushkey");
                    e.put("namespace", c.namespace());
                    e.put("key", c.key());
                    e.put("old", c.oldValue());
                    e.put("new", c.newValue());
                    events.add(e);
                    return verdict(mode);
                });
                case "postPushkey" -> b.onPostPushkey(c -> {
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("hook", "postPushkey");
                    e.put("namespace", c.namespace());
                    e.put("key", c.key());
                    e.put("old", c.oldValue());
                    e.put("new", c.newValue());
                    events.add(e);
                });
                case "preChangegroup" -> b.onPreChangegroup(c -> {
                    events.add(new LinkedHashMap<>(Map.of("hook", "preChangegroup")));
                    return verdict(mode);
                });
                case "postChangegroup" -> b.onPostChangegroup(c -> {
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("hook", "postChangegroup");
                    e.put("nodes", c.nodes().stream().map(Object::toString).toList());
                    e.put("revealedNodes", c.revealedNodes().stream().map(Object::toString).toList());
                    events.add(e);
                });
                default -> throw new IllegalArgumentException(part);
            }
        }
        return new JavaSpec(b.build(), events);
    }

    private static boolean verdict(String mode) {
        if (mode.equals("allow")) {
            return true;
        }
        if (mode.equals("deny")) {
            return false;
        }
        if (mode.startsWith("abort:")) {
            throw new HgHookAbortException(new String(HexFormat.of().parseHex(mode.substring(6)), StandardCharsets.UTF_8));
        }
        throw new IllegalArgumentException(mode);
    }

    // ---------------- scene execution ----------------
    private record Got(List<Out> steps, List<Map<String, Object>> hooks, List<Object> java, Map<String, Object> state) {}

    private static Got runScene(Path base, Path root, int n, Map<String, Object> sc) throws Exception {
        Path work = SafeFiles.newTempDir("s03h" + n + "-");
        try {
            Path real = work.toRealPath();
            work = real;
            copyTree(base, work);
            Path home = Files.createDirectories(work.resolve("home"));
            Map<String, String> env = clean(home);
            for (String r : List.of("client", "behind")) {
                Path rc = work.resolve(r).resolve(".hg/hgrc");
                if (Files.exists(rc)) {
                    Files.writeString(rc, Files.readString(rc).replace(base.toString(), work.toString()));
                }
            }
            Path server = work.resolve(sc.get("server") != null ? Json.str(sc.get("server")) : "server");
            if (sc.get("mkdirs") != null) {
                for (Object d : Json.list(sc.get("mkdirs"))) {
                    Files.createDirectories(server.resolve(Json.str(d)));
                }
            }
            if (sc.get("files") != null) {
                for (Map.Entry<String, Object> e : Json.map(sc.get("files")).entrySet()) {
                    Files.createDirectories(server.resolve(e.getKey()).getParent());
                    Files.writeString(server.resolve(e.getKey()), Json.str(e.getValue()));
                }
            }
            Files.copy(Vectors.file("S03", "hook.py"), work.resolve("hook.py"));
            if (sc.get("prepare") != null) {
                for (Object o : Json.list(sc.get("prepare"))) {
                    List<Object> step = Json.list(o);
                    List<String> a = new ArrayList<>();
                    a.add(HG);
                    for (int i = 1; i < step.size(); i++) {
                        a.add(Json.str(step.get(i)).replace("$T", work.toString()));
                    }
                    must(run(a, work.resolve(Json.str(step.get(0))), env, 120), "prepare " + step);
                }
            }
            List<String> events = EVENTS;
            if (sc.get("events") != null) {
                events = new ArrayList<>();
                for (Object e : Json.list(sc.get("events"))) {
                    events.add(Json.str(e));
                }
            }
            StringBuilder rc = new StringBuilder("[web]\npush_ssl = false\nallow-push = *\n[hooks]\n");
            for (String e : events) {
                rc.append(e).append(" = python3 -I -B ").append(work).append("/hook.py ").append(work).append(' ').append(HG).append('\n');
            }
            if (sc.get("hgrc") != null) {
                rc.append(Json.str(sc.get("hgrc")).replace("$T", work.toString()).replace("$HGBIN", HG));
            }
            Files.writeString(server.resolve(".hg/hgrc"), rc.toString());
            if (sc.get("fail") != null) {
                StringBuilder f = new StringBuilder();
                for (Object o : Json.list(sc.get("fail"))) {
                    List<Object> x = Json.list(o);
                    f.append(Json.str(x.get(0))).append(' ').append(((Number) x.get(1)).intValue()).append('\n');
                }
                Files.writeString(work.resolve("fail"), f.toString());
            }
            Map<String, String> senv = clean(home);
            senv.remove("HGPLAIN");
            senv.put("SSH_CLIENT", "10.1.2.3 1000 22");
            String transport = sc.get("transport") != null ? Json.str(sc.get("transport")) : "http";
            JavaSpec jspec = javaHooks(sc.get("java") == null ? null : Json.str(sc.get("java")));
            HgEnvironment henv = HgEnvironment.builder().environmentVariables(senv)
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
            HgServerPolicy policy = HgServerPolicy.builder().hooks(jspec.hooks()).build();
            List<Out> outs = new ArrayList<>();
            Norm norm;
            try (Hg h = Hg.open(server, OpenOptions.defaults().environment(henv))) {
                MiniContainer http = null;
                SshBridge ssh = null;
                String port = null;
                try {
                    if (transport.equals("http")) {
                        MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(h, policy).enforceWebPermissions(true)
                                .allowAnonymousPush(true).build().service(req, res));
                        http = c;
                        port = Integer.toString(c.port());
                    } else if (transport.equals("ssh")) {
                        ssh = new SshBridge(h, Map.of(), work, true, policy).remoteAddress("10.1.2.3");
                    }
                    norm = new Norm(work.toString(), port);
                    String n1 = hg(work.resolve("client"), env, "log", "--hidden", "-r", "1", "-T", "{node}").text();
                    String n0 = hg(work.resolve("client"), env, "log", "--hidden", "-r", "0", "-T", "{node}").text();
                    for (Object so : Json.list(sc.get("steps"))) {
                        List<Object> step = Json.list(so);
                        String where = Json.str(step.get(0));
                        List<String> argv = new ArrayList<>();
                        for (int i = 1; i < step.size(); i++) {
                            argv.add(Json.str(step.get(i)));
                        }
                        if (where.equals("local")) {
                            outs.add(new Out(local(h, server, env, work, argv) ? 0 : 1, ""));
                            continue;
                        }
                        List<String> extra = new ArrayList<>(List.of("--config", "ui.username=t", "--config", "devel.default-date=2000 0"));
                        String url;
                        if (transport.equals("http")) {
                            url = "http://127.0.0.1:" + port + "/";
                        } else {
                            url = "ssh://x@localhost/repo";
                            extra.addAll(List.of("--config", "ui.ssh=" + ssh.uiSsh()));
                        }
                        List<String> cmd = new ArrayList<>();
                        cmd.add(CLIENT_HG);
                        for (String a : argv) {
                            cmd.add(a.replace("$URL", url).replace("$T", work.toString()).replace("$N1", n1).replace("$N0", n0));
                        }
                        cmd.addAll(extra);
                        Out o = run(cmd, work.resolve(where), env, 120);
                        String text = o.text();
                        if (text.contains("Traceback")) {
                            text = "TRACEBACK";
                        }
                        outs.add(new Out(o.code(), norm.apply(text)));
                    }
                    if (ssh != null) {
                        assertThat(ssh.failures).as("ssh bridge failures").isEmpty();
                    }
                } finally {
                    if (http != null) {
                        http.close();
                    }
                    if (ssh != null) {
                        ssh.close();
                    }
                }
            }
            List<Map<String, Object>> log = new ArrayList<>();
            Path hooksLog = work.resolve("hooks.log");
            if (Files.exists(hooksLog)) {
                for (Object o : Json.parseLines(Files.readString(hooksLog))) {
                    Map<String, Object> e = new LinkedHashMap<>(Json.map(o));
                    Map<String, Object> envm = new TreeMap<>();
                    for (Map.Entry<String, Object> kv : new TreeMap<>(Json.map(e.get("env"))).entrySet()) {
                        envm.put(kv.getKey(), norm.apply(Json.str(kv.getValue())));
                    }
                    e.put("env", envm);
                    e.put("cwd", norm.apply(Json.str(e.get("cwd"))));
                    log.add(e);
                }
            }
            Map<String, String> logEnv = clean(home);
            logEnv.put("HGRCSKIPREPO", "1");
            Out st = hg(server, logEnv, "log", "--hidden", "-r", "all()", "-T", "{rev}:{node|short}:{phase}:{bookmarks}:{obsolete};");
            List<Object> left = new ArrayList<>();
            for (String f : List.of(".hg/wlock", ".hg/store/lock", ".hg/store/journal")) {
                if (Files.exists(server.resolve(f), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    left.add(f);
                }
            }
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("log", st.text());
            state.put("left", left);
            return new Got(outs, log, new ArrayList<>(jspec.events()), state);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static boolean local(Hg h, Path server, Map<String, String> env, Path work, List<String> argv) throws Exception {
        try {
            switch (argv.get(0)) {
                case "unbundle" -> h.unbundle().setSource(Path.of(argv.get(1).replace("$T", work.toString()))).call();
                case "pull" -> h.pull().setSource(argv.get(1).replace("$T", work.toString())).call();
                case "bookmark" -> h.bookmark().setName(argv.get(1)).setTarget(node(h, server, env, argv.get(2))).setForce(true).call();
                case "bookmark-delete" -> h.bookmark().setName(argv.get(1)).setDelete(true).call();
                case "phase" -> h.phase().setRevisions(List.of(node(h, server, env, argv.get(1))))
                        .setPhase(io.github.search5.hg4j.Phase.valueOf(argv.get(2).toUpperCase(java.util.Locale.ROOT)))
                        .setForce(argv.get(3).equals("1")).call();
                default -> throw new IllegalArgumentException(argv.toString());
            }
            return true;
        } catch (io.github.search5.hg4j.errors.HgException e) {
            return false;
        }
    }

    private static io.github.search5.hg4j.NodeId node(Hg h, Path server, Map<String, String> env, String rev) throws Exception {
        Map<String, String> e = new LinkedHashMap<>(env);
        e.put("HGRCSKIPREPO", "1");
        String hex = hg(server, e, "log", "--hidden", "-r", rev, "-T", "{node}").text().trim();
        return io.github.search5.hg4j.NodeId.fromHex(hex);
    }

    // ---------------- comparison ----------------
    private static List<String> clientLines(Out o, Object relaxed) {
        List<String> lines = new ArrayList<>();
        for (String l : o.text().split("\n", -1)) {
            String t = l.replaceAll("in [0-9.]+ seconds \\([^)]*\\)", "in N seconds").replace("prepushkey.zz_java", "prepushkey")
                    .replace("prechangegroup.zz_java", "prechangegroup");
            // the file and byte counts of a stream clone are not compared: the reference counts the cache files hg also sends, while this server sends, per S05 section 18,
            // only the repository files
            t = t.replaceAll("^(remote: )?[0-9]+ files to transfer, [0-9.]+ [A-Za-z]+ of data$", "N files to transfer")
                    .replaceAll("^stream-cloned [0-9]+ files / [0-9.]+ [A-Za-z]+ in N seconds.*$", "stream-cloned");
            lines.add(t);
        }
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        if ("refusal".equals(relaxed)) {
            List<String> keep = new ArrayList<>();
            for (String l : lines) {
                if (l.contains("protected branch") || l.contains("hook failed") || l.contains("abort") || l.contains("rollback")) {
                    keep.add(l);
                }
            }
            keep.sort(null);
            return keep;
        }
        if ("no-remote".equals(relaxed)) {
            lines.removeIf(l -> l.startsWith("remote: "));
        }
        if ("unordered".equals(relaxed)) {
            List<String> lost = List.of("prelistkeys", "listkeys", "preoutgoing", "outgoing", "pretxnopen");
            lines.removeIf(l -> {
                if (!l.startsWith("remote: ")) {
                    return false;
                }
                String last = l.substring(l.lastIndexOf(':') + 1);
                String[] parts = l.split(": ");
                return lost.contains(last) && parts.length > 1 && (parts[1].startsWith("out:") || parts[1].startsWith("err:"));
            });
        }
        if ("unordered".equals(relaxed) || "no-remote".equals(relaxed)) {
            lines.sort(null);
        }
        return lines;
    }

    /**
     * The output lines of {@code prewlock} are not compared. For a write that only changes phases and for unbundle, hg calls only {@code prelock} and calls it once more inside and once after the transaction
     * (B-4), whereas this server calls it once up front on every write (D-21). The call records themselves are compared separately through {@code lockCalls} and {@code stricterLocks}.
     */
    private static void dropPrewlock(List<String> lines) {
        lines.removeIf(l -> l.endsWith("out:prewlock") || l.endsWith("err:prewlock"));
    }

    @SuppressWarnings("unchecked")
    private static List<List<Object>> lockCalls(List<Map<String, Object>> hooks) {
        List<List<Object>> out = new ArrayList<>();
        boolean closed = false;
        for (int i = 0; i < hooks.size(); i++) {
            Map<String, Object> e = hooks.get(i);
            String name = Json.str(e.get("hook"));
            if (name.equals("txnclose")) {
                closed = true;
            }
            List<Object> locks = (List<Object>) e.get("locks");
            if ((name.equals("prewlock") || name.equals("prelock")) && locks.contains("store")) {
                continue;
            }
            if (name.equals("prewlock") && closed && (i + 1 >= hooks.size() || !"prelock".equals(hooks.get(i + 1).get("hook")))) {
                continue;
            }
            out.add(new ArrayList<>(java.util.Arrays.asList(name, e.get("env"), e.get("view"), locks, e.get("cwd"), e.get("plain"))));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<List<Object>> stricterLocks(List<List<Object>> got, List<List<Object>> want) {
        List<List<Object>> out = new ArrayList<>();
        for (int i = 0; i < got.size(); i++) {
            List<Object> e = got.get(i);
            List<Object> w = out.size() < want.size() ? want.get(out.size()) : null;
            if ("prewlock".equals(e.get(0)) && (w == null || !"prewlock".equals(w.get(0))) && i + 1 < got.size()
                    && "prelock".equals(got.get(i + 1).get(0))) {
                continue;
            }
            if (w != null && w.get(0).equals(e.get(0)) && !((List<Object>) w.get(3)).contains("wlock")
                    && ((List<Object>) e.get(3)).contains("wlock")) {
                e = new ArrayList<>(e);
                List<Object> locks = new ArrayList<>((List<Object>) e.get(3));
                locks.remove("wlock");
                e.set(3, locks);
            }
            out.add(e);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<String> compare(Map<String, Object> sc, Got got) {
        Map<String, Object> want = Json.map(sc.get("expect"));
        List<Object> wsteps = Json.list(want.get("steps"));
        List<String> diffs = new ArrayList<>();
        List<Boolean> a = new ArrayList<>();
        List<Boolean> b = new ArrayList<>();
        for (Out o : got.steps()) {
            a.add(o.code() != 0);
        }
        for (Object o : wsteps) {
            b.add(((Number) Json.map(o).get("status")).intValue() != 0);
        }
        if (!a.equals(b)) {
            diffs.add("status " + got.steps().stream().map(Out::code).toList() + " != "
                    + wsteps.stream().map(o -> Json.map(o).get("status")).toList());
        }
        Object relaxed = sc.get("relaxed");
        if (!"all".equals(relaxed)) {
            for (int i = 0; i < Math.min(got.steps().size(), wsteps.size()); i++) {
                Out g = got.steps().get(i);
                Map<String, Object> w = Json.map(wsteps.get(i));
                if (w.get("out") == null || "TRACEBACK".equals(w.get("out"))) {
                    continue; // the reference TRACEBACK comes from the hg client dying during recording (lock-ssh-push), so the output cannot be compared
                }
                List<String> x = clientLines(g, relaxed);
                List<String> y = clientLines(new Out(0, Json.str(w.get("out"))), relaxed);
                dropPrewlock(x);
                dropPrewlock(y);
                if (!x.equals(y)) {
                    int k = 0;
                    while (k < x.size() && k < y.size() && x.get(k).equals(y.get(k))) {
                        k++;
                    }
                    diffs.add("out#" + i + " line " + k + " got " + (k < x.size() ? x.get(k) : "(end)") + " want "
                            + (k < y.size() ? y.get(k) : "(end)"));
                }
            }
        }
        List<List<Object>> wh = lockCalls((List<Map<String, Object>>) (List<?>) Json.list(want.get("hooks")));
        List<List<Object>> gh = stricterLocks(lockCalls(got.hooks()), wh);
        if (!gh.equals(wh)) {
            for (int i = 0; i < Math.max(gh.size(), wh.size()); i++) {
                List<Object> x = i < gh.size() ? gh.get(i) : null;
                List<Object> y = i < wh.size() ? wh.get(i) : null;
                if (x == null || !x.equals(y)) {
                    diffs.add("hook#" + i + " " + hookDiff(x, y));
                    break;
                }
            }
        }
        List<Object> wj = want.get("java") == null ? List.of() : Json.list(want.get("java"));
        List<Object> gj = new ArrayList<>();
        for (Object e : got.java()) {
            Map<String, Object> m = new LinkedHashMap<>(Json.map(e));
            // the reference postChangegroup event has no revealedNodes: skip the comparison when it is empty
            if (m.get("revealedNodes") instanceof List<?> l && l.isEmpty()
                    && wj.stream().noneMatch(w -> Json.map(w).containsKey("revealedNodes"))) {
                m.remove("revealedNodes");
            }
            gj.add(m);
        }
        if (!gj.equals(wj)) {
            diffs.add("java " + gj + " != " + wj);
        }
        if (!got.state().equals(Json.map(want.get("state")))) {
            diffs.add("state " + got.state() + " != " + want.get("state"));
        }
        return diffs;
    }

    @SuppressWarnings("unchecked")
    private static String hookDiff(List<Object> x, List<Object> y) {
        if (x == null || y == null) {
            return "got " + (x == null ? "(none)" : x.get(0)) + " want " + (y == null ? "(none)" : y.get(0));
        }
        if (!x.get(0).equals(y.get(0))) {
            return "got " + x.get(0) + " want " + y.get(0);
        }
        StringBuilder b = new StringBuilder(Json.str(x.get(0))).append(':');
        Map<String, Object> ex = (Map<String, Object>) x.get(1);
        Map<String, Object> ey = (Map<String, Object>) y.get(1);
        for (String k : new java.util.TreeSet<>(java.util.stream.Stream.concat(ex.keySet().stream(), ey.keySet().stream()).toList())) {
            if (!java.util.Objects.equals(ex.get(k), ey.get(k))) {
                b.append(" env.").append(k).append(" got ").append(ex.get(k)).append(" want ").append(ey.get(k)).append(';');
            }
        }
        for (int i = 2; i < x.size(); i++) {
            if (!java.util.Objects.equals(x.get(i), y.get(i))) {
                b.append(" field").append(i).append(" got ").append(x.get(i)).append(" want ").append(y.get(i)).append(';');
            }
        }
        return b.toString();
    }

    @Test
    void hooksScenesMatchTheRecordedHg() throws Exception {
        assumeThat(Files.isExecutable(Path.of(HG))).isTrue();
        String only = System.getenv("S03H_ONLY");
        List<Map<String, Object>> all = new ArrayList<>(Vectors.jsonl("S03", "hooks.jsonl.xz"));
        all.addAll(Vectors.jsonl("S03", "hooks-lock.jsonl.xz"));
        Path root = SafeFiles.newTempDir("s03hb-");
        List<String> failures = new ArrayList<>();
        List<String> decisions = new ArrayList<>();
        int checked = 0;
        try {
            Path base = makeBase(root.toRealPath());
            for (int n = 0; n < all.size(); n++) {
                Map<String, Object> sc = all.get(n);
                String id = Json.str(sc.get("id"));
                if (id.endsWith("obsmarkers-only") || (only != null && java.util.Arrays.stream(only.split(",")).noneMatch(id::startsWith))) {
                    continue;
                }
                List<String> diffs;
                try {
                    diffs = compare(sc, runScene(base, root, n, sc));
                } catch (Throwable t) {
                    diffs = List.of("EXCEPTION " + t);
                }
                if (sc.get("decision") != null || SPEC_DIVERGENT.contains(id)) {
                    if (!diffs.isEmpty()) {
                        decisions.add(id + ": " + String.join("; ", diffs));
                    }
                    continue;
                }
                checked++;
                if (!diffs.isEmpty()) {
                    failures.add(id + ": " + String.join("; ", diffs));
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
        Path report = Path.of("build/s03-hooks.txt");
        Files.createDirectories(report.getParent());
        Files.writeString(report, "checked " + checked + ", failed " + failures.size() + "\n" + String.join("\n\n", failures)
                + "\n\n== decision(합격에 넣지 않음) ==\n" + String.join("\n\n", decisions) + "\n");
        assertThat(failures).as("실패 장면(자세히는 build/s03-hooks.txt)").isEmpty();
    }
}
