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
 * State of a persistent nodemap whose write was interrupted (S02 section 14 item 8, V05): copies with a mismatched docket ({@code 00changelog.n}) and data file
 * ({@code 00changelog-<uid>.nd}) are read, and then written to, by both Rust hg 7.2.4 and the library. Invariants: (1) the library never gives a wrong answer on read
 * (its changeset list equals hg's or it fails); (2) if the library accepts the next write, hg {@code verify} and {@code debugnodemap --check} afterwards
 * are clean (the stale nodemap is noticed and rebuilt or not used). The table is printed as {@code V05 nodemap}.
 */
@Tag("serial")
class NodemapInterruptedStateTest {
    private static Path root;
    private static Path base;

    @BeforeAll
    static void setUp() throws Exception {
        assumeThat(Files.isExecutable(Path.of(ProcSupport.RUST))).isTrue();
        root = SafeFiles.newTempDir("nmi");
        base = root.resolve("base");
        Files.createDirectories(base);
        Path bin = root.resolve("bin");
        Files.createDirectories(bin);
        Files.writeString(bin.resolve("hg"), "#!/bin/bash\nulimit -v 4000000\nexec " + ProcSupport.RUST + " \"$@\"\n");
        bin.resolve("hg").toFile().setExecutable(true);
        ProcessBuilder pb = ProcSupport.env(new ProcessBuilder("bash", "-c",
                "set -e; hg init --config format.use-persistent-nodemap=yes .; for i in $(seq 1 12); do echo $i >> a; echo $i > f$i; hg add -q; hg commit -m c$i; done"),
                base);
        pb.environment().put("PATH", bin + ":/usr/bin:/bin");
        ProcSupport.Out o = ProcSupport.run(pb, 120);
        assertThat(o.rc()).as(o.out()).isZero();
        assertThat(dataFile(base)).exists();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    private static String uid(Path repo) throws IOException {
        byte[] d = Files.readAllBytes(repo.resolve(".hg/store/00changelog.n"));
        return new String(d, 34, d[1] & 0xff, StandardCharsets.ISO_8859_1);
    }

    private static Path dataFile(Path repo) throws IOException {
        return repo.resolve(".hg/store/00changelog-" + uid(repo) + ".nd");
    }

    private interface Damage {
        void apply(Path repo) throws IOException;
    }

    private static void truncate(Path f, long drop) throws IOException {
        try (RandomAccessFile r = new RandomAccessFile(f.toFile(), "rw")) {
            r.setLength(Math.max(0, r.length() - drop));
        }
    }

    private static String hg(Path repo, String... args) throws Exception {
        ProcSupport.Out o = ProcSupport.hgWith(ProcSupport.RUST, repo, args);
        return o.rc() + ":" + o.out().strip().replace('\n', '|');
    }

    @Test
    void interruptedNodemapStatesReadSafelyAndAreRebuiltByTheNextWrite() throws Exception {
        Map<String, Damage> damages = new LinkedHashMap<>();
        damages.put("data cut 10 (docket claims more)", r -> truncate(dataFile(r), 10));
        damages.put("data cut to 0", r -> truncate(dataFile(r), Long.MAX_VALUE));
        damages.put("data deleted", r -> Files.delete(dataFile(r)));
        damages.put("data has extra tail (unused append)", r -> Files.write(dataFile(r), new byte[37], java.nio.file.StandardOpenOption.APPEND));
        damages.put("docket cut 5", r -> truncate(r.resolve(".hg/store/00changelog.n"), 5));
        damages.put("docket cut to 0", r -> truncate(r.resolve(".hg/store/00changelog.n"), Long.MAX_VALUE));
        damages.put("docket deleted (requirement stays)", r -> Files.delete(r.resolve(".hg/store/00changelog.n")));
        damages.put("docket data-length 3 short (not a block multiple)", r -> {
            byte[] d = Files.readAllBytes(r.resolve(".hg/store/00changelog.n"));
            d[17] = (byte) (d[17] - 3); // lower the low byte of the data-length column (bytes 10 to 17) by 3
            Files.write(r.resolve(".hg/store/00changelog.n"), d);
        });
        damages.put("stray new data file (dead txn leftover)", r -> Files.write(r.resolve(".hg/store/00changelog-deadbeef.nd"), new byte[100]));
        List<String> table = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        String baseLog = hg(base, "log", "-T", "{node}\\n");
        for (var d : damages.entrySet()) {
            Path a = root.resolve("a");
            Path b = root.resolve("b");
            SafeFiles.deleteTree(a);
            SafeFiles.deleteTree(b);
            ProcSupport.copyTree(base, a);
            ProcSupport.copyTree(base, b);
            d.getValue().apply(a);
            d.getValue().apply(b);
            String hLog = hg(a, "log", "-T", "{node}\\n");
            String hVerify = hg(a, "verify", "-q");
            String hCheck = hg(a, "debugnodemap", "--check");
            String libLog;
            try (Hg lib = Hg.open(b, ProcSupport.options())) {
                StringBuilder sb = new StringBuilder();
                try (var c = lib.log().setStart(lib.tip().call()).call()) {
                    for (var cs : c) {
                        sb.append(cs.node().toHex()).append('|');
                    }
                }
                libLog = sb.toString();
            } catch (HgException | io.github.search5.hg4j.errors.HgCursorException e) {
                libLog = "error " + e.getClass().getSimpleName();
            }
            boolean hgOk = hLog.startsWith("0:");
            if (hgOk && !libLog.startsWith("error")) {
                List<String> hn = new ArrayList<>(List.of(hLog.substring(2).split("\\|")));
                hn.removeIf(x -> !x.matches("[0-9a-f]{40}"));
                List<String> ln = new ArrayList<>(List.of(libLog.split("\\|")));
                hn.sort(null);
                ln.sort(null);
                if (!hn.equals(ln)) {
                    problems.add(d.getKey() + ": 읽기 결과가 hg 와 다름");
                }
            }
            String libWrite;
            try (Hg lib = Hg.open(b, ProcSupport.options())) {
                ProcSupport.libCommit(lib, lib.tip().call(), "next.txt", "next\n", null);
                libWrite = "ok";
            } catch (HgException e) {
                libWrite = "error " + e.kind();
            }
            String hWrite = null;
            Files.writeString(a.resolve("w"), "w\n");
            hWrite = hg(a, "commit", "-A", "-m", "w");
            String after = "-";
            if (libWrite.equals("ok")) {
                String v = hg(b, "verify", "-q");
                String c = hg(b, "debugnodemap", "--check");
                after = "verify " + v.substring(0, 1) + ", check " + c.substring(0, 1);
                if (!v.startsWith("0:") || !c.startsWith("0:")) {
                    problems.add(d.getKey() + ": 라이브러리 쓰기 뒤 verify=" + v + " check=" + c);
                }
            }
            table.add(d.getKey() + " | hg log " + (hgOk ? "ok" : trim(hLog)) + ", verify " + trim(hVerify) + ", check " + trim(hCheck) + ", commit "
                    + trim(hWrite) + " | lib log " + (libLog.startsWith("error") ? libLog : "ok") + ", commit " + libWrite + " (" + after + ")");
        }
        assertThat(baseLog).startsWith("0:");
        table.forEach(t -> System.out.println("V05 nodemap " + t));
        assertThat(problems).isEmpty();
    }

    private static String trim(String s) {
        return s.length() > 70 ? s.substring(0, 70) : s;
    }
}
