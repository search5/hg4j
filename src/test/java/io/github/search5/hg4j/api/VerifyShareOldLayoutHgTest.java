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
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.verify.VerifyProblem;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * For a damaged repository in a share and in the legacy layout (no store, no fncache, no dotencode), the {@code verify} result points
 * at the same targets as real hg 7.2, and neither the layout nor share changes the report (S15 V-8c; revision numbers and message text
 * are derived indicators and are not compared with hg).
 */
class VerifyShareOldLayoutHgTest {
    private static final List<String> LAYOUTS = List.of("default", "share", "nostore", "nofncache", "nodotencode");
    private static final List<String> DAMAGES = List.of("none", "delete", "flip", "truncate");

    private static Path build(Path work, String layout) throws Exception {
        Path repo = work.resolve("r");
        List<String> init = new ArrayList<>(List.of("init"));
        switch (layout) {
            case "nostore" -> init.addAll(List.of("--config", "format.usestore=false"));
            case "nofncache" -> init.addAll(List.of("--config", "format.usefncache=false"));
            case "nodotencode" -> init.addAll(List.of("--config", "format.dotencode=false"));
            default -> { }
        }
        init.addAll(List.of("--config", "format.use-persistent-nodemap=false", repo.toString()));
        assertThat(TestHg.run(work, init.toArray(String[]::new)).rc()).isZero();
        for (int i = 0; i < 3; i++) {
            Files.writeString(repo.resolve("Foo"), "line " + i + "\n".repeat(3));
            Files.writeString(repo.resolve(".dot"), "dot " + i + "\n");
            assertThat(TestHg.run(repo, "commit", "-qAm", "c" + i, "-u", "t", "-d", i + " 0").rc()).isZero();
        }
        return repo;
    }

    private static Path filelog(Path repo) throws Exception {
        try (Stream<Path> s = Files.walk(repo.resolve(".hg"))) {
            return s.filter(p -> p.getFileName().toString().matches("(_foo|Foo)\\.i")).findFirst().orElseThrow();
        }
    }

    private static void damage(Path index, String how) throws Exception {
        byte[] b = Files.readAllBytes(index);
        switch (how) {
            case "delete" -> Files.delete(index);
            case "flip" -> {
                int second = 64 + ByteBuffer.wrap(b).getInt(8);
                b[second + 64 + ByteBuffer.wrap(b).getInt(second + 8) - 1] ^= 1;
                Files.write(index, b);
            }
            case "truncate" -> Files.write(index, java.util.Arrays.copyOf(b, b.length - 3));
            default -> { }
        }
    }

    private static List<String> hgProblems(String out) {
        List<String> l = new ArrayList<>();
        Matcher m = Pattern.compile("^ (?!warning)(.+?)@(\\d+|\\?): ", Pattern.MULTILINE).matcher(out);
        while (m.find()) {
            l.add(m.group(1) + "@" + m.group(2));
        }
        return l.stream().distinct().sorted().toList();
    }

    private static List<String> targets(List<String> places) {
        return places.stream().map(p -> p.substring(0, p.lastIndexOf('@'))).distinct().toList();
    }

    @Test
    void damagedSharedAndOldLayoutRepositoriesReportTheSamePlacesAsHg() throws Exception {
        assumeTrue(TestHg.available());
        List<String> diffs = new ArrayList<>();
        Map<String, List<String>> byDefault = new java.util.HashMap<>();
        for (String layout : LAYOUTS) {
            for (String how : DAMAGES) {
                Path work = SafeFiles.newTempDir("vsh");
                try {
                    Path repo = build(work, layout);
                    damage(filelog(repo), how);
                    Path at = repo;
                    if (layout.equals("share")) {
                        at = work.resolve("s");
                        assertThat(TestHg.run(work, "--config", "extensions.share=", "share", "-U", repo.toString(), at.toString()).rc())
                                .isZero();
                    }
                    var theirs = TestHg.run(at, "verify");
                    List<String> hg = hgProblems(theirs.out());
                    List<String> ours;
                    boolean oursFailed;
                    try (Hg h = Hg.open(at, OpenOptions.defaults().environment(HgEnvironment.builder()
                            .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()))) {
                        var r = h.verify().call();
                        oursFailed = r.problems().stream().anyMatch(p -> p.severity().name().equals("ERROR"));
                        ours = r.problems().stream().filter(p -> p.severity().name().equals("ERROR"))
                                .map((VerifyProblem p) -> p.target() + "@" + (p.revision() == null ? "?" : p.revision())).distinct()
                                .sorted().toList();
                    }
                    if (layout.equals("default")) {
                        byDefault.put(how, ours);
                    }
                    assertThat(ours).as(layout + "/" + how + " 는 기본 배치와 같다").isEqualTo(byDefault.get(how));
                    if ((theirs.rc() != 0) != oursFailed || !targets(hg).equals(targets(ours))) {
                        diffs.add(layout + "/" + how + ": rc=" + theirs.rc() + " hg=" + hg + " ours=" + ours + "\n" + theirs.out());
                    }
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
        assertThat(diffs).isEmpty();
    }
}
