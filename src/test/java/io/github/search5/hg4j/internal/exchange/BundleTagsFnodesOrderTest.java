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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S04 E-44a (observed with hg 7.2): the (changeset node, fnode) pairs in the {@code hgtagsfnodes} part are ordered by
 * ascending changeset node bytes, not by revision order. Uses a repository with seven heads and bundles it with and without a changegroup.
 */
class BundleTagsFnodesOrderTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    @Test
    void pairsComeInAscendingChangesetNodeOrderWhateverTheRevisionOrder() throws Exception {
        Path work = SafeFiles.newTempDir("tagsfn");
        try {
            Path repo = work.resolve("r");
            OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            Hg.init().setDirectory(repo).setOptions(opts).call().close();
            try (Hg hg = Hg.open(repo, opts)) {
                NodeId root = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("root").setDate(WHEN)
                        .addChange(new FileChange.Put(".hgtags", FileContent.of(("0".repeat(40) + " t0\n").getBytes(StandardCharsets.UTF_8)), null))
                        .call().node();
                List<NodeId> heads = new ArrayList<>();
                for (int i = 0; i < 7; i++) {
                    heads.add(hg.commit().setParent(new ParentSpec.Node(root)).setUser(USER).setMessage("h" + i).setDate(WHEN)
                            .addChange(new FileChange.Put("f" + i, FileContent.of(("x" + i + "\n").getBytes(StandardCharsets.UTF_8)), null)).call().node());
                }
                Path out = work.resolve("b.hg");
                hg.bundle().setOutput(out).setSpec(BundleSpec.parse("none-v2")).setAll(true).call();
                List<String> nodes = fnodeOrder(out);
                assertThat(nodes).as("저장소의 head 일곱 개").hasSize(7);
                assertThat(nodes).as("changegroup 이 있으면 changeset node 바이트 오름차순").isSorted();
                // without a changegroup the entries follow revision order (matches hg 7.2 {@code hg bundle --type 'none-v2;changegroup=false'} on the same repository)
                Path out2 = work.resolve("b2.hg");
                hg.bundle().setOutput(out2).setSpec(BundleSpec.parse("none-v2;changegroup=false")).setAll(true).call();
                List<String> revOrder = fnodeOrder(out2);
                assertThat(revOrder).hasSize(7);
                List<String> expected = new ArrayList<>();
                for (NodeId n : heads) {
                    expected.add(n.toHex());
                }
                assertThat(revOrder).isEqualTo(expected);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static List<String> fnodeOrder(Path bundle) throws Exception {
        List<String> nodes = new ArrayList<>();
        try (InputStream in = Files.newInputStream(bundle)) {
            BundleReader r = BundleReader.open(in, ExchangeLimits.defaults()).raw();
            Part p;
            while ((p = r.nextPart()) != null) {
                byte[] payload = p.payload().readAllBytes();
                if (p.kind().equals("hgtagsfnodes")) {
                    for (PartPayloads.Fnode f : PartPayloads.decodeFnodes(payload)) {
                        nodes.add(HexFormat.of().formatHex(f.changeset()));
                    }
                }
            }
        }
        return nodes;
    }
}
