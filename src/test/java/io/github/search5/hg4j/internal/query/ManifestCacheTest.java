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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * diff 는 파일마다 앞 개정과 뒤 개정의 manifest 를 번갈아 묻는다(S11 DF-30, 큰 manifest). 번갈아 묻는 두 개정은 다시 풀지 않는다: 풀면 비용이
 * 파일 수 곱하기 manifest 크기가 되어 파일 10만 개의 diff 가 몇 분 안에 끝나지 않는다.
 */
class ManifestCacheTest {
    @Test
    void twoAlternatingRevisionsAreNotReadAgain() throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        try {
            RepoState st = RepoState.of(OpenRepo.open(root.resolve("basic"), HgEnvironment.builder().build()));
            ManifestText a = st.manifest(0);
            ManifestText b = st.manifest(1);
            for (int i = 0; i < 3; i++) {
                assertThat(st.manifest(0)).isSameAs(a);
                assertThat(st.manifest(1)).isSameAs(b);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
