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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.TestRepos;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 Q-5 acceptance replay: replays the revisions of each reference repository {@code chains-*} into a fresh repository in the
 * same order, then checks the stored size of every revlog (the sum of its {@code .i} and {@code .d} files) against
 * {@code <= hg x 1.25 + 4096}, and the repository total against {@code <= hg total x 1.10 + 4096}. Tagged {@code slow}.
 */
@Tag("slow")
@Order(7)
class Q5SizeReplayTest {
    private static long size(Path store, String rel) throws Exception {
        long t = 0;
        for (String f : new String[] {rel, rel.substring(0, rel.length() - 2) + ".d"}) {
            Path p = store.resolve(f);
            if (Files.exists(p)) {
                t += Files.size(p);
            }
        }
        return t;
    }

    @Test
    void chains_저장소의_revlog_마다_크기가_합격_기준_안이다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path all = TestRepos.s01Repos();
        Path work = SafeFiles.newTempDir("q5");
        try {
            for (String repo : new String[] {"chains-zstd", "chains-zlib-plain", "chains-gd-nosparse"}) {
                var rs = ChainsByteIdentityTest.replay(all.resolve(repo), work, repo);
                Path hgStore = all.resolve(repo).resolve(".hg/store");
                Path ourStore = work.resolve(repo).resolve(".hg/store");
                long hgSum = 0;
                long ourSum = 0;
                List<String> over = new ArrayList<>();
                for (var r : rs) {
                    long a = size(hgStore, r.log());
                    long b = size(ourStore, r.log());
                    hgSum += a;
                    ourSum += b;
                    if (b > (long) (a * 1.25) + 4096) {
                        over.add(r.log() + " hg=" + a + " ours=" + b);
                    }
                }
                System.out.println("Q-5 " + repo + ": revlog " + rs.size() + "개, 합 hg=" + hgSum + " ours=" + ourSum);
                assertThat(over).as(repo + " 기준 초과 revlog").isEmpty();
                assertThat(ourSum).as(repo + " 합").isLessThanOrEqualTo((long) (hgSum * 1.10) + 4096);
            }
        } finally {
            SafeFiles.deleteTree(all);
            SafeFiles.deleteTree(work);
        }
    }
}
