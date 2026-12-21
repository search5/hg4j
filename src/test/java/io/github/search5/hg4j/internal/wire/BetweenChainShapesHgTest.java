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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S05 W-16 between 의 사슬 길이 경계. 20개 개정의 직선 저장소(실제 hg 7.2 로 만듦)에서 실제 hg 가 {@code hg serve} 로 낸
 * 값(사슬 길이 0~19, bottom 이 사슬 안팎, top 과 bottom 이 null)을 개정 번호 표로 옮겨 비교한다.
 */
class BetweenChainShapesHgTest {
    private static final String NULL = "0".repeat(40);
    private static final int REVS = 20;

    private static String between(WireServer server, String pairs) throws Exception {
        WireRequest r = WireRequest.of("between", WireRequest.Transport.HTTP);
        r.arg("pairs", pairs.getBytes(StandardCharsets.ISO_8859_1));
        try (WireResponse resp = server.execute(r)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            resp.writeTo(b);
            return b.toString(StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void chainLengthsAndBottomPositionsMatchObservedHg() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("between-");
        try {
            Path repo = work.resolve("r");
            Files.createDirectories(repo);
            assertThat(TestHg.run(repo, "init").rc()).isZero();
            List<String> node = new ArrayList<>();
            for (int rev = 0; rev < REVS; rev++) {
                Files.writeString(repo.resolve("f"), rev + "\n");
                assertThat(TestHg.run(repo, "commit", "-Am", "c" + rev, "-u", "t", "-d", "0 0").rc()).isZero();
                node.add(TestHg.run(repo, "log", "-r", "tip", "-T", "{node}").out().trim());
            }
            OpenRepo open = WireReplay.open(repo);
            WireServer server = new WireServer(open, new WireOptions());

            // 실제 hg 가 낸 값(top 개정 번호 -> 줄에 적힌 개정 번호들)
            String[][] observed = {
                {"0", ""}, {"1", "0"}, {"2", "1 0"}, {"3", "2 1"}, {"4", "3 2 0"}, {"5", "4 3 1"}, {"7", "6 5 3"},
                {"8", "7 6 4 0"}, {"10", "9 8 6 2"}, {"15", "14 13 11 7"}, {"16", "15 14 12 8 0"}, {"17", "16 15 13 9 1"},
                {"19", "18 17 15 11 3"}};
            for (String[] row : observed) {
                String got = between(server, node.get(Integer.parseInt(row[0])) + "-" + NULL);
                assertThat(got).as("top " + row[0]).isEqualTo(nodesOf(node, row[1]) + "\n");
            }
            // 사슬 길이 0~19 전부: 거리 1, 2, 4, ... 가 사슬 길이보다 작은 동안
            for (int top = 0; top < REVS; top++) {
                List<String> want = new ArrayList<>();
                for (int d = 1; d <= top; d *= 2) {
                    want.add(node.get(top - d));
                }
                assertThat(between(server, node.get(top) + "-" + NULL)).as("top " + top)
                        .isEqualTo(String.join(" ", want) + "\n");
            }
            // bottom 이 사슬 안(끝은 적지 않음), 사슬 밖(뿌리까지), 같은 개정, top 보다 위
            assertThat(between(server, node.get(19) + "-" + node.get(10))).isEqualTo(nodesOf(node, "18 17 15 11") + "\n");
            assertThat(between(server, node.get(19) + "-" + node.get(18))).isEqualTo("\n");
            assertThat(between(server, node.get(19) + "-" + node.get(17))).isEqualTo(node.get(18) + "\n");
            assertThat(between(server, node.get(19) + "-" + node.get(0))).isEqualTo(nodesOf(node, "18 17 15 11 3") + "\n");
            assertThat(between(server, node.get(5) + "-" + node.get(5))).isEqualTo("\n");
            assertThat(between(server, node.get(5) + "-" + node.get(9))).isEqualTo(nodesOf(node, "4 3 1") + "\n");
            // top 이나 bottom 이 null, 여러 pair
            assertThat(between(server, NULL + "-" + node.get(3))).isEqualTo("\n");
            assertThat(between(server, NULL + "-" + NULL)).isEqualTo("\n");
            assertThat(between(server, node.get(3) + "-" + NULL + " " + NULL + "-" + NULL))
                    .isEqualTo(nodesOf(node, "2 1") + "\n\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static String nodesOf(List<String> node, String revs) {
        List<String> out = new ArrayList<>();
        for (String rev : revs.split(" ")) {
            if (!rev.isEmpty()) {
                out.add(node.get(Integer.parseInt(rev)));
            }
        }
        return String.join(" ", out);
    }
}
