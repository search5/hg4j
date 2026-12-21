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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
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

/**
 * V22: 지역 태그({@code .hg/localtags})와 전역 태그가 같은 이름일 때의 앞 줄 값과 존재 검사(S14 6.4 의 "정답 없음" 항목). 같은 저장소 사본에서
 * 실제 hg(블랙박스)의 {@code tag} 와 이 라이브러리의 태그가 같은 changeset node 를 만들거나 둘 다 거절해야 한다. 관찰(2026-12-04, 표준판과
 * Rust 판): hg 는 지역 파일을 전역 표 뒤에 파일 하나를 더 합치듯 얹는다.
 */
class V22TagLocalOverlayHgTest {
    private static final HgUser USER = new HgUser("t");
    private static final OffsetDateTime EPOCH = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** 장면: 개정 0~3 을 만든 뒤 {@code setup} 의 hg 명령을 차례로 실행하고, {@code local} 을 {@code .hg/localtags} 로 둔다({n} 은 개정 n 의 node). */
    private record Scene(String name, List<List<String>> setup, String local, List<String> names, int target, boolean force, boolean remove,
            HgErrorKind refused) {}

    private static List<String> a(String... args) {
        return List.of(args);
    }

    private static Stream<Scene> scenes() {
        List<List<String>> g0 = List.of(a("tag", "-r", "0", "v1"));
        List<List<String>> g012 = List.of(a("tag", "-r", "0", "v1"), a("tag", "-f", "-r", "1", "v1"), a("tag", "-f", "-r", "2", "v1"));
        return Stream.of(
                new Scene("지역 값이 앞 줄이 된다", g0, "{0} v1\n{1} v1\n", List.of("v1"), 2, true, false, null),
                new Scene("전역이 지역 값을 지나쳐 움직인 뒤", g012, "{0} v1\n{1} v1\n", List.of("v1"), 3, true, false, null),
                new Scene("지역 파일에 지난 값이 없는 지역 값", g012, "{1} v1\n", List.of("v1"), 3, true, false, null),
                new Scene("없는 node 의 지역 태그는 없는 이름", g0, "1111111111111111111111111111111111111111 ghost\n", List.of("ghost"), 0, false, false, null),
                new Scene("영 node 의 지역 태그는 표에 있는 이름", g0, "0000000000000000000000000000000000000000 zz\n", List.of("zz"), 0, false, false, null),
                new Scene("지역 값이 이긴 이름은 force 없이 만들 수 없다", g0, "{0} v1\n{1} v1\n", List.of("v1"), 2, false, false, HgErrorKind.TAGEXISTS),
                new Scene("지역 값이 이긴 이름은 지울 수 없다", g0, "{0} v1\n{1} v1\n", List.of("v1"), 0, false, true, HgErrorKind.TAGMISSING),
                new Scene("같은 값이면 지역이 이겨 지울 수 없다", g0, "{0} v1\n", List.of("v1"), 0, false, true, HgErrorKind.TAGMISSING),
                new Scene("전역이 이긴 이름은 지역 파일이 있어도 지울 수 있다", g012, "{1} v1\n", List.of("v1"), 0, false, true, null),
                new Scene("지역에만 있는 이름은 force 로 만들 때 지역 값이 앞 줄", List.of(), "{1} mine\n", List.of("mine"), 2, true, false, null));
    }

