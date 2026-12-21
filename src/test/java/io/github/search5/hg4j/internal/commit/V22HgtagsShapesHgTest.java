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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** V22 (R3b2-41 and others): for edge-case shapes of {@code .hgtags} lines, the library's tag command must create the same changeset node as the real hg {@code tag} (identical input gives an identical node), or fail whenever hg fails. Skipped without hg. */
class V22HgtagsShapesHgTest {
    private static final HgUser USER = new HgUser("t");
    private static final OffsetDateTime EPOCH = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private record Scene(String name, String hgtags, List<String> names, int target, boolean force, boolean remove) {}

    private static Stream<Scene> scenes() {
        String z = "0".repeat(40);
        return Stream.of(
                new Scene("node 칸이 빈 줄은 무시된다", " emptynode\n", List.of("emptynode"), 0, false, false),
                new Scene("짧은 node 는 표에 든 이름이다", "ab bb\n", List.of("bb"), 0, false, false),
                new Scene("16진이 아닌 node 칸은 무시된다", "zz nonhex\n", List.of("nonhex"), 0, false, false),
                new Scene("이름 앞의 공백은 뗀다", "{0}  two\n", List.of("two"), 1, true, false),
                new Scene("탭은 구분이 아니다", "{0}\ttab\n", List.of("tab"), 0, false, false),
                new Scene("NUL 만 있는 파일", "\0\0\0\n", List.of("a"), 0, false, false),
                new Scene("대문자 node 는 같은 값이다", "{0U} up\n", List.of("up"), 1, true, false),
                new Scene("40자보다 긴 짝수 node 는 모르는 node 다", "{0}ab long\n", List.of("long"), 0, false, false),
                new Scene("모르는 node 의 이름은 지울 수 있다", "{0}ab long\n", List.of("long"), 0, false, true),
                new Scene("영 node 의 이름은 지울 수 없다", z + " gone\n", List.of("gone"), 0, false, true),
                new Scene("영 node 의 이름은 force 없이 다시 만든다", z + " gone\n", List.of("gone"), 1, false, false),
                new Scene("CR 로 나뉜 줄", "{0} cr\r{1} mid\n", List.of("cr", "mid"), 1, true, false),
                new Scene("CRLF 줄과 끝 개행 없음", "{0} crlf\r\n{0} last", List.of("last"), 1, true, false),
                new Scene("같은 이름이 앞뒤 줄에 있는 파일", "{0} dup\n{1} dup\n{0} dup\n", List.of("dup"), 2, true, false));
    }

    @Test
    void 줄_모양의_가장자리에서_실제_hg_와_같은_node_를_만든다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22shp");
        try {
            int n = 0;
            for (Scene s : scenes().toList()) {
                String label = "[" + s.name() + "] ";
                Path base = work.resolve("s" + n++);
                Path src = base.resolve("src");
                Files.createDirectories(src);
                run(src, "init", ".");
                String[] nodes = new String[3];
                for (int i = 0; i < 3; i++) {
                    Files.writeString(src.resolve("f" + i), "f" + i + "\n");
                    run(src, "add", "f" + i);
                    run(src, "commit", "-m", "c" + i, "-u", "t", "-d", "0 0");
                    nodes[i] = run(src, "log", "-r", "tip", "-T", "{node}").trim();
                }
                String text = s.hgtags();
                for (int i = 0; i < 3; i++) {
                    text = text.replace("{" + i + "U}", nodes[i].toUpperCase(java.util.Locale.ROOT)).replace("{" + i + "}", nodes[i]);
                }
                Files.writeString(src.resolve(".hgtags"), text, StandardCharsets.ISO_8859_1);
                run(src, "add", ".hgtags");
                run(src, "commit", "-m", "tags", "-u", "t", "-d", "0 0");
                String tip = run(src, "log", "-r", "tip", "-T", "{node}").trim();
                Path viaHg = base.resolve("viaHg");
                Path viaLib = base.resolve("viaLib");
                copyTree(src, viaHg);
                copyTree(src, viaLib);

                List<String> tagCmd = new ArrayList<>(List.of("tag"));
                if (s.force()) {
                    tagCmd.add("-f");
                }
                if (s.remove()) {
                    tagCmd.add("--remove");
                } else {
                    tagCmd.addAll(List.of("-r", nodes[s.target()]));
                }
                tagCmd.addAll(List.of("-u", "t", "-d", "0 0", "-m", "m"));
                tagCmd.addAll(s.names());
                TestHg.Out hgOut = TestHg.run(viaHg, tagCmd.toArray(String[]::new));

                try (Hg hg = Hg.open(viaLib, options())) {
                    var cmd = hg.tag().setParent(new ParentSpec.Node(NodeId.fromHex(tip))).setNames(s.names()).setUser(USER)
                            .setDate(EPOCH).setMessage("m").setForce(s.force()).setRemove(s.remove());
                    if (!s.remove()) {
                        cmd.setTarget(NodeId.fromHex(nodes[s.target()]));
                    }
                    if (hgOut.rc() == 0) {
                        String libNode = cmd.call().node().toHex();
                        String hgNode = run(viaHg, "log", "-r", "tip", "-T", "{node}").trim();
                        assertThat(libNode).as(label + "hg 의 .hgtags: " + run(viaHg, "cat", "-r", "tip", ".hgtags")).isEqualTo(hgNode);
                    } else {
                        assertThatThrownBy(cmd::call).as(label + "hg: " + hgOut.out()).isInstanceOf(HgException.class);
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static String run(Path dir, String... args) throws IOException, InterruptedException {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out();
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : s.toList()) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(t);
                } else {
                    Files.copy(p, t);
                }
            }
        }
    }
}
