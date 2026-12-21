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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * {@code journal.backupfiles} 의 줄 모양(S02 A-40, 14절 3번): 실제 hg 가 닫기 직전에 죽어 남긴 진짜 journal 을 바탕으로
 * 백업 목록을 손으로 고친 모양들(캐시 표시 1, 표시 없음, 첫 줄 판 번호, 위치 칸, 칸 수, 사본 없음, {@code ..} 경로, 빈 파일)을
 * 실제 hg {@code recover} 와 라이브러리 {@code recover} 에 같은 사본으로 먹여 결과를 견준다. 둘 다 성공하면 같은 저장소여야 하고
 * (캐시 표시 1 은 둘 다 0 처럼 복원), 라이브러리가 더 엄격하게 거절하는 것은 {@code STRICTER} 로 기록한다(원본보다 엄격, A-40).
 */
@Tag("serial")
class JournalBackupfilesShapesTest {
    private static Path root;
    private static Path dead;
    private static String killPoint;
    private static Map<String, byte[]> before;

    @BeforeAll
    static void setUp() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        root = SafeFiles.newTempDir("jbs");
        Path repo = root.resolve("r");
        Files.createDirectories(repo);
        assertThat(ProcSupport.hg(repo, "init").rc()).isZero();
        Files.writeString(repo.resolve("a"), "a\n");
        assertThat(ProcSupport.hg(repo, "commit", "-A", "-m", "one").rc()).isZero();
        assertThat(ProcSupport.hg(repo, "bookmark", "keep").rc()).isZero();
        before = ProcSupport.files(repo);
        Files.writeString(repo.resolve("a"), "a\nb\n");
        Files.writeString(repo.resolve("n"), "n\n");
        // 실제 hg 가 커밋 도중에 죽어 남긴 journal: 사본(fncache, branch, dirstate 등)이 실제로 쓰인 뒤 지점을 뒤에서부터 찾는다
        // (닫기 직전에 멈추면 backupfiles 에는 "없던 파일" 임시 항목뿐이라 캐시 표시가 든 사본 줄을 못 본다)
        List<String> cmd = ProcSupport.hgCommand("commit", "-A", "-m", "two");
        Path counting = root.resolve("counting");
        ProcSupport.copyTree(repo, counting);
        int total = ProcSupport.countMutations(counting, root.resolve("count.log"), cmd);
        Path found = null;
        for (int k = total; k >= 1 && found == null; k--) {
            Path c = root.resolve("try");
            SafeFiles.deleteTree(c);
            ProcSupport.copyTree(repo, c);
            ProcSupport.killedAt(c, root.resolve("k.log"), k, cmd);
            Path bf = c.resolve(".hg/store/journal.backupfiles");
            if (Files.exists(c.resolve(".hg/store/journal")) && Files.exists(bf)) {
                String t = Files.readString(bf, StandardCharsets.ISO_8859_1);
                if (t.contains("fncache") && Files.exists(c.resolve(".hg/store/journal.backup.fncache.bck")) && t.contains("dirstate")) {
                    found = c;
                    killPoint = k + "/" + total;
                }
            }
        }
        assertThat(found).as("사본이 든 backupfiles 가 남는 죽는 지점").isNotNull();
        repo = found;
        dead = repo;
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    private static String[] lines(Path repo) throws Exception {
        String t = new String(Files.readAllBytes(repo.resolve(".hg/store/journal.backupfiles")), StandardCharsets.ISO_8859_1);
        return t.split("\n", -1);
    }

    private static void write(Path repo, String text) throws Exception {
        Files.write(repo.resolve(".hg/store/journal.backupfiles"), text.getBytes(StandardCharsets.ISO_8859_1));
    }

    /** 목록의 한 줄마다 바꾼다(첫 줄은 그대로). */
    private static UnaryOperator<String> perEntry(UnaryOperator<String> f) {
        return text -> {
            String[] l = text.split("\n", -1);
            StringBuilder sb = new StringBuilder(l[0]).append('\n');
            for (int i = 1; i < l.length; i++) {
                if (!l[i].isEmpty()) {
                    sb.append(f.apply(l[i])).append('\n');
                }
            }
            return sb.toString();
        };
    }

