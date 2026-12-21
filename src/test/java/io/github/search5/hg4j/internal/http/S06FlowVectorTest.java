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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.ssh.SshBridge;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;

/**
 * S06 reference {@code flows}, 20 flows with 102 steps: a real hg client (standard 7.2, and Rust 7.2.4 if present) connects to our server over HTTP (minimal test servlet container) and
 * SSH ({@code ui.ssh} wrapper script) and performs clone, pull and push. The comparison covers the set of client output lines (order ignored) and the exit status;
 * {@code decision} flows are checked only for zero or non-zero exit and for required text, {@code unchanged} means {@code .hg} is unchanged, and {@code final} compares changesets, phases and
 * bookmarks. To run a single flow, set the environment variable {@code S06_FLOW=<part of the name>}.
 */
@Order(6)
@Tag("slow") // a class whose reference replay takes minutes; the slowTest task collects such classes
class S06FlowVectorTest {
    @Test
    void flows() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Map<String, Object> root = S06Scenes.expected();
        RepoBundle repos = S06Scenes.repos();
        String only = System.getenv("S06_FLOW");
        List<String> clients = new ArrayList<>(List.of(S06Scenes.HG));
        if (Files.isExecutable(Path.of(S06Scenes.HG_RUST))) {
            clients.add(S06Scenes.HG_RUST);
        }
        List<String> failures = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        int total = 0;
        for (Object o : Json.list(root.get("flows"))) {
            Map<String, Object> f = Json.map(o);
            String name = Json.str(f.get("name"));
            if (only != null && !name.contains(only)) {
                continue;
            }
            boolean ssh = Json.str(f.get("transport")).equals("ssh");
            for (int variant = 0; variant < (ssh ? 2 : 1); variant++) {
                boolean withErr = variant == 1;
            for (String client : clients) {
                String tag = name + (client.equals(S06Scenes.HG) ? " [std]" : " [rust]") + (ssh ? (withErr ? " [err]" : " [no-err]") : "");
                Path repo = S06Scenes.unpack(f, repos);
                Path work = repo.getParent();
                try {
                    String before = Boolean.TRUE.equals(f.get("unchanged")) ? S06Scenes.stateHash(repo) : null;
                    List<Result> got;
                    try (Hg hg = Hg.open(repo)) {
                        got = serveAndRun(hg, f, work, client, withErr);
                    }
                    List<Object> want = Json.list(f.get("expect"));
                    boolean decision = Json.str(f.get("src")).equals("decision");
                    for (int i = 0; i < Math.min(want.size(), got.size()); i++) {
                        total++;
                        Map<String, Object> w = Json.map(want.get(i));
                        Result g = got.get(i);
                        String detail = null;
                        List<String> lines = new ArrayList<>(g.out());
                        lines.addAll(g.err());
                        if (!decision) {
                            List<String> wl = new ArrayList<>();
                            boolean noRemote = tag.startsWith("oldclient-bundle1.ssh") && tag.contains("[no-err]") && i == 4;
                            Json.list(w.get("out")).forEach(x -> wl.add(Json.str(x)));
                            Json.list(w.get("err")).forEach(x -> wl.add(Json.str(x)));
                            if (noRemote) {
                                // known difference (the SSH candidate of specification section 11 has no error channel): in a real hg the server output of a bundle1 push ("remote: ...") goes
                                // to standard error only, so on a connection without an error channel it cannot reach the client. Connections that do have an error channel behave the same.
                                wl.removeIf(x -> x.startsWith("remote: "));
                            }
                            List<String> a = new ArrayList<>(lines);
                            Collections.sort(a);
                            Collections.sort(wl);
                            if (g.code() != Json.num(w.get("code")) || !a.equals(wl)) {
                                detail = "want " + Json.num(w.get("code")) + " " + wl + " got " + g.code() + " " + lines;
                            }
                        } else {
                            String text = String.join("\n", lines);
                            boolean zero = g.code() == 0;
                            if (zero != (Json.num(w.get("code")) == 0)) {
                                detail = "want code " + Json.num(w.get("code")) + " has " + w.get("has") + " got " + g.code() + " " + clip(text);
                            } else {
                                for (Object h : Json.list(w.get("has"))) {
                                    if (!text.contains(Json.str(h))) {
                                        detail = "want text " + Json.str(h) + " got " + g.code() + " " + clip(text);
                                    }
                                }
                                if (detail == null && g.code() != Json.num(w.get("code"))) {
                                    notes.add(tag + "#" + i + " exit " + g.code() + " (참고값 " + Json.num(w.get("code")) + ")");
                                }
                            }
                        }
                        if (detail != null) {
                            failures.add(tag + "#" + i + " " + g.step() + " : " + detail);
                        }
                    }
                    if (got.size() < want.size()) {
                        failures.add(tag + " : 단계가 모자람 " + got.size() + "/" + want.size());
                    }
                    if (before != null) {
                        total++;
                        if (!before.equals(S06Scenes.stateHash(repo))) {
                            failures.add(tag + " (저장소 불변) : repository changed");
                        }
                    }
                    if (f.get("final") != null) {
                        total++;
                        String now = S06Scenes.stateText(work, repo);
                        if (!now.equals(Json.str(f.get("final")))) {
                            failures.add(tag + " (끝 상태) : want " + Json.str(f.get("final")) + " got " + now);
                        }
                    }
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
            }
        }
        System.out.println("S06 흐름: " + total + "건, 실패 " + failures.size() + ", 클라이언트 " + clients.size() + "개 " + notes);
        assertThat(failures).as("실패 %d/%d\n%s", failures.size(), total, String.join("\n", failures.stream().limit(25).toList())).isEmpty();
    }

    private static String clip(String s) {
        return s.length() > 400 ? s.substring(0, 400) : s;
    }

    record Result(List<String> step, int code, List<String> out, List<String> err) {}

    private List<Result> serveAndRun(Hg hg, Map<String, Object> f, Path work, String client, boolean withErr) throws Exception {
        Map<String, Object> opts = Json.map(f.get("opts"));
        boolean http = Json.str(f.get("transport")).equals("http");
        List<String> extra = new ArrayList<>();
        String url;
        AutoCloseable server;
        if (http) {
            MiniContainer c = new MiniContainer(S06HttpVectorTest.servletFor(hg, opts));
            url = "http://127.0.0.1:" + c.port() + "/" + (opts.get("base") == null ? "" : Json.str(opts.get("base")));
            server = c;
        } else {
            SshBridge b = new SshBridge(hg, opts, work, withErr);
            url = "ssh://u@h/repo";
            extra.addAll(List.of("--config", "ui.ssh=" + b.uiSsh(), "--config", "ui.remotecmd=hg"));
            server = b;
        }
        try {
            return runFlow(f, url, extra, work, client);
        } finally {
            if (server instanceof SshBridge b && System.getenv("S06_DUMP") != null) {
                b.transcripts.forEach(t -> System.out.println("SSH 세션\n" + (t.length() > 3000 ? t.substring(0, 3000) + "..." : t)));
            }
            server.close();
        }
    }

    private List<Result> runFlow(Map<String, Object> flow, String url, List<String> extraCfg, Path work, String client) throws Exception {
        Path d = Files.createTempDirectory(work, "flow");
        Path local = d.resolve("local");
        List<String> cfg = new ArrayList<>(List.of("--config", "format.use-persistent-nodemap=false", "--config",
                "storage.revlog.persistent-nodemap.slow-path=allow"));
        cfg.addAll(extraCfg);
        for (Object c : Json.list(flow.get("client_cfg"))) {
            cfg.add(Json.str(c));
        }
        List<Result> results = new ArrayList<>();
        for (Object so : Json.list(flow.get("steps"))) {
            List<String> step = new ArrayList<>();
            Json.list(so).forEach(x -> step.add(Json.str(x)));
            List<String> args = new ArrayList<>(cfg);
            Path cwd = null;
            if (step.get(0).equals("commit")) {
                Files.writeString(local.resolve(step.get(1)), step.get(1) + "\n", StandardCharsets.UTF_8);
                args.addAll(List.of("-R", local.toString(), "commit", "-Am", step.get(1), "-d", "0 0", "-q"));
                cwd = local;
            } else if (step.get(0).equals("local")) {
                args.addAll(List.of("-R", local.toString()));
                args.addAll(step.subList(1, step.size()));
            } else {
                List<String> a = new ArrayList<>();
                for (String s : step) {
                    a.add(s.replace("{url}", url).replace("{local}", local.toString()));
                }
                if (!a.get(0).equals("clone") && !a.get(0).equals("identify")) {
                    args.addAll(List.of("-R", local.toString()));
                }
                args.addAll(a);
            }
            S06Scenes.Run r = S06Scenes.hg(client, work, cwd, args, 180);
            String err = r.err().contains("Traceback") ? "(traceback)" : r.err();
            results.add(new Result(step, r.code(), lines(r.out(), url, local, d), lines(err, url, local, d)));
        }
        return results;
    }

    private static List<String> lines(String text, String url, Path local, Path dir) {
        String t = text.replace(url, "URL").replace(local.toString(), "LOCAL").replace(dir.toString(), "DIR");
        List<String> out = new ArrayList<>();
        if (t.isEmpty()) {
            return out;
        }
        for (String l : t.split("\r?\n")) {
            if (l.contains("bytes") && (l.contains("transferred") || l.contains("to transfer") || l.contains("KB"))) {
                continue;
            }
            if (l.startsWith("transferred ") || l.startsWith("stream-cloned ") || l.startsWith("updating the branch cache")
                    || l.contains(" files to transfer")) {
                continue;
            }
            out.add(l.stripTrailing());
        }
        return out;
    }
}
