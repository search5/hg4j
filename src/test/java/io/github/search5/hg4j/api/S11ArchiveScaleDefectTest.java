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

import org.junit.jupiter.api.Test;

/**
 * S11 M-2 (T-2): if archive decompresses the manifest again for every member (path: Query.mf, RepoState.manifest, decompression),
 * the time grows with the square of the member count. RepoState.manifest remembers the manifests of the two most recent revisions so
 * the same revision is not decompressed repeatedly. A zip with 12000 members must finish within 12 seconds (a few seconds when
 * linear).
 */
class S11ArchiveScaleDefectTest {
    @Test
    void m2ArchiveTimeIsNotQuadraticInTheNumberOfMembers() throws Exception {
        long[] r = S11Zip64GapTest.zipOfMany(12_000);
        assertThat(r[1]).as("12000 개 구성원 archive 시간(ms)").isLessThan(12_000);
    }
}