    @Test
    void 지역과_전역이_같은_이름일_때_실제_hg_와_같은_node_를_만든다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22loc");
        try {
            int n = 0;
            for (Scene s : scenes().toList()) {
                String label = "[" + s.name() + "] ";
                Path base = work.resolve("s" + n++);
                Files.createDirectories(base);
                Path src = base.resolve("src");
                Files.createDirectories(src);
                run(src, "init", ".");
                String[] nodes = new String[4];
                for (int i = 0; i < 4; i++) {
                    Files.writeString(src.resolve("f" + i), "f" + i + "\n");
                    run(src, "add", "f" + i);
                    run(src, "commit", "-m", "c" + i, "-u", "t", "-d", "0 0");
                    nodes[i] = run(src, "log", "-r", "tip", "-T", "{node}").trim();
                }
                for (List<String> cmd : s.setup()) {
                    List<String> full = new ArrayList<>(cmd);
                    full.addAll(List.of("-u", "t", "-d", "0 0", "-m", "setup"));
                    run(src, full.toArray(String[]::new));
                }
                String local = s.local();
                for (int i = 0; i < 4; i++) {
                    local = local.replace("{" + i + "}", nodes[i]);
                }
                Files.writeString(src.resolve(".hg/localtags"), local, StandardCharsets.ISO_8859_1);
                String tip = run(src, "log", "-r", "tip", "-T", "{node}").trim();
                Path viaHg = base.resolve("viaHg");
                Path viaLib = base.resolve("viaLib");
                copyTree(src, viaHg);
                copyTree(src, viaLib);

                // 실제 hg
                run(viaHg, "update", "-q", "-r", tip);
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
                assertThat(hgOut.rc() == 0).as(label + "hg: " + hgOut.out()).isEqualTo(s.refused() == null);

                // 이 라이브러리
                try (Hg hg = Hg.open(viaLib, options())) {
                    var cmd = hg.tag().setParent(new ParentSpec.Node(NodeId.fromHex(tip))).setNames(s.names()).setUser(USER)
                            .setDate(EPOCH).setMessage("m").setForce(s.force()).setRemove(s.remove());
                    if (!s.remove()) {
                        cmd.setTarget(NodeId.fromHex(nodes[s.target()]));
                    }
                    if (s.refused() == null) {
                        String libNode = cmd.call().node().toHex();
                        String hgNode = run(viaHg, "log", "-r", "tip", "-T", "{node}").trim();
                        assertThat(libNode).as(label + ".hgtags: " + run(viaHg, "cat", "-r", "tip", ".hgtags")).isEqualTo(hgNode);
                    } else {
                        try {
                            cmd.call();
                            throw new AssertionError(label + "거절되어야 한다");
                        } catch (HgRejectedException | HgLookupException e) {
                            assertThat(e.kind()).as(label).isEqualTo(s.refused());
                        }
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

    /** 같은 장면의 {@code tags} 목록(이름, 개정, local 표시)이 실제 hg 의 {@code tags -v} 와 같다(S11 T-8 과 지역 태그 얹기). */
    @Test
    void 지역_태그를_얹은_목록이_실제_hg_와_같다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22loc");
        try {
            int n = 0;
            for (Scene s : scenes().toList()) {
                Path src = work.resolve("t" + n++);
                Files.createDirectories(src);
                run(src, "init", ".");
                String[] nodes = new String[4];
                for (int i = 0; i < 4; i++) {
                    Files.writeString(src.resolve("f" + i), "f" + i + "\n");
                    run(src, "add", "f" + i);
                    run(src, "commit", "-m", "c" + i, "-u", "t", "-d", "0 0");
                    nodes[i] = run(src, "log", "-r", "tip", "-T", "{node}").trim();
                }
                for (List<String> cmd : s.setup()) {
                    List<String> full = new ArrayList<>(cmd);
                    full.addAll(List.of("-u", "t", "-d", "0 0", "-m", "setup"));
                    run(src, full.toArray(String[]::new));
                }
                String local = s.local();
                for (int i = 0; i < 4; i++) {
                    local = local.replace("{" + i + "}", nodes[i]);
                }
                Files.writeString(src.resolve(".hg/localtags"), local, StandardCharsets.ISO_8859_1);
                List<String> expected = new ArrayList<>();
                for (String line : run(src, "tags", "-v").split("\n")) {
                    String[] f = line.trim().split("\\s+");
                    if (f.length >= 2 && !f[0].equals("tip")) {
                        expected.add(f[0] + " " + f[1].substring(f[1].indexOf(':') + 1) + (line.endsWith(" local") ? " local" : ""));
                    }
                }
                List<String> actual = new ArrayList<>();
                try (Hg hg = Hg.open(src, options())) {
                    for (var t : hg.tags().call()) {
                        if (!t.name().equals("tip")) {
                            actual.add(t.name() + " " + t.node().toHex().substring(0, 12) + (t.local() ? " local" : ""));
                        }
                    }
                }
                assertThat(actual).as("[" + s.name() + "]").containsExactlyInAnyOrderElementsOf(expected);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
