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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import vectors.SafeFiles;

/**
 * 전원 손실 모사(S02 14절 1번, V05): 실제 hg 와 이 라이브러리가 저장소를 바꾸는 도중에 {@code strace} 로 N 번째 파일 변경 호출에서
 * SIGKILL 을 보낸다(쓰기, 이름 바꾸기, 지우기, 자르기, 링크, 폴더의 모든 호출을 하나씩). 죽은 뒤에는
 * (1) {@code journal} 이 있으면 실제 hg 의 {@code recover} 와 라이브러리의 {@code recover} 가 같은 저장소(허용 차이 제외)가 되고 작업 전과 같고 {@code verify} 가
 * 깨끗하며 이어서 라이브러리와 hg 가 쓸 수 있다. (2) 없으면 작업 전이거나 후이고 {@code verify} 가 깨끗하며 남은 낡은 잠금을 두 쪽 모두 깨고 쓴다.
 * 작업 전 상태와 두 번째 쓰기가 같은 결과인지만 보므로 죽는 지점이 시스템 호출 단위로 어긋나도 불변식은 같다.
 */
@Tag("serial")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PowerLossKillTest {
    private enum Flavor { PLAIN, NOSTORE, NODEMAP, MERGE, MERGE_NODEMAP, MERGE_NOSTORE }

    private static Path root;
    private static final Map<String, Path> PRISTINE = new java.util.HashMap<>();
    private static final List<String> FAILURES = new ArrayList<>();

    @BeforeAll
    static void setUp() throws Exception {
        assumeThat(ProcSupport.hgAvailable() && ProcSupport.straceAvailable()).isTrue();
        root = SafeFiles.newTempDir("pl");
        for (String[] b : new String[][] {{"bin", ProcSupport.HG}, {"rbin", ProcSupport.RUST}}) {
            Path bin = root.resolve(b[0]);
            Files.createDirectories(bin);
            Files.writeString(bin.resolve("hg"), "#!/bin/bash\nulimit -v 4000000\nexec " + b[1] + " \"$@\"\n");
            bin.resolve("hg").toFile().setExecutable(true);
        }
    }

    private static String bin(Flavor f) {
        return f == Flavor.NODEMAP || f == Flavor.MERGE_NODEMAP ? ProcSupport.RUST : ProcSupport.HG;
    }

    /** 흐름별 작업 전 저장소(실제 hg 가 만든 두 개정과 북마크, 작업 사본에 올리지 않은 변경 둘; withUndo 면 라이브러리 커밋을 하나 더 해 undo 가 있다). */
    private static Path pristine(Flavor f, boolean withUndo) throws Exception {
        String key = f + (withUndo ? "+undo" : "");
        Path done = PRISTINE.get(key);
        if (done != null) {
            return done;
        }
        Path dir = root.resolve("pristine-" + key);
        Files.createDirectories(dir);
        String init = switch (f) {
            case PLAIN -> "hg init .";
            case NOSTORE -> "hg init --config format.usestore=false --config format.dotencode=false --config format.usefncache=false .";
            case NODEMAP, MERGE_NODEMAP -> "hg init --config format.use-persistent-nodemap=yes .";
            case MERGE -> "hg init .";
            case MERGE_NOSTORE -> "hg init --config format.usestore=false --config format.dotencode=false --config format.usefncache=false .";
        };
        // 병합 흐름(V20): 개정 0 base, 1 left(a 의 앞 줄, 새 파일 둘), 2 right(a 의 뒷 줄, 새 파일 하나, 북마크 keep); 작업 사본에 올리지 않은 변경 둘(recover 뒤 hg 커밋 시험용)
        String script = f == Flavor.MERGE || f == Flavor.MERGE_NODEMAP || f == Flavor.MERGE_NOSTORE
                ? "set -e; " + init + "; seq 1 20 > a; mkdir d; echo x>d/x; hg add; hg commit -m base -d '0 0'; "
                        + "sed -i 's/^2$/LEFT/' a; echo l>d/l; echo L>Left.TXT; hg add; hg commit -m left -d '0 0'; hg up -q 0; "
                        + "sed -i 's/^18$/RIGHT/' a; echo r>d/r; hg add; hg commit -m right -d '0 0'; hg bookmark keep; echo wc>>a; echo n>d/new; hg add d/new"
                : "set -e; " + init + "; echo a>a; mkdir d; echo x>d/x; hg add; "
                        + "hg commit -m one; echo b>>a; echo y>>d/x; hg commit -m two; hg bookmark keep; "
                        + (withUndo ? "echo z>z; hg add z; hg commit -m three; " : "") + "echo c>>a; echo n>d/new; hg add d/new";
        ProcessBuilder pb = ProcSupport.env(new ProcessBuilder("bash", "-c", script), dir);
        pb.environment().put("PATH", root.resolve(f == Flavor.NODEMAP || f == Flavor.MERGE_NODEMAP ? "rbin" : "bin") + ":/usr/bin:/bin");
        ProcSupport.Out o = ProcSupport.run(pb, 60);
        assertThat(o.rc()).as(o.out()).isZero();
        if (f == Flavor.NODEMAP || f == Flavor.MERGE_NODEMAP) {
            assertThat(Files.readString(dir.resolve(".hg/store/requires"))).contains("persistent-nodemap");
        }
        if (f == Flavor.NOSTORE || f == Flavor.MERGE_NOSTORE) {
            assertThat(Files.exists(dir.resolve(".hg/store"))).as("store 없는 저장소").isFalse();
        }
        PRISTINE.put(key, dir);
        return dir;
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    /** {@code rollbackLike}: journal 이 남으면 되돌리기를 끝까지 밀어 마친 상태(작업 후)가 기대 상태다(A-39, 두 hg 와 라이브러리 모두 recover 가 rollback 을 완료한다). */
    private record Writer(String name, Function<Path, List<String>> command, boolean jvm, boolean rollbackLike) {
        Writer(String name, Function<Path, List<String>> command, boolean jvm) {
            this(name, command, jvm, false);
        }

        Writer rollback() {
            return new Writer(name, command, jvm, true);
        }
    }

    private static Writer hg(Flavor f, String name, String... args) {
        return new Writer(name, repo -> ProcSupport.hgCommandWith(bin(f), args), false);
    }

    private static Writer lib(String name, String... args) {
        return new Writer(name, repo -> ProcSupport.javaCommand(ProcSupport.Child.class,
                concat(args[0], repo.toString(), java.util.Arrays.copyOfRange(args, 1, args.length))), true);
    }

    private static String[] concat(String first, String second, String[] rest) {
        String[] out = new String[rest.length + 2];
        out[0] = first;
        out[1] = second;
        System.arraycopy(rest, 0, out, 2, rest.length);
        return out;
    }

    /** 한 저장소 사본을 만든다. */
    private Path fresh(Flavor f, boolean undo, String label) throws Exception {
        Path p = root.resolve(label);
        SafeFiles.deleteTree(p);
        ProcSupport.copyTree(pristine(f, undo), p);
        return p;
    }

    private String hgOut(Flavor f, Path repo, String... args) throws Exception {
        ProcSupport.Out o = ProcSupport.hgWith(bin(f), repo, args);
        assertThat(o.rc()).as(String.join(" ", args) + " " + o.out()).isZero();
        return o.out();
    }

    private static int step(Writer w, int total) {
        // 같은 쓰기 층을 다시 지나는 덧붙인 흐름(extra-)은 시험 시간을 줄이려고 지점을 40곳까지만 본다
        int cap = w.jvm ? Integer.parseInt(System.getenv().getOrDefault("V05_MAXPOINTS", w.name.startsWith("extra-") ? "40" : "140")) : 1000;
        return Math.max(1, (total + cap - 1) / cap);
    }

    /** 한 작업의 모든 죽는 지점을 시험한다. 요약 한 줄을 돌려준다. */
    private String sweep(Flavor f, boolean undo, Writer w) throws Exception {
        String hgBin = bin(f);
        Path counting = fresh(f, undo, "count-" + w.name);
        int total = ProcSupport.countMutations(counting, root.resolve("count-" + w.name + ".log"), w.command.apply(counting));
        assertThat(total).as("세기").isGreaterThan(10);
        Path prist = pristine(f, undo);
        Map<String, byte[]> before = ProcSupport.files(prist);
        Map<String, byte[]> expectedAfterJournal = before;
        if (w.rollbackLike) {
            Path done = fresh(f, undo, "done-" + w.name);
            assertThat(ProcSupport.run(ProcSupport.env(new ProcessBuilder(w.command.apply(done)), done), 120).rc()).isZero();
            expectedAfterJournal = ProcSupport.files(done);
            SafeFiles.deleteTree(done);
        }
        String baseTip = hgOut(f, prist, "log", "-r", "tip", "-T", "{node}");
        int journals = 0;
        int survivedBefore = 0;
        int survivedAfter = 0;
        int cases = 0;
        int st = step(w, total);
        for (int k = 1; k <= total; k += st) {
            cases++;
            String label = f + (undo ? "+undo " : " ") + w.name + "@" + k + "/" + total;
            Path r = fresh(f, undo, "k-" + w.name);
            int rc = ProcSupport.killedAt(r, root.resolve("k.log"), k, w.command.apply(r));
            boolean journal = Files.exists(r.resolve(".hg/store/journal")) || Files.exists(r.resolve(".hg/journal"));
            if (journal) {
                journals++;
                checkJournal(f, label, r, expectedAfterJournal);
            } else {
                String tip = hgOutQuiet(hgBin, r, "log", "-r", "tip", "-T", "{node}");
                if (tip == null) {
                    FAILURES.add(label + ": journal 없는데 hg log 실패");
                } else if (tip.equals(baseTip)) {
                    survivedBefore++;
                } else {
                    survivedAfter++;
                }
                checkNoJournal(f, label, r, tip);
            }
            SafeFiles.deleteTree(r);
            if (rc != 137 && rc != -9 && rc != 0) {
                FAILURES.add(label + ": 뜻밖의 종료 상태 " + rc);
            }
        }
        SafeFiles.deleteTree(counting);
        String line = f + (undo ? "+undo " : " ") + "죽는 지점 " + w.name + ": 호출 " + total + "번 중 " + cases + "곳(간격 " + st + "): journal 남음 "
                + journals + ", 없고 전 " + survivedBefore + ", 없고 후 " + survivedAfter;
        System.out.println("V05 " + line);
        return line;
    }

    private String hgOutQuiet(String bin, Path repo, String... args) throws Exception {
        ProcSupport.Out o = ProcSupport.hgWith(bin, repo, args);
        return o.rc() == 0 ? o.out() : null;
    }

    private static String nodemapCheck(Flavor f, Path repo) throws Exception {
        if (f != Flavor.NODEMAP && f != Flavor.MERGE_NODEMAP) {
            return null;
        }
        ProcSupport.Out o = ProcSupport.hgWith(ProcSupport.RUST, repo, "debugnodemap", "--check");
        return o.rc() == 0 ? null : "debugnodemap --check rc=" + o.rc() + " " + o.out().strip();
    }

    /** journal 이 남은 모양: hg recover 와 라이브러리 recover 가 같고 작업 전과 같다. */
    private void checkJournal(Flavor f, String label, Path r, Map<String, byte[]> before) throws Exception {
        String hgBin = bin(f);
        Path a = root.resolve("rec-hg");
        Path b = root.resolve("rec-lib");
        SafeFiles.deleteTree(a);
        SafeFiles.deleteTree(b);
        ProcSupport.copyTree(r, a);
        ProcSupport.copyTree(r, b);
        ProcSupport.Out ro = ProcSupport.hgWith(hgBin, a, "recover");
        if (ro.rc() != 0) {
            FAILURES.add(label + ": hg recover 실패 rc=" + ro.rc() + " " + ro.out().strip());
        }
        try (Hg hg = Hg.open(b, ProcSupport.options())) {
            hg.recover().call();
        } catch (Exception e) {
            FAILURES.add(label + ": 라이브러리 recover 실패 " + e);
            return;
        }
        boolean nm = f == Flavor.NODEMAP || f == Flavor.MERGE_NODEMAP;
        String d = ProcSupport.diff(ProcSupport.files(a), ProcSupport.files(b), nm);
        if (d != null) {
            FAILURES.add(label + ": hg recover 와 라이브러리 recover 가 다름\n" + d);
        }
        String d2 = ProcSupport.diff(before, ProcSupport.files(b), nm);
        if (d2 != null) {
            FAILURES.add(label + ": 라이브러리 recover 결과가 작업 전과 다름\n" + d2);
        }
        for (Path x : new Path[] {a, b}) {
            ProcSupport.Out v = ProcSupport.hgWith(hgBin, x, "verify", "-q");
            if (v.rc() != 0 || !v.out().isBlank()) {
                FAILURES.add(label + ": recover 뒤 verify 실패 " + x.getFileName() + " " + v.out().strip());
            }
            String nc = nodemapCheck(f, x);
            if (nc != null) {
                FAILURES.add(label + ": recover 뒤 " + x.getFileName() + " " + nc);
            }
        }
        // 이어서 쓰기: 라이브러리는 b 에, hg 는 a 에
        try (Hg hg = Hg.open(b, ProcSupport.options())) {
            ProcSupport.libCommit(hg, hg.tip().call(), "after.txt", "after\n", null);
        } catch (Exception e) {
            FAILURES.add(label + ": recover 뒤 라이브러리 커밋 실패 " + e);
        }
        ProcSupport.Out hc = ProcSupport.hgWith(hgBin, a, "commit", "-m", "after");
        if (hc.rc() != 0) {
            FAILURES.add(label + ": recover 뒤 hg 커밋 실패 " + hc.out().strip());
        }
        for (Path x : new Path[] {a, b}) {
            ProcSupport.Out hv = ProcSupport.hgWith(hgBin, x, "verify", "-q");
            if (hv.rc() != 0 || !hv.out().isBlank()) {
                FAILURES.add(label + ": recover 뒤 쓰기 뒤 verify 실패 " + x.getFileName() + " " + hv.out().strip());
            }
            String nc = nodemapCheck(f, x);
            if (nc != null) {
                FAILURES.add(label + ": recover 뒤 쓰기 뒤 " + x.getFileName() + " " + nc);
            }
        }
    }

    /** journal 이 없는 모양: 작업 전이거나 후, verify 깨끗, 읽기가 hg 와 같고, 낡은 잠금을 두 쪽이 깨고 쓴다. */
    private void checkNoJournal(Flavor f, String label, Path r, String tip) throws Exception {
        String hgBin = bin(f);
        ProcSupport.Out v = ProcSupport.hgWith(hgBin, r, "verify", "-q");
        if (v.rc() != 0 || !v.out().isBlank()) {
            FAILURES.add(label + ": journal 없음, verify 실패 " + v.out().strip());
        }
        String nc0 = nodemapCheck(f, r);
        if (nc0 != null) {
            FAILURES.add(label + ": journal 없음, " + nc0);
        }
        try (Hg hg = Hg.open(r, ProcSupport.options()).includingSecret()) {
            NodeId t = hg.tip().call();
            if (tip != null && !t.toString().equals(tip)) {
                FAILURES.add(label + ": 라이브러리 tip " + t + " 와 hg tip " + tip + " 이 다름");
            }
        } catch (Exception e) {
            FAILURES.add(label + ": 라이브러리 읽기 실패 " + e);
        }
        Path a = root.resolve("nj-hg");
        Path b = root.resolve("nj-lib");
        SafeFiles.deleteTree(a);
        SafeFiles.deleteTree(b);
        ProcSupport.copyTree(r, a);
        ProcSupport.copyTree(r, b);
        try (Hg hg = Hg.open(b, ProcSupport.options())) {
            ProcSupport.libCommit(hg, hg.tip().call(), "next.txt", "next\n", null);
        } catch (Exception e) {
            FAILURES.add(label + ": 죽은 뒤 라이브러리 커밋 실패 " + e);
        }
        ProcSupport.Out hc = ProcSupport.hgWith(hgBin, a, "commit", "-m", "next", "-A");
        if (hc.rc() != 0 && !hc.out().contains("nothing changed")) {
            FAILURES.add(label + ": 죽은 뒤 hg 커밋 실패 rc=" + hc.rc() + " " + hc.out().strip());
        }
        for (Path x : new Path[] {a, b}) {
            ProcSupport.Out vv = ProcSupport.hgWith(hgBin, x, "verify", "-q");
            if (vv.rc() != 0 || !vv.out().isBlank()) {
                FAILURES.add(label + ": 죽은 뒤 쓰기 뒤 verify 실패 " + x.getFileName() + " " + vv.out().strip());
            }
            String nc = nodemapCheck(f, x);
            if (nc != null) {
                FAILURES.add(label + ": 죽은 뒤 쓰기 뒤 " + x.getFileName() + " " + nc);
            }
        }
    }

    private static void report(String summary) {
        assertThat(FAILURES).as(summary).isEmpty();
    }

    private void run(Flavor f, boolean undo, Writer w) throws Exception {
        FAILURES.clear();
        report(sweep(f, undo, w));
    }

    @Test
    @Order(1)
    void hgCommitWithActiveBookmarkKilledAtEveryMutation() throws Exception {
        run(Flavor.PLAIN, false, hg(Flavor.PLAIN, "hgcommit", "commit", "-m", "n"));
    }

    @Test
    @Order(2)
    void libraryCommitKilledAtEveryMutation() throws Exception {
        run(Flavor.PLAIN, false, lib("libcommit", "commit", "newfile.txt"));
    }

    @Test
    @Order(3)
    void libraryBookmarkKilledAtEveryMutation() throws Exception {
        run(Flavor.PLAIN, false, lib("libbookmark", "bookmark", "extra"));
    }

    @Test
    @Order(4)
    void libraryPhaseChangeKilledAtEveryMutation() throws Exception {
        run(Flavor.PLAIN, false, lib("libphase", "phase"));
    }

    @Test
    @Order(5)
    void hgPhaseChangeKilledAtEveryMutation() throws Exception {
        run(Flavor.PLAIN, false, hg(Flavor.PLAIN, "hgphase", "phase", "-s", "-f", "."));
    }

    @Test
    @Order(6)
    void libraryRollbackKilledAtEveryMutation() throws Exception {
        run(Flavor.PLAIN, true, lib("librollback", "rollback").rollback());
    }

    @Test
    @Order(7)
    void hgRollbackKilledAtEveryMutationLeavesAStateTheLibraryEitherRefusesOrReadsConsistently() throws Exception {
        // hg 의 rollback 은 journal 없이 제자리에서 자르므로 죽으면 반쯤 된 저장소가 남을 수 있다: A-91 의 표지가 쓰기를 거절하는지 본다
        Flavor f = Flavor.PLAIN;
        Writer w = hg(f, "hgrollback", "rollback", "-f");
        Path counting = fresh(f, true, "count-hgrollback");
        int total = ProcSupport.countMutations(counting, root.resolve("count-hgrollback.log"), w.command.apply(counting));
        FAILURES.clear();
        int refused = 0;
        int wrote = 0;
        for (int k = 1; k <= total; k++) {
            Path r = fresh(f, true, "k-hgrollback");
            ProcSupport.killedAt(r, root.resolve("k.log"), k, w.command.apply(r));
            String label = "hgrollback@" + k + "/" + total;
            ProcSupport.Out v = ProcSupport.hg(r, "verify", "-q");
            boolean broken = v.rc() != 0 && v.out().lines().anyMatch(l -> !l.isBlank() && !l.startsWith("warning") && !l.contains("working parent")
                    && !l.contains("marked as tracked") && !l.contains("encountered") && !l.contains("dirstate"));
            try (Hg hg = Hg.open(r, ProcSupport.options())) {
                ProcSupport.libCommit(hg, hg.tip().call(), "n.txt", "n\n", null);
                wrote++;
                if (broken) {
                    FAILURES.add(label + ": hg verify 가 깨졌는데(" + v.out().strip().replace('\n', ' ') + ") 라이브러리가 쓰기를 받음");
                }
            } catch (io.github.search5.hg4j.errors.HgException e) {
                refused++;
            }
            SafeFiles.deleteTree(r);
        }
        System.out.println("V05 PLAIN+undo hgrollback 호출 " + total + "번: 라이브러리 쓰기 거절 " + refused + ", 받음 " + wrote);
        assertThat(FAILURES).isEmpty();
    }

    @Test
    @Order(8)
    void storeLessRepositoryHgCommitKilledAtEveryMutation() throws Exception {
        run(Flavor.NOSTORE, false, hg(Flavor.NOSTORE, "nostore-hgcommit", "commit", "-m", "n"));
    }

    @Test
    @Order(9)
    void storeLessRepositoryLibraryCommitKilledAtEveryMutation() throws Exception {
        run(Flavor.NOSTORE, false, lib("nostore-libcommit", "commit", "newfile.txt"));
    }

    @Test
    @Order(10)
    void storeLessRepositoryLibraryRollbackKilledAtEveryMutation() throws Exception {
        run(Flavor.NOSTORE, true, lib("nostore-librollback", "rollback").rollback());
    }

    @Test
    @Order(11)
    void persistentNodemapRepositoryHgCommitKilledAtEveryMutation() throws Exception {
        assumeThat(Files.isExecutable(Path.of(ProcSupport.RUST))).isTrue();
        run(Flavor.NODEMAP, false, hg(Flavor.NODEMAP, "nodemap-hgcommit", "commit", "-m", "n"));
    }

    @Test
    @Order(12)
    void persistentNodemapRepositoryLibraryCommitKilledAtEveryMutation() throws Exception {
        assumeThat(Files.isExecutable(Path.of(ProcSupport.RUST))).isTrue();
        run(Flavor.NODEMAP, false, lib("nodemap-libcommit", "commit", "newfile.txt"));
    }

    @Test
    @Order(13)
    void persistentNodemapRepositoryLibraryRollbackKilledAtEveryMutation() throws Exception {
        assumeThat(Files.isExecutable(Path.of(ProcSupport.RUST))).isTrue();
        run(Flavor.NODEMAP, true, lib("nodemap-librollback", "rollback").rollback());
    }

    /** V20: 병합 쓰기를 모든 변경 호출에서 죽여도 journal 이 남으면 hg recover 와 라이브러리 recover 가 같고 작업 전과 같다. */
    private void mergeSweep(Flavor f, String name) throws Exception {
        Path prist = pristine(f, false);
        String p1 = hgOut(f, prist, "log", "-r", "1", "-T", "{node}");
        String p2 = hgOut(f, prist, "log", "-r", "2", "-T", "{node}");
        run(f, false, lib(name, "merge", p1, p2));
    }

    @Test
    @Order(14)
    void libraryMergeKilledAtEveryMutation() throws Exception {
        mergeSweep(Flavor.MERGE, "libmerge");
    }

    @Test
    @Order(15)
    void persistentNodemapRepositoryLibraryMergeKilledAtEveryMutation() throws Exception {
        assumeThat(Files.isExecutable(Path.of(ProcSupport.RUST))).isTrue();
        mergeSweep(Flavor.MERGE_NODEMAP, "nodemap-libmerge");
    }

    /** squash, graft, store 없는 저장소의 병합도 같은 불변식. */
    private void sweepOperation(Flavor f, String name, String operation) throws Exception {
        Path prist = pristine(f, false);
        String p1 = hgOut(f, prist, "log", "-r", "1", "-T", "{node}");
        String p2 = hgOut(f, prist, "log", "-r", "2", "-T", "{node}");
        run(f, false, lib(name, operation, p1, p2));
        assertThat(FAILURES).isEmpty();
    }

    @Test
    @Order(16)
    void librarySquashKilledAtEveryMutation() throws Exception {
        sweepOperation(Flavor.MERGE, "extra-libsquash", "squash");
    }

    @Test
    @Order(17)
    void libraryGraftKilledAtEveryMutation() throws Exception {
        sweepOperation(Flavor.MERGE, "extra-libgraft", "graft");
    }

    @Test
    @Order(18)
    void storelessRepositoryLibraryMergeKilledAtEveryMutation() throws Exception {
        sweepOperation(Flavor.MERGE_NOSTORE, "extra-nostore-libmerge", "merge");
    }

    /** 훅이 도는 중에 라이브러리 JVM 이 죽는 경우(share 저장소 포함). recover 뒤 작업 전과 같다. */
    @Test
    @Order(19)
    void libraryMergeKilledWhileAHookRuns() throws Exception {
        for (boolean share : new boolean[] {false, true}) {
            for (String hook : new String[] {"pretxncommit", "pretxnclose"}) {
                Path source = fresh(Flavor.MERGE, false, "hk-" + share + hook);
                String p1 = hgOut(Flavor.MERGE, source, "log", "-r", "1", "-T", "{node}");
                String p2 = hgOut(Flavor.MERGE, source, "log", "-r", "2", "-T", "{node}");
                Path target = source;
                if (share) {
                    target = root.resolve("hk-share-" + hook);
                    hgOut(Flavor.MERGE, source, "--config", "extensions.share=", "share", "-q", "-U", ".", target.toString());
                }
                Map<String, byte[]> before = ProcSupport.files(source);
                Files.writeString(target.resolve(".hg/hgrc"), "[hooks]\n" + hook + " = kill -9 $PPID\n",
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                before = share ? before : ProcSupport.files(source);
                ProcSupport.Out o = ProcSupport.java(ProcSupport.Child.class, "merge", target.toString(), p1, p2);
                assertThat(o.rc()).as(share + " " + hook + " " + o.out()).isEqualTo(137);
                assertThat(Files.exists(source.resolve(".hg/store/journal"))).as(share + " " + hook).isTrue();
                try (Hg hg = Hg.open(target, ProcSupport.options())) {
                    hg.recover().call();
                }
                assertThat(ProcSupport.diff(before, ProcSupport.files(source))).as(share + " " + hook).isNull();
                assertThat(hgOut(Flavor.MERGE, source, "verify", "-q")).isBlank();
            }
        }
    }
}
