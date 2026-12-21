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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V22(S14 C-17, T-2, D-14): obsolete 개정이 부모나 태그 대상일 때. 감춰진(hidden) 것은 항상 {@code hidden} 으로 거절하고(옵션 없음) 보이는
 * 자손이 있어 감춰지지 않은 obsolete 는 허용한다. 실제 hg 로 obsolete marker 를 만든다(experimental.evolution=createmarkers).
 */
class V22ObsoleteParentTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private static void kind(org.assertj.core.api.ThrowableAssert.ThrowingCallable c, HgErrorKind k) {
        assertThatThrownBy(c).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(k));
    }

    private static FileContent text(String s) {
        return FileContent.of(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void hidden_부모와_태그_대상은_거절하고_보이는_obsolete_는_허용한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22obs");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            String[] n = new String[6];
            for (int i = 0; i < 3; i++) { // c0 - c1 - c2 한 줄
                Files.writeString(dir.resolve("f" + i), "f" + i + "\n");
                hg(dir, "add", "f" + i);
                hg(dir, "commit", "-m", "c" + i, "-u", "t", "-d", "0 0");
                n[i] = hg(dir, "log", "-r", "tip", "-T", "{node}");
            }
            hg(dir, "update", "-q", "-r", n[0]);
            Files.writeString(dir.resolve("g3"), "g3\n"); // c3: c0 위의 곁가지(자손 없음)
            hg(dir, "add", "g3");
            hg(dir, "commit", "-m", "c3", "-u", "t", "-d", "0 0");
            n[3] = hg(dir, "log", "-r", "tip", "-T", "{node}");
            Files.writeString(dir.resolve("g4"), "g4\n"); // c4: c3 를 대신하는 새 개정(c0 위)
            hg(dir, "update", "-q", "-r", n[0]);
            Files.writeString(dir.resolve("h4"), "h4\n");
            hg(dir, "add", "h4");
            hg(dir, "commit", "-m", "c4", "-u", "t", "-d", "0 0");
            n[4] = hg(dir, "log", "-r", "tip", "-T", "{node}");
            Files.writeString(dir.resolve("h5"), "h5\n"); // c5: c1 을 대신하는 새 개정
            hg(dir, "update", "-q", "-r", n[0]);
            Files.writeString(dir.resolve("h5"), "h5\n");
            hg(dir, "add", "h5");
            hg(dir, "commit", "-m", "c5", "-u", "t", "-d", "0 0");
            n[5] = hg(dir, "log", "-r", "tip", "-T", "{node}");
            String ev = "experimental.evolution=createmarkers";
            hg(dir, "--config", ev, "debugobsolete", n[3], n[4]); // c3 -> c4: c3 는 자손이 없어 hidden
            hg(dir, "--config", ev, "debugobsolete", n[1], n[5]); // c1 -> c5: c1 은 보이는 자손 c2 가 있어 보인다
            assertThat(hg(dir, "log", "-T", "{node}\n").lines().toList()).as("hg 의 보이는 개정").contains(n[1], n[2]).doesNotContain(n[3]);

            long before = Files.size(dir.resolve(".hg/store/00changelog.i"));
            try (Hg h = Hg.open(dir, options())) {
                // hidden 부모
                kind(() -> h.commit().setParent(new ParentSpec.Node(NodeId.fromHex(n[3]))).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put("x", text("x"), null)).call(), HgErrorKind.HIDDEN);
                kind(() -> h.commit().setParent(new ParentSpec.Rev(3)).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put("x", text("x"), null)).call(), HgErrorKind.HIDDEN);
                // hidden 태그 대상
                kind(() -> h.tag().setParent(new ParentSpec.Node(NodeId.fromHex(n[2]))).setNames(List.of("t")).setTarget(NodeId.fromHex(n[3]))
                        .setUser(USER).setDate(WHEN).call(), HgErrorKind.HIDDEN);
                assertThat(Files.size(dir.resolve(".hg/store/00changelog.i"))).isEqualTo(before);
                assertThat(Files.exists(dir.resolve(".hg/store/journal"))).isFalse();
                // 보이는 obsolete 부모 위의 커밋, 보이는 obsolete 를 대상으로 한 태그
                NodeId onObsolete = h.commit().setParent(new ParentSpec.Node(NodeId.fromHex(n[1]))).setUser(USER).setMessage("orphan")
                        .setDate(WHEN).addChange(new FileChange.Put("y", text("y"), null)).call().node();
                assertThat(onObsolete).isNotNull();
                NodeId tagged = h.tag().setParent(new ParentSpec.Node(NodeId.fromHex(n[2]))).setNames(List.of("t")).setTarget(NodeId.fromHex(n[1]))
                        .setUser(USER).setDate(WHEN).setForce(true).call().node();
                assertThat(tagged).isNotNull();
            }
            assertThat(TestHg.run(dir, "verify", "-q").rc()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * bookmark 가 가리키는 obsolete, 후계자 여럿(split), 후계자 없는 prune, public 의 obsolete. 받는지 거절하는지는 실제 hg 가
     * 그 개정을 보이는지와 같다.
     */
    @Test
    void marker_모양마다_보이는_개정만_부모로_받는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22obs2");
        try {
            Path dir = Files.createDirectories(work.resolve("r"));
            hg(dir, "init", ".");
            Files.writeString(dir.resolve("base"), "base\n");
            hg(dir, "add", "base");
            hg(dir, "commit", "-m", "base", "-u", "t", "-d", "0 0");
            String base = hg(dir, "log", "-r", "tip", "-T", "{node}");
            java.util.Map<String, String> n = new java.util.LinkedHashMap<>();
            for (String name : List.of("marked", "split", "pruned", "published", "s1", "s2")) {
                hg(dir, "update", "-q", "-r", base);
                Files.writeString(dir.resolve(name), name + "\n");
                hg(dir, "add", name);
                hg(dir, "commit", "-m", name, "-u", "t", "-d", "0 0");
                n.put(name, hg(dir, "log", "-r", "tip", "-T", "{node}"));
            }
            String ev = "experimental.evolution=createmarkers";
            hg(dir, "update", "-q", "-r", base);
            hg(dir, "bookmark", "-r", n.get("marked"), "keep");
            hg(dir, "--config", ev, "debugobsolete", n.get("marked"), n.get("s1"));
            hg(dir, "--config", ev, "debugobsolete", n.get("split"), n.get("s1"), n.get("s2"));
            hg(dir, "--config", ev, "debugobsolete", "--record-parents", n.get("pruned"));
            hg(dir, "phase", "--public", "-r", n.get("published"));
            hg(dir, "--config", ev, "debugobsolete", n.get("published"), n.get("s2"));
            for (var e : n.entrySet()) {
                boolean visible = TestHg.run(dir, "log", "-r", e.getValue(), "-T", "x").rc() == 0;
                assertThat(visible).as("hg: " + e.getKey()).isEqualTo(!List.of("split", "pruned").contains(e.getKey()));
                try (Hg h = Hg.open(dir, options())) {
                    org.assertj.core.api.ThrowableAssert.ThrowingCallable commit = () -> h.commit()
                            .setParent(new ParentSpec.Node(NodeId.fromHex(e.getValue()))).setUser(USER).setMessage("on " + e.getKey())
                            .setDate(WHEN).addChange(new FileChange.Put("child-" + e.getKey(), text("c"), null)).call();
                    if (visible) {
                        org.assertj.core.api.Assertions.assertThatCode(commit).as(e.getKey()).doesNotThrowAnyException();
                    } else {
                        kind(commit, HgErrorKind.HIDDEN);
                    }
                }
            }
            assertThat(TestHg.run(dir, "verify", "-q").rc()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
