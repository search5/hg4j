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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V02 가 넘긴 것: 같은 트랜잭션에서 더한 개정의 글이 기억에서 밀려난 뒤에도 그 개정을 바탕으로 delta 를 만든다(밀린 개정 글은
 * 지금까지 쓴 파일에서 다시 만든다). 기억 개수와 상관없이 부모 기준 delta 가 나와야 한다.
 */
class EvictedBaseDeltaTest {
    private static String lines(Random r, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("line x %016x%016x\n".formatted(r.nextLong(), r.nextLong()));
        }
        return sb.toString();
    }

    private static Path newRepo(Path work) throws Exception {
        TestHg.Out o = TestHg.run(work, "init", "r");
        assumeTrue(o.rc() == 0);
        return work.resolve("r");
    }

    @Test
    void 밀려난_부모를_바탕으로도_delta_를_만든다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("evict");
        try {
            Path repo = newRepo(work);
            RepoLayout layout = RepoLayout.open(repo);
            Random rnd = new Random(5);
            String r0 = lines(rnd, 2000);
            int revs = 400;
            List<byte[]> texts = new ArrayList<>();
            try (Transaction tx = Transaction.open(layout, "commit", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                for (int i = 0; i < revs; i++) {
                    String t;
                    int p1;
                    if (i == 0) {
                        t = r0;
                        p1 = -1;
                    } else if (i % 2 == 1) {
                        t = lines(rnd, 2000); // 전혀 다른 글: 바로 앞 개정은 바탕으로 쓸모가 없다
                        p1 = 0;
                    } else {
                        t = r0.replaceFirst("line x", "line y"); // 개정 0 에서 한 줄만 다름: 부모(0) 기준 delta 가 작다
                        t = t.substring(0, 100) + "changed " + i + "\n" + t.substring(100);
                        p1 = 0;
                    }
                    texts.add(t.getBytes(StandardCharsets.ISO_8859_1));
                    sw.addRevision("data/f.i", texts.get(i), p1, -1, i);
                }
                tx.commit();
            }
            Path store = repo.resolve(".hg/store/data");
            Revlog rl = Revlog.open(store.resolve("f.i"), store.resolve("f.d"));
            assertThat(rl.count()).isEqualTo(revs);
            for (int i = 0; i < revs; i++) {
                assertThat(rl.rawText(i)).as("rev " + i).isEqualTo(texts.get(i));
            }
            // 개정 0 이 기억에서 밀린 뒤(128개 뒤)의 짝수 개정도 개정 0 기준 delta 로 저장돼야 한다
            for (int i = 200; i < revs; i += 2) {
                assertThat(rl.storedLength(i)).as("rev " + i + " stored").isLessThan(2000);
            }
            TestHg.Out v = TestHg.run(repo, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
