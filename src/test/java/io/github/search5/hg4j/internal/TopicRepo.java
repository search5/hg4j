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
 * S17 시험용 저장소 도구: 실제 hg 를 블랙박스로 써서 changeset 마다 {@code topic} extra 와 branch 를 정해 만든다
 * ({@code vectors/S17/tools/xext.py} 의 {@code xcommit} 확장을 불러서 쓴다). 개정 이름은 커밋 글이며 파일 {@code f_<이름>} 을 더한다.
 */
public final class TopicRepo {
    static final String XEXT = Vectors.dir().resolve("S17/tools/xext.py").toString();
    public final Path dir;
    private final Map<String, String> nodes = new LinkedHashMap<>();

    /** 저장소를 만들고 public 뿌리 {@code r} 하나를 둔다. */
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

    /** {@code from} 을 복제해(서버 주소도 됨) 같은 개정 이름을 쓰는 새 작업 사본을 만든다. */
    public TopicRepo cloneTo(Path target, String from) throws Exception {
        Files.createDirectories(target.getParent());
        TestHg.Out o = run("clone", "-q", from, target.toString());
        assertThat(o.rc()).as(o.out()).isZero();
        return new TopicRepo(target, nodes);
    }

    /** hg 를 실행하고 종료 코드가 0 임을 확인해 출력을 돌려준다. */
    public String hg(String... args) throws Exception {
        TestHg.Out o = run(args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
        return o.out().strip();
    }

    /** 종료 코드를 가리지 않고 실행한다. */
    public TestHg.Out run(String... args) throws IOException, InterruptedException {
        List<String> a = new ArrayList<>(List.of("--config", "extensions.xext=" + XEXT, "--config", "experimental.evolution=all"));
        a.addAll(List.of(args));
        return TestHg.run(dir, a.toArray(new String[0]));
    }

    /** 부모 {@code parent}(이름) 위에 개정을 만든다. topic, branch 는 없으면 {@code null}. 만든 node(40자)를 돌려준다. */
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

    /** {@code parent} 위에 topic {@code T0..T(n-1)} 를 가진 draft 개정 n 개를 한꺼번에 만든다(이름 {@code m0..}). */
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

    /** 40자 node 를 모두 이름으로 바꾼다(모르는 것은 앞 6자). */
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

    /** 개정을 prune(숨김) 한다. */
    public void prune(String name) throws Exception {
        hg("debugobsolete", node(name));
    }

    /** 개정을 secret 으로 만든다. */
    public void secret(String name) throws Exception {
        hg("phase", "--secret", "--force", "-r", node(name));
    }
}
