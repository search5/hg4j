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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * pushkey 의 모르는 이름공간에서도 {@code prepushkey}, {@code pushkey} 훅이 돌고(사후 HG_RET=0, 답 0), phases 의 old, new 는
 * 파이썬 {@code int()} 처럼 앞뒤 공백, 밑줄, 아주 큰 수를 받는다. 같은 입력을 실제 hg 7.2 의 {@code serve --stdio} 와 이 서버에 보내 답과
 * 훅이 받은 값을 견준다(2026-12-05 관찰).
 */
class PushkeyHooksDifferentialTest {
    private static String frame(String cmd, String... kv) {
        StringBuilder s = new StringBuilder(cmd + "\n");
        for (int i = 0; i < kv.length; i += 2) {
            s.append(kv[i]).append(' ').append(kv[i + 1].length()).append('\n').append(kv[i + 1]);
        }
        return s.toString();
    }

    private static Path repo(Path work, String name) throws Exception {
        Path r = work.resolve(name);
        assertThat(TestHg.run(work, "init", r.toString()).rc()).isZero();
        Files.writeString(r.resolve("a"), "a\n");
        assertThat(TestHg.run(r, "-R", r.toString(), "ci", "-qAm", "c1", "-u", "t", "-d", "1 0").rc()).isZero();
        Files.writeString(r.resolve("a"), "a\nb\n");
        assertThat(TestHg.run(r, "-R", r.toString(), "ci", "-qAm", "c2", "-u", "t", "-d", "2 0").rc()).isZero();
        Files.writeString(r.resolve(".hg/hgrc"), "[phases]\npublish = False\n[hooks]\n"
                + "prepushkey.t = echo \"PRE $HG_NAMESPACE|$HG_KEY|$HG_OLD|$HG_NEW\" >> " + work.resolve(name + ".log") + "\n"
                + "pushkey.t = echo \"POST $HG_NAMESPACE|$HG_KEY|$HG_OLD|$HG_NEW|$HG_RET\" >> " + work.resolve(name + ".log") + "\n");
        return r;
    }

    private static String frames0(byte[] out) {
        String all = new String(out, StandardCharsets.ISO_8859_1);
        int nl = all.indexOf('\n');
        int len = Integer.parseInt(all.substring(0, nl));
        return all.substring(nl + 1, nl + 1 + len);
    }

    @Test
    void unknownNamespacesRunTheHooksAndPhaseIntegersAreReadLikePython() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("pkhooks");
        try {
            Path probe = repo(work, "probe");
            String c2 = TestHg.run(probe, "-R", probe.toString(), "log", "-r", "tip", "-T", "{node}").out().trim();
            Map<String, String> inputs = new LinkedHashMap<>();
            inputs.put("foo", frame("pushkey", "namespace", "foo", "key", "k", "old", "", "new", "v"));
            inputs.put("bookmarks 갈라진 이름", frame("pushkey", "namespace", "bookmarks", "key", "a@b", "old", "", "new", c2));
            inputs.put("namespaces", frame("pushkey", "namespace", "namespaces", "key", "k", "old", "o", "new", "n"));
            inputs.put("phases old 앞 공백", frame("pushkey", "namespace", "phases", "key", c2, "old", " 1", "new", "0"));
            inputs.put("phases new 뒤 공백", frame("pushkey", "namespace", "phases", "key", c2, "old", "1", "new", "0 "));
            inputs.put("phases old 아주 큰 수", frame("pushkey", "namespace", "phases", "key", c2, "old", "99999999999999999999", "new", "0"));
            inputs.put("phases new 아주 큰 수", frame("pushkey", "namespace", "phases", "key", c2, "old", "1", "new", "99999999999999999999"));
            inputs.put("phases 밑줄", frame("pushkey", "namespace", "phases", "key", c2, "old", "1_0", "new", "0"));
            List<String> diffs = new ArrayList<>();
            int n = 0;
            for (Map.Entry<String, String> e : inputs.entrySet()) {
                String a = "real" + n;
                String b = "ours" + n++;
                Path real = repo(work, a);
                Path mine = repo(work, b);
                ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg -R \"$0\" serve --stdio", real.toString());
                pb.environment().put("HGRCPATH", "/dev/null");
                pb.environment().put("HGPLAIN", "1");
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                Process p = pb.start();
                p.getOutputStream().write(e.getValue().getBytes(StandardCharsets.ISO_8859_1));
                p.getOutputStream().close();
                byte[] realOut = p.getInputStream().readAllBytes();
                p.waitFor(60, TimeUnit.SECONDS);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (Hg hg = Hg.open(mine, OpenOptions.defaults())) {
                    HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(
                            new ByteArrayInputStream(e.getValue().getBytes(StandardCharsets.ISO_8859_1)), out, new ByteArrayOutputStream(), false);
                }
                String realLog = Files.exists(work.resolve(a + ".log")) ? Files.readString(work.resolve(a + ".log")).replace(c2, "C2") : "";
                String ourLog = Files.exists(work.resolve(b + ".log")) ? Files.readString(work.resolve(b + ".log")).replace(c2, "C2") : "";
                if (!frames0(realOut).equals(frames0(out.toByteArray()))) {
                    diffs.add(e.getKey() + ": 답 hg=" + frames0(realOut).replace("\n", "\\n") + " 우리=" + frames0(out.toByteArray()).replace("\n", "\\n"));
                }
                if (!realLog.equals(ourLog)) {
                    diffs.add(e.getKey() + ": 훅 hg=" + realLog.replace("\n", "\\n") + " 우리=" + ourLog.replace("\n", "\\n"));
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
