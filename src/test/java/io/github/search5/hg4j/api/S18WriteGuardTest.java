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

import static io.github.search5.hg4j.api.S18Support.B;
import static io.github.search5.hg4j.api.S18Support.S;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.RevisionSelector.Rev;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** S18 U4: the target of a write command never accepts a hidden revision, even when the handle's scope includes hidden ones (RT-31, RT-32). */
class S18WriteGuardTest {
    private interface Call {
        void run(Hg h, NodeId hidden, NodeId visible) throws Exception;
    }

    private static String snapshot(Path repo) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Stream<Path> w = Files.walk(repo.resolve(".hg"))) {
            for (Path f : (Iterable<Path>) w.filter(Files::isRegularFile).sorted()::iterator) {
                String rel = repo.relativize(f).toString();
                if (rel.contains("/cache/") || rel.contains("wcache") || rel.endsWith("lock") || rel.contains("undo")) {
                    continue;
                }
                sb.append(rel).append(':').append(java.util.Arrays.hashCode(Files.readAllBytes(f))).append('\n');
            }
        }
        return sb.toString();
    }

    @Test
    void rt31HiddenTargetsAreRefusedEvenInHiddenScope() throws Exception {
        Object[][] calls = {
            {"bookmark", (Call) (h, n2, v) -> h.bookmark().setName("bad").setTarget(n2).call()},
            {"tag", (Call) (h, n2, v) -> h.tag().setParent(new ParentSpec.Node(v)).setNames(List.of("bad")).setTarget(n2).setUser(new HgUser("t <t@x>")).call()},
            {"phase", (Call) (h, n2, v) -> h.phase().setRevisions(List.of(n2)).setPhase(Phase.PUBLIC).call()},
            {"commit", (Call) (h, n2, v) -> h.commit().setParent(new ParentSpec.Node(n2)).setMessage("x").setAllowEmpty(true)
                    .setUser(new HgUser("t <t@x>")).call()},
            {"commit-expected", (Call) (h, n2, v) -> h.commit().setParent(new ParentSpec.Node(n2)).setExpectedParent(n2)
                    .setMessage("x").setAllowEmpty(true).setUser(new HgUser("t <t@x>")).call()},
            {"graft", (Call) (h, n2, v) -> h.graft().setDestination(v).setSources(List.of(n2)).call()},
            {"merge", (Call) (h, n2, v) -> h.merge().setP1(v).setP2(n2).setUser(new HgUser("t <t@x>")).setMessage("m").call()},
            {"squash", (Call) (h, n2, v) -> h.squash().setP1(n2).setP2(v).setUser(new HgUser("t <t@x>")).setMessage("m").call()},
            {"treeMerge", (Call) (h, n2, v) -> h.treeMerge().setOurs(n2).setTheirs(v).call()},
        };
        for (Object[] c : calls) {
            Path root = S18Support.copy("r");
            try {
                Path repo = root.resolve("r");
                try (Hg b = S18Support.open(root, "r", B)) {
                    NodeId n2 = S18Support.node(b, 2);
                    NodeId n1 = S18Support.node(b, 1);
                    String before = snapshot(repo);
                    assertThatThrownBy(() -> ((Call) c[1]).run(b, n2, n1)).as((String) c[0])
                            .isInstanceOfSatisfying(HgLookupException.class, e -> {
                                assertThat(e.kind()).as(c[0] + ": " + e.getMessage()).isEqualTo(HgErrorKind.HIDDEN);
                                assertThat(e.getMessage()).contains("was rewritten as: 10e61f881bf7");
                            });
                    assertThat(snapshot(repo)).as((String) c[0]).isEqualTo(before);
                }
            } finally {
                S18Support.delete(root);
            }
        }
    }

    @Test
    void rt32VisibleWritesMatchSecretHandle() throws Exception {
        String[] outcome = new String[2];
        for (int i = 0; i < 2; i++) {
            Path root = S18Support.copy("r");
            try (Hg h = S18Support.open(root, "r", i == 0 ? S : B)) {
                NodeId n1 = S18Support.node(h.includingSecretAndHidden(), 1);
                var res = h.commit().setParent(new ParentSpec.Node(n1)).setMessage("x").setAllowEmpty(true).setUser(new HgUser("t <t@x>"))
                        .setDate(java.time.OffsetDateTime.parse("2026-01-01T00:00:00Z")).call();
                var ph = h.phase().setRevisions(List.of(res.node())).setPhase(Phase.SECRET).setForce(true).call();
                outcome[i] = res.node().toHex() + " " + ph;
                assertThat(h.resolve().setSelector(new Rev(-1)).call()).isNotNull();
            } finally {
                S18Support.delete(root);
            }
        }
        assertThat(outcome[1]).isEqualTo(outcome[0]);
    }
}
