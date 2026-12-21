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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Partially written files (S02 section 14 item 1, V05): truncated {@code .i}, {@code .d}, fncache, bookmarks and phaseroots files, as left by a power loss with misordered fsync,
 * are read by real hg and by the library from the same copy (log, bookmarks, verify) and then written to, and the results are compared. The table is printed as {@code V05 partial},
 * and only the invariants are asserted: (1) the library throws only {@code HgException} (no other exception and no JVM death),
 * (2) when hg reads successfully the library does not return a different changeset list (no wrong answers; errors are allowed),
 * (3) if the library accepted a write, hg verify afterwards reports no new error.
 */
@Tag("serial")
class PartialFilesObservationTest {
    private static Path root;
    private static Path base;

    @BeforeAll
    static void setUp() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        root = SafeFiles.newTempDir("pfo");
        base = root.resolve("base");
        Files.createDirectories(base);
        Path bin = root.resolve("bin");
        Files.createDirectories(bin);
        Files.writeString(bin.resolve("hg"), "#!/bin/bash\nulimit -v 4000000\nexec " + ProcSupport.HG + " \"$@\"\n");
        bin.resolve("hg").toFile().setExecutable(true);
        ProcessBuilder pb = ProcSupport.env(new ProcessBuilder("bash", "-c",
                "set -e; hg init .; for i in 1 2 3; do echo $i >> a; echo $i > f$i; hg add -q; hg commit -m c$i; done; hg bookmark -q bm; "
                        + "hg phase -s -f -r 2; head -c 3000 /dev/urandom | base64 -w 76 > big; hg add big; hg commit -m big"), base);
        pb.environment().put("PATH", bin + ":/usr/bin:/bin");
        ProcSupport.Out o = ProcSupport.run(pb, 60);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    private interface Damage {
        void apply(Path repo) throws IOException;
    }

    private static Damage truncateBy(String rel, long n) {
        return repo -> {
            try (RandomAccessFile f = new RandomAccessFile(repo.resolve(".hg").resolve(rel).toFile(), "rw")) {
                f.setLength(Math.max(0, f.length() - n));
            }
        };
    }

    private static Damage truncateTo(String rel, long n) {
        return repo -> {
            try (RandomAccessFile f = new RandomAccessFile(repo.resolve(".hg").resolve(rel).toFile(), "rw")) {
                f.setLength(n);
            }
        };
    }

    private static Damage replace(String rel, String text) {
        return repo -> Files.writeString(repo.resolve(".hg").resolve(rel), text, StandardCharsets.ISO_8859_1);
    }

    private static Damage delete(String rel) {
        return repo -> Files.delete(repo.resolve(".hg").resolve(rel));
    }

    private record Read(String result, List<String> nodes, String bookmarks) {}

    private static Read hgRead(Path repo) throws Exception {
        ProcSupport.Out l = ProcSupport.hg(repo, "log", "-r", "all()", "--hidden", "-T", "{node}\\n");
        ProcSupport.Out bm = ProcSupport.hg(repo, "bookmarks", "-T", "{bookmark}={node}\\n");
        List<String> nodes = l.rc() == 0 ? l.out().lines().filter(x -> x.matches("[0-9a-f]{40}")).toList() : null;
        String res = l.rc() == 0 ? "ok(" + nodes.size() + ")" : "error: " + firstLine(l.out());
        return new Read(res, nodes, bm.rc() == 0 ? bm.out().strip() : "error: " + firstLine(bm.out()));
    }

    private static String firstLine(String s) {
        for (String l : s.split("\n")) {
            if (!l.isBlank() && !l.startsWith("warning") && !l.startsWith("Traceback") && !l.startsWith("** ")) {
                return l.length() > 80 ? l.substring(0, 80) : l;
            }
        }
        return s.strip().length() > 80 ? s.strip().substring(0, 80) : s.strip();
    }

    private static Read libRead(Path repo) throws Exception {
        List<String> nodes = new ArrayList<>();
        String res;
        try (Hg hg = Hg.open(repo, ProcSupport.options()).includingSecret()) {
            try (HgCursor<Changeset> c = hg.log().setStart(hg.tip().call()).call()) {
                for (Changeset cs : c) {
                    nodes.add(cs.node().toHex());
                }
            }
            res = "ok(" + nodes.size() + ")";
            nodes.sort(null);
        } catch (HgException e) {
            nodes = null;
            res = "error: " + e.kind();
        } catch (io.github.search5.hg4j.errors.HgCursorException e) {
            nodes = null;
            res = "error: cursor " + e.getClass().getSimpleName();
        }
        String bm;
        try (Hg hg = Hg.open(repo, ProcSupport.options()).includingSecret()) {
            StringBuilder sb = new StringBuilder();
            hg.bookmarks().call().forEach(b -> sb.append(b.name()).append('=').append(b.node().toHex()).append('\n'));
            bm = sb.toString().strip();
        } catch (HgException e) {
            bm = "error: " + e.kind();
        }
        return new Read(res, nodes, bm);
    }

