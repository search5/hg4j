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
package io.github.search5.hg4j.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import vectors.Vectors;

/**
 * Repository builder for the S17 tests. It drives the real {@code hg} as a black box and creates each changeset with a chosen
 * {@code topic} extra and branch, using the {@code xcommit} command from {@code vectors/S17/tools/xext.py}. A revision's name is its
 * commit message, and each commit adds a file {@code f_<name>}.
 */
public final class TopicRepo {
    static final String XEXT = Vectors.dir().resolve("S17/tools/xext.py").toString();
    public final Path dir;
    private final Map<String, String> nodes = new LinkedHashMap<>();

    /** Initializes the repository and creates a single public root revision named {@code r}. */
    public TopicRepo(Path dir) throws Exception {
        this.dir = dir;
        Files.createDirectories(dir);
        hg("init");
        Files.writeString(dir.resolve("r"), "r");
        hg("add", "r");
        nodes.put("r", hg("xcommit", "r"));
        hg("phase", "-p", "-r", ".");
    }

    private TopicRepo(Path dir, Map<String, String> known) {
        this.dir = dir;
        nodes.putAll(known);
    }

    /** Clones {@code from} (a path or a server URL) into {@code target} and returns a new working copy that shares the same revision-name map. */
    public TopicRepo cloneTo(Path target, String from) throws Exception {
        Files.createDirectories(target.getParent());
        TestHg.Out o = run("clone", "-q", from, target.toString());
        assertThat(o.rc()).as(o.out()).isZero();
        return new TopicRepo(target, nodes);
    }

    /** Runs {@code hg}, asserts exit code 0, and returns the trimmed output. */
    public String hg(String... args) throws Exception {
        TestHg.Out o = run(args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
        return o.out().strip();
    }

    /** Runs {@code hg} with the topic and evolution settings enabled and returns the result whatever the exit code. */
    public TestHg.Out run(String... args) throws IOException, InterruptedException {
        List<String> a = new ArrayList<>(List.of("--config", "extensions.xext=" + XEXT, "--config", "experimental.evolution=all"));
        a.addAll(List.of(args));
        return TestHg.run(dir, a.toArray(new String[0]));
    }

    /** Commits a revision named {@code name} on top of the revision named {@code parent}. {@code topic} and {@code branch} may be {@code null} to omit them. Returns the new 40-character node. */
    public String commit(String name, String parent, String topic, String branch) throws Exception {
        hg("update", "-q", "-C", node(parent));
        if (branch != null) {
            hg("branch", "-f", branch);
        }
        Files.writeString(dir.resolve("f_" + name), name);
        hg("add", "f_" + name);
        List<String> a = new ArrayList<>(List.of("xcommit", name));
        if (topic != null) {
            a.add("--xk");
            a.add("topic=" + topic);
        }
        String n = hg(a.toArray(new String[0]));
        nodes.put(name, n);
        return n;
    }

    /** Creates {@code n} draft revisions in one go on top of {@code parent}, named {@code m0..} and carrying topics {@code T0..T(n-1)}. */
    public void many(String parent, int n) throws Exception {
        Path ext = dir.getParent().resolve("xmany.py");
        Files.writeString(ext, String.join("\n",
                "from mercurial import registrar, context",
                "cmdtable={}",
                "command=registrar.command(cmdtable)",
                "@command(b'xmany',[],b'hg xmany PARENT N')",
                "def xmany(ui,repo,parent,n,**opts):",
                "    p1=repo[int(parent)].node()",
                "    with repo.wlock(), repo.lock(), repo.transaction(b'xmany') as tr:",
                "        for i in range(int(n)):",
                "            def fctx(repo, memctx, path, i=i):",
                "                return context.memfilectx(repo,memctx,path,b'x%d'%i)",
                "            mc=context.memctx(repo,(p1,repo.nullid),b'm%d'%i,[b'g%d'%i],fctx,user=b'u',date=b'0 0',extra={b'topic':b'T%d'%i})",
                "            repo.commitctx(mc)",
                ""));
        String rev = hg("log", "-r", node(parent), "-T", "{rev}");
        hg("--config", "extensions.xmany=" + ext, "xmany", rev, Integer.toString(n));
        for (String l : hg("log", "-T", "{desc} {node}\\n", "-r", "desc('re:^m[0-9]+$')").split("\n")) {
            String[] w = l.split(" ");
            nodes.put(w[0], w[1]);
        }
    }

    public String node(String name) {
        return nodes.get(name);
    }

    /** Replaces every 40-character node in {@code text} with its revision name; unknown nodes are shortened to their first 6 characters. */
    public String named(String text) {
        Map<String, String> inv = new LinkedHashMap<>();
        nodes.forEach((k, v) -> inv.put(v, k));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[0-9a-f]{40}").matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, inv.getOrDefault(m.group(), m.group().substring(0, 6)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Marks the named revision obsolete (pruned) without a successor. */
    public void prune(String name) throws Exception {
        hg("debugobsolete", node(name));
    }

    /** Forces the named revision into the secret phase. */
    public void secret(String name) throws Exception {
        hg("phase", "--secret", "--force", "-r", node(name));
    }
}
