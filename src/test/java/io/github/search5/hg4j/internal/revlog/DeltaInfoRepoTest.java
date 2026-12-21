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
package io.github.search5.hg4j.internal.revlog;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 F-24a: repositories with {@code delta-info-revlog} (di-S and di-R in delta-info.tar.xz) are read rather than rejected. The info bits are ignored on read and
 * do not affect content, node verification or copy information. There is no expected output, so this implementation test checks that every revision is readable and passes the node check,
 * and that a filelog revision whose stored text starts with the {@code \1\n} header has its metadata read and has {@code 0x0800} set.
 */
class DeltaInfoRepoTest {
    @Test
    void 정보_비트가_든_저장소를_모두_읽는다() throws Exception {
        Path dir = TestRepos.s01DeltaInfo();
        try {
            int infoBits = 0;
            int withHeader = 0;
            List<String> bad = new ArrayList<>();
            for (String repo : new String[] {"di-S", "di-R"}) {
                RepoLayout l = RepoLayout.open(dir.resolve(repo));
                assertThat(l.has("delta-info-revlog")).isTrue();
                for (String name : new String[] {"00changelog", "00manifest", "data/e", "data/f", "data/g"}) {
                    Revlog r = Revlog.open(l.storeDir().resolve(name + ".i"), l.storeDir().resolve(name + ".d"));
                    boolean file = name.startsWith("data/");
                    assertThat(r.count()).as(repo + " " + name).isPositive();
                    Filelog f = Filelog.of(r, false);
                    for (int rev = 0; rev < r.count(); rev++) {
                        try {
                            byte[] text = r.rawText(rev);
                            if ((r.flags(rev) & 0x0fc0) != 0) {
                                infoBits++;
                            }
                            if (file && text.length >= 2 && text[0] == 1 && text[1] == '\n') {
                                withHeader++;
                                if ((r.flags(rev) & 0x0800) == 0) {
                                    bad.add(repo + " " + name + " " + rev + " 0x0800 이 꺼져 있다");
                                }
                                f.metadata(rev);
                            }
                            if (file) {
                                f.content(rev);
                            }
                        } catch (Exception e) {
                            bad.add(repo + " " + name + " " + rev + " " + e);
                        }
                    }
                }
            }
            assertThat(bad).isEmpty();
            assertThat(withHeader).as("머리가 있는 개정").isPositive();
            assertThat(infoBits).as("정보 비트가 켜진 개정").isPositive();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
