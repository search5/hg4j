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
 * S11 M-2(T-2, 재감사 2차): archive 가 구성원 하나마다 manifest 를 다시 풀면(경로: Query.mf, RepoState.manifest, 압축 해제) 시간이 구성원 수에
 * 제곱으로 늘어난다. RepoState.manifest 가 최근 두 개정의 manifest 를 기억해 같은 개정을 되풀이해 풀지 않는다. 구성원 12000 개의 zip 은 12초 안에
 * 끝나야 한다(선형이면 몇 초).
 */
class S11ArchiveScaleDefectTest {
    @Test
    void m2ArchiveTimeIsNotQuadraticInTheNumberOfMembers() throws Exception {
        long[] r = S11Zip64GapTest.zipOfMany(12_000);
        assertThat(r[1]).as("12000 개 구성원 archive 시간(ms)").isLessThan(12_000);
    }
}
