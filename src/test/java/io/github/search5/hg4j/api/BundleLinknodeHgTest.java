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

import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S04 E-35a, E-34: manifest 와 파일 개정의 linkrev 가 담지 않는 changeset 을 가리킬 때 bundle 의 linknode 가 담는
 * changeset 인지, 같은 입력의 hg bundle 과 항목(node, 부모, linknode)을 견준다. delta base 는 고르기가 자유라(C-2) 견주지 않는다.
 */
class BundleLinknodeHgTest {

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    /** {@code debugbundle --all} 의 delta 줄(들여쓰기 뒤 node p1 p2 cs deltabase ...)에서 앞 네 칸만 남긴다. */
    private static List<String> entries(Path dir, Path bundle) throws Exception {
        List<String> out = new ArrayList<>();
        String section = "";
        for (String line : hg(dir, "debugbundle", "--all", bundle.toString()).split("\n")) {
            String t = line.strip();
            String[] w = t.split(" ");
            if (w.length >= 5 && w[0].length() == 40 && w[3].length() == 40) {
                out.add(section + " " + w[0] + " " + w[1] + " " + w[2] + " " + w[3]);
            } else if (!t.isEmpty() && !t.startsWith("format:") && w[0].length() != 40) {
                section = t;
            }
        }
        return out;
    }

    @Test
    void 두_가지가_같은_파일_개정을_만들면_linknode_는_담는_changeset_이다(@TempDir Path work) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path dir = Files.createDirectories(work.resolve("r"));
        hg(dir, "init", ".");
        Files.writeString(dir.resolve("base"), "base\n");
        hg(dir, "commit", "-A", "-m", "0", "-u", "t", "-d", "0 0");
        Files.writeString(dir.resolve("same"), "same\n");
        hg(dir, "commit", "-A", "-m", "left", "-u", "t", "-d", "0 0");
        hg(dir, "update", "-q", "-r", "0");
        Files.writeString(dir.resolve("same"), "same\n");
        hg(dir, "commit", "-A", "-m", "right", "-u", "t", "-d", "0 0");
        String base = hg(dir, "log", "-r", "0", "-T", "{node}");
        String right = hg(dir, "log", "-r", "2", "-T", "{node}");
        for (String spec : new String[] {"none-v1", "none-v2"}) {
            Path theirs = work.resolve("hg-" + spec + ".hg");
            hg(dir, "bundle", "-t", spec, "--base", "0", "-r", "2", theirs.toString());
            Path ours = work.resolve("ours-" + spec + ".hg");
            try (Hg h = Hg.open(dir)) {
                h.bundle().setOutput(ours).setSpec(BundleSpec.parse(spec)).setBase(List.of(NodeId.fromHex(base)))
                        .setRevisions(List.of(new RevisionSelector.Any(right))).call();
            }
            List<String> want = entries(dir, theirs);
            assertThat(want).as(spec).hasSize(3).allMatch(e -> e.endsWith(" " + right));
            assertThat(entries(dir, ours)).as(spec).isEqualTo(want);
        }
    }
}
