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
 * Runner for measuring the cost of stop checkpoints (not a test). Usage: {@code StopBench mode repo repeats [args...]}. When the
 * system property {@code stop.timeout.s} is greater than 0, every command runs under a deadline of that many seconds (0 means no
 * deadline). Modes: log-all, range (0..tip), ancestry (is 0 an ancestor of tip), manifest (rev), diff (two revs, optional path),
 * annotate (path rev), status (two revs), cat (rev path). Prints the time in ms of the first call (cold) followed by the later calls
 * on one line.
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