    @Test
    void tornFilesReadTheSameOrFailSaferAndNeverLieOrCrash() throws Exception {
        Map<String, Damage> damages = new LinkedHashMap<>();
        damages.put("changelog.i cut 10", truncateBy("store/00changelog.i", 10));
        damages.put("changelog.i cut 64 (whole entry)", truncateBy("store/00changelog.i", 64));
        damages.put("changelog.i cut to 0", truncateTo("store/00changelog.i", 0));
        damages.put("changelog.d cut 5", truncateBy("store/00changelog.d", 5));
        damages.put("changelog.d cut 200", truncateBy("store/00changelog.d", 200));
        damages.put("manifest.i cut 10", truncateBy("store/00manifest.i", 10));
        damages.put("manifest.i cut 1", truncateBy("store/00manifest.i", 1));
        damages.put("filelog a.i cut 10", truncateBy("store/data/a.i", 10));
        damages.put("filelog a.i cut 70", truncateBy("store/data/a.i", 70));
        damages.put("filelog big.i cut 10", truncateBy("store/data/big.i", 10));
        damages.put("fncache cut 3 (no newline)", truncateBy("store/fncache", 3));
        damages.put("fncache cut to 0", truncateTo("store/fncache", 0));
        damages.put("fncache deleted", delete("store/fncache"));
        damages.put("bookmarks cut 10", truncateBy("bookmarks", 10));
        damages.put("bookmarks cut to 3", truncateTo("bookmarks", 3));
        damages.put("bookmarks cut to 0", truncateTo("bookmarks", 0));
        damages.put("phaseroots cut 10", truncateBy("store/phaseroots", 10));
        damages.put("phaseroots cut to 0", truncateTo("store/phaseroots", 0));
        damages.put("phaseroots unknown node", replace("store/phaseroots", "2 " + "ab".repeat(20) + "\n"));
        damages.put("phaseroots odd hex", replace("store/phaseroots", "2 abc\n"));
        damages.put("phaseroots no newline", replace("store/phaseroots", "2 " + "ab".repeat(20)));
        damages.put("phaseroots bad phase number", replace("store/phaseroots", "9 " + "ab".repeat(20) + "\n"));
        List<String> problems = new ArrayList<>();
        List<String> table = new ArrayList<>();
        Read baseHg = hgRead(base);
        for (var d : damages.entrySet()) {
            Path a = root.resolve("a");
            Path b = root.resolve("b");
            SafeFiles.deleteTree(a);
            SafeFiles.deleteTree(b);
            ProcSupport.copyTree(base, a);
            ProcSupport.copyTree(base, b);
            d.getValue().apply(a);
            d.getValue().apply(b);
            Read h = hgRead(a);
            Read l;
            try {
                l = libRead(b);
            } catch (RuntimeException e) {
                problems.add(d.getKey() + ": 라이브러리가 HgException 이 아닌 예외 " + e);
                continue;
            }
            ProcSupport.Out hv = ProcSupport.hg(a, "verify", "-q");
            // the next write
            String libWrite;
            try (Hg hg = Hg.open(b, ProcSupport.options())) {
                ProcSupport.libCommit(hg, hg.tip().call(), "next.txt", "next\n", null);
                libWrite = "ok";
            } catch (HgException e) {
                libWrite = "error: " + e.kind() + (e.kind() == io.github.search5.hg4j.errors.HgErrorKind.UNKNOWN ? " " + e.getMessage() + " / " + e.getCause() : "");
            } catch (Exception e) {
                problems.add(d.getKey() + ": 쓰기에서 HgException 이 아닌 예외 " + e);
                libWrite = "CRASH";
            }
            ProcSupport.Out hw = ProcSupport.hg(a, "commit", "-A", "-m", "next");
            String bAfter = libWrite.equals("ok") ? ProcSupport.hg(b, "verify", "-q").rc() == 0 ? "clean" : "dirty" : "-";
            String cls;
            if (h.nodes != null && l.nodes != null) {
                cls = h.nodes.stream().sorted().toList().equals(l.nodes) ? "SAME" : "DIFFERENT-NODES";
            } else if (h.nodes != null) {
                cls = "LIB-REFUSES";
            } else if (l.nodes != null) {
                cls = "LIB-LENIENT";
            } else {
                cls = "BOTH-REFUSE";
            }
            String bmCls = h.bookmarks.equals(l.bookmarks) ? "bm-same" : "bm-differ(hg " + trim(h.bookmarks) + " | lib " + trim(l.bookmarks) + ")";
            table.add(d.getKey() + " | hg log " + h.result + ", verify rc=" + hv.rc() + ", commit rc=" + hw.rc() + " | lib log " + l.result
                    + ", commit " + libWrite + " (verify " + bAfter + ") | " + cls + " | " + bmCls);
            if (cls.equals("DIFFERENT-NODES")) {
                problems.add(d.getKey() + ": hg 가 읽는 changeset 목록과 라이브러리의 목록이 다름");
            }
            if (bAfter.equals("dirty") && hv.rc() == 0) {
                problems.add(d.getKey() + ": 라이브러리가 쓰기를 받았는데 hg verify 가 깨짐");
            }
        }
        assertThat(baseHg.nodes).hasSize(4);
        table.forEach(t -> System.out.println("V05 partial " + t));
        assertThat(problems).isEmpty();
    }

    private static String trim(String s) {
        String t = s.replace('\n', ',');
        return t.length() > 60 ? t.substring(0, 60) : t;
    }
}
