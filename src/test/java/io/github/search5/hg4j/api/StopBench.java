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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.model.AnnotatedFile;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

/**
 * 확인 지점 비용 측정용 실행 파일(시험이 아님). 사용: {@code StopBench 모드 저장소 반복수 [인자...]} 이고 시스템 속성
 * {@code stop.timeout.s} 가 0 보다 크면 모든 명령에 그 초의 마감을 건다(0 이면 마감 없음). 모드: log-all, range(0..tip), ancestry(0 이 tip 의 조상인가),
 * manifest(개정), diff(개정 두 개, 경로 인자 선택), annotate(경로 개정), status(개정 두 개), cat(개정 경로). 첫 호출(차가운 값)과 이어 부른 값들의 시간(ms)을 한 줄로 찍는다.
 */
public final class StopBench {
    private StopBench() {}

    private static Duration timeout() {
        long s = Long.getLong("stop.timeout.s", 0);
        return s > 0 ? Duration.ofSeconds(s) : null;
    }

    public static void main(String[] a) throws Exception {
        int n = Integer.parseInt(a[2]);
        long[] ms = new long[n];
        String summary = "";
        try (Hg hg = Hg.open(Path.of(a[1]))) {
            NodeId tip = hg.tip().call();
            NodeId root = hg.resolve().setSelector(new RevisionSelector.Rev(0)).call();
            for (int i = 0; i < n; i++) {
                long t0 = System.nanoTime();
                summary = work(hg, a, tip, root);
                ms[i] = (System.nanoTime() - t0) / 1_000_000;
            }
        }
        long[] warm = Arrays.copyOfRange(ms, Math.min(1, n - 1), n);
        Arrays.sort(warm);
        System.out.println(a[0] + " cold_ms=" + ms[0] + " warm_median_ms=" + warm[warm.length / 2] + " all=" + Arrays.toString(ms) + " " + summary);
    }

    private static String work(Hg hg, String[] a, NodeId tip, NodeId root) throws Exception {
        Duration t = timeout();
        switch (a[0]) {
            case "log-all" -> {
                var c = hg.log().setStart(tip);
                if (t != null) {
                    c.setTimeout(t);
                }
                long k = 0;
                try (var cur = c.call()) {
                    for (var cs : cur) {
                        k += cs.files().size() + 1;
                    }
                }
                return "n=" + k;
            }
            case "range" -> {
                var c = hg.range().setInclude(tip).setExclude(root);
                if (t != null) {
                    c.setTimeout(t);
                }
                long k = 0;
                try (var cur = c.call()) {
                    for (var cs : cur) {
                        k += cs != null ? 1 : 0;
                    }
                }
                return "n=" + k;
            }
            case "ancestry" -> {
                var c = hg.ancestry().setAncestor(root).setDescendant(tip);
                if (t != null) {
                    c.setTimeout(t);
                }
                return "result=" + c.call();
            }
            case "manifest" -> {
                var c = hg.manifest().setRevision(new RevisionSelector.Rev(Long.parseLong(a[3])));
                if (t != null) {
                    c.setTimeout(t);
                }
                long k = 0;
                try (var cur = c.call()) {
                    for (var e : cur) {
                        k += e != null ? 1 : 0;
                    }
                }
                return "n=" + k;
            }
            case "diff" -> {
                var c = hg.diff().setFrom(new RevisionSelector.Rev(Long.parseLong(a[3]))).setTo(new RevisionSelector.Rev(Long.parseLong(a[4])));
                if (a.length > 5) {
                    c.setPaths(List.of(a[5]));
                }
                if (t != null) {
                    c.setTimeout(t);
                }
                return "bytes=" + c.copyTo(OutputStream.nullOutputStream()).added();
            }
            case "cat" -> {
                var c = hg.cat().setRevision(new RevisionSelector.Rev(Long.parseLong(a[3]))).setPath(a[4]);
                if (t != null) {
                    c.setTimeout(t);
                }
                return "bytes=" + c.copyTo(OutputStream.nullOutputStream());
            }
            case "annotate" -> {
                var c = hg.annotate().setRevision(new RevisionSelector.Any(a[4])).setPath(a[3]);
                if (t != null) {
                    c.setTimeout(t);
                }
                AnnotatedFile f = c.call();
                return "lines=" + f.lineCount();
            }
            case "status" -> {
                var c = hg.status().setFrom(new RevisionSelector.Rev(Long.parseLong(a[3]))).setTo(new RevisionSelector.Rev(Long.parseLong(a[4])));
                if (t != null) {
                    c.setTimeout(t);
                }
                long k = 0;
                try (var cur = c.call()) {
                    for (var e : cur) {
                        k += e != null ? 1 : 0;
                    }
                }
                return "files=" + k;
            }
            default -> throw new IllegalArgumentException(a[0]);
        }
    }
}