    private static String field(String entry, int i, String repl) {
        String[] f = entry.split("\0", -1);
        f[i] = repl;
        return String.join("\0", f);
    }

    private record Outcome(boolean ok, String note, Map<String, byte[]> state) {}

    private Outcome hgRecover(Path copy) throws Exception {
        ProcSupport.Out o = ProcSupport.hg(copy, "recover");
        return new Outcome(o.rc() == 0, o.out().strip().replace('\n', '|'), ProcSupport.files(copy));
    }

    private Outcome libRecover(Path copy) throws Exception {
        try (Hg hg = Hg.open(copy, ProcSupport.options())) {
            hg.recover().call();
            return new Outcome(true, "ok", ProcSupport.files(copy));
        } catch (io.github.search5.hg4j.errors.HgException e) {
            return new Outcome(false, e.kind() + " " + e.getMessage(), ProcSupport.files(copy));
        }
    }

    @Test
    void handEditedBackupLists() throws Exception {
        String orig = new String(Files.readAllBytes(dead.resolve(".hg/store/journal.backupfiles")), StandardCharsets.ISO_8859_1);
        assertThat(orig).startsWith("2\n");
        assertThat(orig.split("\n")[1].split("\0", -1)).as("한 줄은 칸 넷: 위치, 파일, 사본, 캐시 표시").hasSize(4);
        assertThat(orig).as("실제 사본 줄이 있음").contains("journal.backup.fncache.bck");
        Map<String, UnaryOperator<String>> variants = new LinkedHashMap<>();
        variants.put("cache1-all", perEntry(e -> field(e, 3, "1")));
        variants.put("cache1-first-only", t -> {
            String[] l = t.split("\n", -1);
            l[1] = field(l[1], 3, "1");
            return String.join("\n", l);
        });
        variants.put("cache-missing(3 fields)", perEntry(e -> e.substring(0, e.lastIndexOf('\0'))));
        variants.put("cache-x", perEntry(e -> field(e, 3, "x")));
        variants.put("cache-2", perEntry(e -> field(e, 3, "2")));
        variants.put("version-1", t -> "1" + t.substring(1));
        variants.put("version-3", t -> "3" + t.substring(1));
        variants.put("version-9", t -> "9" + t.substring(1));
        variants.put("no-version-line", t -> t.substring(t.indexOf('\n') + 1));
        variants.put("location-foo", perEntry(e -> field(e, 0, "foo")));
        variants.put("location-empty", perEntry(e -> field(e, 0, "")));
        variants.put("extra-field", perEntry(e -> e + "\0z"));
        variants.put("backup-name-missing-file", perEntry(e -> field(e, 2, "no-such-backup.bck")));
        variants.put("path-dotdot", perEntry(e -> field(e, 1, "../outside")));
        variants.put("empty-file", t -> "");
        variants.put("only-version-line", t -> "2\n");
        variants.put("no-trailing-newline", t -> t.substring(0, t.length() - 1));
        List<String> table = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        for (var v : variants.entrySet()) {
            Path a = root.resolve("a-" + v.getKey().replaceAll("\\W", "_"));
            Path b = root.resolve("b-" + v.getKey().replaceAll("\\W", "_"));
            ProcSupport.copyTree(dead, a);
            ProcSupport.copyTree(dead, b);
            String edited = v.getValue().apply(orig);
            write(a, edited);
            write(b, edited);
            Outcome hg = hgRecover(a);
            Outcome lib = libRecover(b);
            boolean sameState = ProcSupport.diff(hg.state, lib.state) == null;
            String cls = hg.ok && lib.ok ? (sameState ? "SAME" : "DIFF-STATE") : !hg.ok && !lib.ok ? "BOTH-REFUSE" : hg.ok ? "STRICTER" : "LENIENT";
            table.add(v.getKey() + " | hg " + (hg.ok ? "ok" : "refuse") + " (" + trim(hg.note) + ") | lib " + (lib.ok ? "ok" : "refuse") + " ("
                    + trim(lib.note) + ") | " + cls);
            // 끝 줄바꿈 없는 줄 버림(A-84)의 알려진 차이: hg 는 마지막 줄을 읽어 그 파일을 되돌리고 라이브러리는 버린다(그 줄의 파일만 다르다)
            String[] origLines = orig.split("\n");
            String[] lastEntry = origLines[origLines.length - 1].split("\0", -1);
            String lastKey = (lastEntry[0].equals("plain") ? "" : "store/") + lastEntry[1];
            String stateDiff = ProcSupport.diff(hg.state, lib.state);
            boolean knownTornLine = v.getKey().equals("no-trailing-newline") && cls.equals("DIFF-STATE") && stateDiff != null
                    && stateDiff.lines().allMatch(l -> l.startsWith(lastKey + " "));
            if ((cls.equals("DIFF-STATE") || cls.equals("LENIENT")) && !knownTornLine) {
                problems.add(table.get(table.size() - 1) + "\n" + ProcSupport.diff(hg.state, lib.state));
            }
            if (v.getKey().startsWith("cache1")) {
                assertThat(hg.ok).as("hg 는 캐시 표시 1 을 0 처럼 복원 " + hg.note).isTrue();
                assertThat(lib.ok).as("라이브러리도 " + lib.note).isTrue();
                assertThat(ProcSupport.diff(before, lib.state)).as("작업 전과 같다").isNull();
                assertThat(ProcSupport.diff(before, hg.state)).isNull();
            }
        }
        // 필요한 사본 파일이 없어진 경우(사본이 지워짐, A-40 의 "목록의 사본이 없음"): 이름을 바꾼 변형이 아니라 실제 파일을 지운다
        for (String bck : new String[] {"store/journal.backup.fncache.bck", "journal.backup.branch.bck"}) {
            Path a = root.resolve("a-del-" + bck.replace('/', '_'));
            Path b = root.resolve("b-del-" + bck.replace('/', '_'));
            ProcSupport.copyTree(dead, a);
            ProcSupport.copyTree(dead, b);
            boolean existed = Files.deleteIfExists(a.resolve(".hg").resolve(bck)) & Files.deleteIfExists(b.resolve(".hg").resolve(bck));
            Outcome hg = hgRecover(a);
            Outcome lib = libRecover(b);
            boolean same = ProcSupport.diff(hg.state, lib.state) == null;
            table.add("delete " + bck + " (existed " + existed + ") | hg " + (hg.ok ? "ok" : "refuse") + " (" + trim(hg.note) + ") | lib "
                    + (lib.ok ? "ok" : "refuse") + " (" + trim(lib.note) + ") | " + (hg.ok == lib.ok ? (same ? "SAME" : "DIFF-STATE") : hg.ok ? "STRICTER" : "LENIENT")
                    + " journal after: hg " + Files.exists(a.resolve(".hg/store/journal")) + ", lib " + Files.exists(b.resolve(".hg/store/journal")));
        }
        System.out.println("V05 backupfiles bookmarks now " + Files.readString(dead.resolve(".hg/bookmarks")).strip() + " vs copy "
                + Files.readString(dead.resolve(".hg/journal.backup.bookmarks.bck")).strip() + " vs before "
                + new String(before.get("bookmarks"), StandardCharsets.UTF_8).strip());
        System.out.println("V05 backupfiles kill point " + killPoint + " original " + orig.replace("\0", "<NUL>").replace("\n", "<LF>"));
        table.forEach(l -> System.out.println("V05 backupfiles " + l));
        assertThat(problems).isEmpty();
    }

    private static String trim(String s) {
        return s.length() > 90 ? s.substring(0, 90) : s;
    }
}
