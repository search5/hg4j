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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.FileStatus;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S11 H-7, H-8, D-21: 서로 다른 저장소(fork)의 두 changeset 의 status 는 "두 저장소의 changeset 을 한 이력에 모은 뒤의
 * {@code hg status -C --rev A --rev B}" 와 같다. 정답 저장소 {@code dffork-x}, {@code dffork-y}, {@code dffork-u}(서로 관계없는 이력)로
 * 개정 쌍마다 실제 hg(블랙박스)가 모은 사본에서 낸 것과 견준다. 각 쪽은 그 핸들의 범위로 푼다(V-6).
 */
class S11StatusOtherRepositoryTest {
    private static List<String> nodes(Path repo) throws Exception {
        TestHg.Out o = TestHg.run(repo, "log", "-T", "{node}\n");
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out().lines().toList();
    }

    /** hg 의 {@code status -C} 글을 {@code <상태> <경로> <원본 또는 빈>} 한 줄씩의 집합으로. */
    private static TreeSet<String> parse(String out) {
        TreeSet<String> s = new TreeSet<>();
        String[] lines = out.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].isEmpty()) {
                continue;
            }
            String main = lines[i];
            String src = "";
            if (i + 1 < lines.length && lines[i + 1].startsWith("  ")) {
                src = lines[i + 1].substring(2);
                i++;
            }
            s.add(main.charAt(0) + " " + main.substring(2) + " <- " + src);
        }
        return s;
    }

    private static TreeSet<String> ours(Hg a, NodeId from, Hg b, NodeId to) throws Exception {
        TreeSet<String> s = new TreeSet<>();
        try (var cur = a.status().setFrom(from).setTo(to).setOtherRepository(b).call()) {
            for (FileStatus f : cur) {
                char k = switch (f.status()) {
                    case ADDED -> 'A';
                    case MODIFIED -> 'M';
                    case REMOVED -> 'R';
                };
                s.add(k + " " + f.path() + " <- " + (f.copySource() == null ? "" : f.copySource()));
            }
        }
        return s;
    }

    @Test
    void statusBetweenRepositoriesEqualsPooledHgStatus() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        var bundle = Vectors.bundle("S11", "diff-repos.tar.xz");
        Path root = bundle.freshCopy("dffork-x", "dffork-y", "dffork-u");
        try {
            Path x = root.resolve("dffork-x");
            Path y = root.resolve("dffork-y");
            Path u = root.resolve("dffork-u");
            int compared = 0;
            for (Path[] pair : new Path[][] {{x, y}, {y, x}, {x, u}, {u, x}}) {
                Path first = pair[0];
                Path other = pair[1];
                // 모은 사본: 첫 저장소의 복사본에 other 를 강제로 pull
                Path pooled = root.resolve("pooled-" + first.getFileName() + "-" + other.getFileName());
                TestHg.Out c = TestHg.run(root, "clone", "-q", first.toString(), pooled.toString());
                assertThat(c.rc()).as(c.out()).isZero();
                TestHg.Out p = TestHg.run(pooled, "pull", "-q", "-f", other.toString());
                assertThat(p.rc()).as(p.out()).isZero();
                try (Hg hx = Hg.open(first); Hg ho = Hg.open(other)) {
                    List<String> failures = new ArrayList<>();
                    for (String a : nodes(first)) {
                        for (String b : nodes(other)) {
                            TestHg.Out o = TestHg.run(pooled, "status", "-C", "--rev", a, "--rev", b);
                            assertThat(o.rc()).as(o.out()).isZero();
                            TreeSet<String> want = parse(o.out());
                            TreeSet<String> got = ours(hx, NodeId.fromHex(a), ho, NodeId.fromHex(b));
                            if (!want.equals(got)) {
                                failures.add(a.substring(0, 8) + "->" + b.substring(0, 8) + " want " + want + " got " + got);
                            }
                            compared++;
                        }
                    }
                    assertThat(failures).as("%s: %d of pairs differ", first.getFileName() + "->" + other.getFileName(), failures.size()).isEmpty();
                }
            }
            assertThat(compared).isGreaterThanOrEqualTo(30);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void sameRepositoryHandleGivesTheSameAnswerAsWithoutIt() throws Exception {
        var bundle = Vectors.bundle("S11", "diff-repos.tar.xz");
        Path root = bundle.freshCopy("dffork-x");
        try {
            try (Hg hx = Hg.open(root.resolve("dffork-x"))) {
                List<String> n = nodes(root.resolve("dffork-x"));
                TreeSet<String> with = ours(hx, NodeId.fromHex(n.get(0)), hx, NodeId.fromHex(n.get(n.size() - 1)));
                TreeSet<String> without = new TreeSet<>();
                try (var cur = hx.status().setFrom(NodeId.fromHex(n.get(0))).setTo(NodeId.fromHex(n.get(n.size() - 1))).call()) {
                    for (FileStatus f : cur) {
                        without.add(f.status().name().charAt(0) + " " + f.path() + " <- " + (f.copySource() == null ? "" : f.copySource()));
                    }
                }
                assertThat(with).isEqualTo(without);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void unknownNodeInTheOtherRepositoryIsALookupError() throws Exception {
        var bundle = Vectors.bundle("S11", "diff-repos.tar.xz");
        Path root = bundle.freshCopy("dffork-x", "dffork-y");
        try (Hg hx = Hg.open(root.resolve("dffork-x")); Hg hy = Hg.open(root.resolve("dffork-y"))) {
            String a = nodes(root.resolve("dffork-x")).get(0);
            assertThatThrownBy(() -> hx.status().setFrom(NodeId.fromHex(a)).setTo(NodeId.fromHex("ab".repeat(20)))
                    .setOtherRepository(hy).call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
