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
package io.github.search5.hg4j.internal.exchange.apply;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 4 MiB 가 넘는 manifest 가 이어지는 묶음(: 파일 수십만 개 저장소): 첫 manifest 만 전체를 검사하고 뒤는 바뀐 줄만 검사한다.
 * 개정마다 전체를 다시 검사하면 파일 30만, 개정 300 의 받기가 hg 의 몇 배를 넘는다.
 */
class LargeManifestReceiveTest {
    private static FileContent text(String s) {
        return FileContent.of(s.getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void onlyTheFirstLargeManifestIsCheckedAsAWhole() throws Exception {
        Path work = SafeFiles.newTempDir("big-mf");
        try {
            Path bundle = work.resolve("b.hg");
            String dir = ("d".repeat(200) + "/").repeat(5);
            NodeId tip;
            try (Hg hg = Hg.init().setDirectory(work.resolve("src")).call()) {
                var first = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("a")).setMessage("base");
                for (int i = 0; i < 4_500; i++) {
                    first.addChange(new FileChange.Put(dir + "f" + (100_000 + i), text(i + "\n"), null));
                }
                tip = first.call().node();
                for (int r = 0; r < 5; r++) {
                    tip = hg.commit().setParent(new ParentSpec.Node(tip)).setUser(new HgUser("a")).setMessage("r" + r)
                            .addChange(new FileChange.Put(dir + "f" + (100_000 + r), text("r" + r + "\n"), null)).call().node();
                }
                hg.bundle().setOutput(bundle).setSpec(BundleSpec.parse("none-v2")).setAll(true).call();
            }
            try (Hg hg = Hg.init().setDirectory(work.resolve("dst")).call()) {
                long before = ManifestCheck.wholeChecks.get();
                hg.unbundle().setSource(bundle).call();
                assertThat(ManifestCheck.wholeChecks.get() - before).isEqualTo(1);
                assertThat(hg.tip().call()).isEqualTo(tip);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
