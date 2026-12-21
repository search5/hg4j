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
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S11 R-2~R-5: 태그 이름이 개정 번호, node, 접두, 예약 이름과 같은 글일 때와 감춘 개정을 가리키는 태그의 우선순위(hg 7.2 대조). */
class TagPriorityHgTest {

    private static String hg(Path dir, String... args) throws Exception {
        String[] full = new String[args.length + 2];
        full[0] = "--config";
        full[1] = "experimental.evolution.createmarkers=true";
        System.arraycopy(args, 0, full, 2, args.length);
        TestHg.Out o = TestHg.run(dir, full);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private static void commit(Path dir, String name) throws Exception {
        Files.writeString(dir.resolve(name), name + "\n");
        hg(dir, "commit", "-A", "-m", name, "-u", "t", "-d", "0 0");
    }

    private static String node(Path dir, int rev) throws Exception {
        return hg(dir, "--hidden", "log", "-r", Integer.toString(rev), "-T", "{node}");
    }

    private static void compare(Path dir, List<String> probes) throws Exception {
        OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        List<String> diffs = new ArrayList<>();
        try (Hg h = Hg.open(dir, opts)) {
            for (String p : probes) {
                TestHg.Out o = TestHg.run(dir, "log", "--rev=" + p, "-T", "{node}");
                String out = o.out().lines().filter(l -> !l.contains("feature not enabled")).findFirst().orElse("");
                String want = o.rc() == 0 ? out.trim() : "ERR";
                String got;
                try {
                    got = h.resolve().setName(p).call().toHex();
                } catch (HgException x) {
                    got = "ERR";
                }
                if (!want.equals(got)) {
                    diffs.add(p + ": hg " + want + ", 우리 " + got);
                }
            }
        }
        assertThat(diffs).isEmpty();
    }

    @Test
    void 지역_태그와_전역_태그의_우선순위가_hg_와_같다(@TempDir Path dir) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 없음");
        hg(dir, "init", ".");
        for (int i = 0; i < 4; i++) {
            commit(dir, "f" + i);
        }
        hg(dir, "update", "-q", "-r", "1");
        commit(dir, "g");
        String n0 = node(dir, 0);
        String n1 = node(dir, 1);
        String n3 = node(dir, 3);
        List<String> names = List.of(n3.substring(0, 6), "2", n3, "-1", "tip", "null", ".", "99");
        StringBuilder local = new StringBuilder();
        for (String name : names) {
            local.append(n0).append(' ').append(name).append('\n');
        }
        local.append(n3).append(" pinned\n"); // 감출 개정을 가리키는 지역 태그는 그 개정을 보이게 붙든다
        Files.writeString(dir.resolve(".hg/localtags"), local.toString());
        hg(dir, "debugobsolete", "-d", "1 0", n3);
        List<String> probes = new ArrayList<>(names);
        probes.add("pinned");
        compare(dir, probes);

        // 전역 태그: 접두와 같은 이름은 태그가 이기고, 감춘 개정만 가리키는 태그는 없는 이름이라 접두로 넘어간다
        Files.delete(dir.resolve(".hg/localtags"));
        String visibleTag = n1.substring(0, 6);
        String hiddenTag = n1.substring(0, 7);
        Files.writeString(dir.resolve(".hgtags"), n0 + " " + visibleTag + "\n" + n3 + " " + hiddenTag + "\n" + n3 + " gone\n");
        hg(dir, "commit", "-A", "-m", "tags", "-u", "t", "-d", "0 0");
        compare(dir, List.of(visibleTag, hiddenTag, "gone", n3.substring(0, 12), "3"));
    }
}
