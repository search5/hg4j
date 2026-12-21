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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.model.AnnotatedFile;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * annotate 시간 측정용 실행 파일(시험이 아님; A1). 사용: {@code AnnotateBench 저장소 파일경로 개정 반복수}. 첫 호출(차가운 값)과 이어 부른 값들의 시간(ms)과
 * 줄 수, 서로 다른 기원 changeset 수를 한 줄로 찍는다.
 */
public final class AnnotateBench {
    private AnnotateBench() {}

    public static void main(String[] a) throws Exception {
        int n = Integer.parseInt(a[3]);
        long[] ms = new long[n];
        int lines = 0;
        int origins = 0;
        try (Hg hg = Hg.open(Path.of(a[0]))) {
            for (int i = 0; i < n; i++) {
                long t0 = System.nanoTime();
                AnnotatedFile f = hg.annotate().setRevision(new RevisionSelector.Any(a[2])).setPath(a[1]).call();
                ms[i] = (System.nanoTime() - t0) / 1_000_000;
                lines = f.lineCount();
                origins = (int) java.util.stream.IntStream.range(0, lines).mapToObj(f::origin).distinct().count();
            }
        }
        long[] warm = Arrays.copyOfRange(ms, Math.min(1, n - 1), n);
        Arrays.sort(warm);
        System.out.println("cold_ms=" + ms[0] + " warm_median_ms=" + warm[warm.length / 2] + " all=" + Arrays.toString(ms) + " lines=" + lines
                + " origins=" + origins);
    }
}
