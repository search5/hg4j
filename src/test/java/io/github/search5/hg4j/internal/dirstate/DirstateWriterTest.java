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
package io.github.search5.hg4j.internal.dirstate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S01 14.5: writing dirstate-v2. Invariants are checked by an independent checker; reading is verified with this library and with two builds of real hg. */
class DirstateWriterTest {
    private static final String[] SLOW = {"--config", "storage.dirstate-v2.slow-path=allow", "--config",
        "storage.revlog.persistent-nodemap.slow-path=allow"};

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static DirstateEntry e(String path, boolean w, boolean p1, boolean p2, String copy) {
        return new DirstateEntry(b(path), w, p1, p2, copy == null ? null : b(copy));
    }

    private static RepoLayout newV2Repo(Path work, String name) throws Exception {
        Path repo = work.resolve(name);
        Files.createDirectories(repo.resolve(".hg"));
        Files.writeString(repo.resolve(".hg/requires"), "dirstate-v2\nrevlogv1\nstore\nfncache\ndotencode\n");
        Files.createDirectories(repo.resolve(".hg/store"));
        return RepoLayout.open(repo);
    }

    private static List<String> described(List<DirstateEntry> es) {
        List<String> out = new ArrayList<>();
        for (DirstateEntry x : es) {
            out.add(new String(x.path(), StandardCharsets.UTF_8) + ":" + x.bits() + ":"
                    + (x.copySource() == null ? "" : new String(x.copySource(), StandardCharsets.UTF_8)));
        }
        out.sort(null);
        return out;
    }

    /** An independent checker that walks the data file: ordering, counts, descendant counts and intermediate directory nodes. */
    private static void checkInvariants(Path hgDir, int expectEntries, int expectCopies) throws IOException {
        byte[] docket = Files.readAllBytes(hgDir.resolve("dirstate"));
        ByteBuffer d = ByteBuffer.wrap(docket);
        assertThat(docket.length).isEqualTo(125 + (docket[124] & 0xff));
        String id = new String(docket, 125, docket[124] & 0xff, StandardCharsets.US_ASCII);
        assertThat(id).matches("[0-9a-f]{8}");
        byte[] data = Files.readAllBytes(hgDir.resolve("dirstate." + id));
        assertThat((long) data.length).isEqualTo(d.getInt(120) & 0xffffffffL);
        assertThat(d.getInt(92)).as("안 쓰는 바이트").isZero();
        assertThat(Arrays.copyOfRange(docket, 100, 120)).as("ignore 해시").isEqualTo(new byte[20]);
        ByteBuffer n = ByteBuffer.wrap(data);
        int[] totals = new int[2];
        long[] sub = walk(n, data, d.getInt(76), d.getInt(80), "", totals);
        assertThat(totals[0]).as("항목 있는 노드 수").isEqualTo(expectEntries).isEqualTo(d.getInt(84));
        assertThat(totals[1]).as("복사 원본 있는 노드 수").isEqualTo(expectCopies).isEqualTo(d.getInt(88));
        assertThat(sub[0]).isEqualTo(expectEntries);
    }

    /** Returns {number of nodes with entries (everything under this array), tracked count}. */
    private static long[] walk(ByteBuffer n, byte[] data, long pos, long count, String parentPath, int[] totals) {
        long entries = 0;
        long tracked = 0;
        byte[] prevBase = null;
        for (long i = 0; i < count; i++) {
            int o = (int) (pos + i * 44);
            int pp = n.getInt(o);
            int pl = n.getShort(o + 4) & 0xffff;
            int bs = n.getShort(o + 6) & 0xffff;
            String full = new String(data, pp, pl, StandardCharsets.UTF_8);
            assertThat(full).startsWith(parentPath);
            byte[] base = Arrays.copyOfRange(data, pp + bs, pp + pl);
            assertThat(bs == 0 ? 0 : new String(data, pp, bs, StandardCharsets.UTF_8).length()).isEqualTo(parentPath.length());
            if (prevBase != null) {
                assertThat(Arrays.compareUnsigned(prevBase, base)).as("형제는 마지막 이름 조각의 바이트 순: " + full).isLessThan(0);
            }
            prevBase = base;
            int flags = n.getShort(o + 30) & 0xffff;
            boolean hasEntry = (flags & 7) != 0;
            int cl = n.getShort(o + 12) & 0xffff;
            if (hasEntry) {
                totals[0]++;
                entries++;
                tracked += (flags & 1) != 0 ? 1 : 0;
                if (cl > 0) {
                    totals[1]++;
                }
            } else {
                assertThat(cl).isZero();
            }
            long cc = n.getInt(o + 18) & 0xffffffffL;
            long[] sub = cc == 0 ? new long[2] : walk(n, data, n.getInt(o + 14) & 0xffffffffL, cc, full + "/", totals);
            if (cc == 0) {
                assertThat(hasEntry).as("자식 없는 노드는 항목이다: " + full).isTrue();
            }
            assertThat(n.getInt(o + 22) & 0xffffffffL).as("항목 있는 후손 " + full).isEqualTo(sub[0]);
            assertThat(n.getInt(o + 26) & 0xffffffffL).as("작업추적 후손 " + full).isEqualTo(sub[1]);
            entries += sub[0];
            tracked += sub[1];
        }
        return new long[] {entries, tracked};
    }

    @Test
    void 항목을_쓰고_다시_읽으면_같고_불변식을_지킨다() throws Exception {
        Path work = SafeFiles.newTempDir("dsw");
        try {
            RepoLayout l = newV2Repo(work, "r");
            byte[] p1 = new byte[20];
            Arrays.fill(p1, (byte) 7);
            byte[] p2 = new byte[20];
            List<DirstateEntry> es = List.of(e("a", true, true, false, null), e("a.b", true, false, false, "a"),
                    e("a-b/c/d", true, true, true, null), e("a/x/y/z", false, true, false, null), e("z", true, false, true, null),
                    e("é/유니", true, true, false, null), e("a0", true, false, false, "a.b"));
            // a cannot be both a file and a directory, so another name is used instead of a/...
            List<DirstateEntry> ok = new ArrayList<>(es);
            ok.removeIf(x -> new String(x.path(), StandardCharsets.UTF_8).startsWith("a/"));
            ok.add(e("q/x/y/z", false, true, false, null));
            DirstateWriter.write(l, p1, p2, ok);
            assertThat(Dirstate.readParents(l)[0]).isEqualTo(p1);
            assertThat(described(Dirstate.readEntries(l))).isEqualTo(described(ok));
            checkInvariants(l.hgDir(), ok.size(), 2);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 다시_쓰면_새_ID_의_새_파일이고_옛_데이터_파일은_지워진다() throws Exception {
        Path work = SafeFiles.newTempDir("dsw");
        try {
            RepoLayout l = newV2Repo(work, "r");
            byte[] z = new byte[20];
            DirstateWriter.write(l, z, z, List.of(e("a", true, false, false, null)));
            String first = onlyDataFile(l.hgDir());
            DirstateWriter.write(l, z, z, List.of(e("a", true, true, false, null), e("b", true, false, false, null)));
            String second = onlyDataFile(l.hgDir());
            assertThat(second).isNotEqualTo(first);
            assertThat(described(Dirstate.readEntries(l))).containsExactly("a:110:", "b:100:");
            try (Stream<Path> s = Files.list(l.hgDir())) {
                assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("dirstate")).sorted().toList())
                        .as("도킷, 데이터 파일 하나, 임시 파일 없음").hasSize(2);
            }
            DirstateWriter.write(l, z, z, List.of());
            assertThat(Dirstate.readEntries(l)).isEmpty();
            checkInvariants(l.hgDir(), 0, 0);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aFailedWriteLeavesNeitherAPartialDataFileNorATemporaryDocketAndKeepsTheOldState() throws Exception {
        Path work = SafeFiles.newTempDir("dsw");
        try {
            RepoLayout l = newV2Repo(work, "r");
            byte[] z = new byte[20];
            DirstateWriter.write(l, z, z, List.of(e("a", true, false, false, null)));
            String before = onlyDataFile(l.hgDir());
            DirstateWriter.injectWriteFailure = true;
            try {
                assertThatThrownBy(() -> DirstateWriter.write(l, z, z, List.of(e("b", true, false, false, null))))
                        .isInstanceOf(IOException.class).hasMessageContaining("injected");
            } finally {
                DirstateWriter.injectWriteFailure = false;
            }
            assertThat(onlyDataFile(l.hgDir())).as("the old data file is the only one").isEqualTo(before);
            try (Stream<Path> s = Files.list(l.hgDir())) {
                assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("dirstate")).sorted().toList()).hasSize(2);
            }
            assertThat(described(Dirstate.readEntries(l))).containsExactly("a:100:");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aTemporaryDocketThatAlreadyExistsIsNotRemovedByTheFailedCall() throws Exception {
        Path work = SafeFiles.newTempDir("dsw");
        try {
            RepoLayout l = newV2Repo(work, "r");
            byte[] z = new byte[20];
            DirstateWriter.write(l, z, z, List.of(e("a", true, false, false, null)));
            String before = onlyDataFile(l.hgDir());
            Path foreign = l.hgDir().resolve("dirstate.tmp-00112233");
            Files.writeString(foreign, "someone else");
            DirstateWriter.injectId = "00112233";
            try {
                assertThatThrownBy(() -> DirstateWriter.write(l, z, z, List.of(e("b", true, false, false, null))))
                        .isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
            } finally {
                DirstateWriter.injectId = null;
            }
            assertThat(foreign).as("a file that this call did not create stays").hasContent("someone else");
            assertThat(l.hgDir().resolve("dirstate.00112233")).as("the data file this call created is removed").doesNotExist();
            assertThat(onlyDataFile(l.hgDir())).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static String onlyDataFile(Path hgDir) throws IOException {
        try (Stream<Path> s = Files.list(hgDir)) {
            List<String> l = s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("dirstate.") && !n.startsWith("dirstate.tmp-")).toList();
            assertThat(l).hasSize(1);
            return l.get(0);
        }
    }

    @Test
    void 잘못된_입력과_요구_없는_저장소는_거절하고_아무것도_쓰지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("dsw");
        try {
            RepoLayout l = newV2Repo(work, "r");
            byte[] z = new byte[20];
            assertThatThrownBy(() -> DirstateWriter.write(l, z, z, List.of(e("a", true, false, false, null), e("a", true, true, false, null))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> DirstateWriter.write(l, z, z, List.of(e("a", true, false, false, null), e("a/b", true, false, false, null))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> DirstateWriter.write(l, z, z, List.of(e("a/b", true, false, false, null), e("a", true, false, false, null))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> DirstateWriter.write(l, z, z, List.of(e("a//b", true, false, false, null)))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> DirstateWriter.write(l, z, z, List.of(e("a", false, false, false, null)))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> DirstateWriter.write(l, new byte[19], z, List.of())).isInstanceOf(IllegalArgumentException.class);
            assertThat(l.hgDir().resolve("dirstate")).doesNotExist();
            try (Stream<Path> s = Files.list(l.hgDir())) {
                assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("dirstate")).toList()).isEmpty();
            }
            Path v1 = work.resolve("v1");
            Files.createDirectories(v1.resolve(".hg"));
            Files.writeString(v1.resolve(".hg/requires"), "revlogv1\nstore\n");
            assertThatThrownBy(() -> DirstateWriter.write(RepoLayout.open(v1), z, z, List.of())).hasMessageContaining("dirstate-v2");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 무작위_항목_수천_개도_불변식을_지키고_다시_읽으면_같다() throws Exception {
        Path work = SafeFiles.newTempDir("dsw");
        try {
            RepoLayout l = newV2Repo(work, "r");
            Random r = new Random(14);
            String[] parts = {"a", "a.b", "a-b", "a0", "b", "é", "유", "z", "A", "_", "x y", "~1"};
            Set<String> files = new TreeSet<>();
            Set<String> dirs = new HashSet<>();
            List<DirstateEntry> es = new ArrayList<>();
            for (int i = 0; i < 4000; i++) {
                int depth = 1 + r.nextInt(4);
                StringBuilder sb = new StringBuilder();
                boolean bad = false;
                for (int k = 0; k < depth; k++) {
                    if (k > 0) {
                        sb.append('/');
                    }
                    sb.append(parts[r.nextInt(parts.length)]).append(r.nextInt(3) == 0 ? Integer.toString(r.nextInt(40)) : "");
                    if (files.contains(sb.toString()) && k < depth - 1) {
                        bad = true;
                    }
                }
                String p = sb.toString();
                if (bad || files.contains(p) || dirs.contains(p)) {
                    continue;
                }
                for (int k = p.indexOf('/'); k >= 0; k = p.indexOf('/', k + 1)) {
                    dirs.add(p.substring(0, k));
                }
                files.add(p);
                String copy = r.nextInt(10) == 0 ? "src/" + i : null;
                int bits = 1 + r.nextInt(7);
                es.add(e(p, (bits & 1) != 0, (bits & 2) != 0, (bits & 4) != 0, copy));
            }
            // drops file entries whose name later became a directory
            List<DirstateEntry> clean = new ArrayList<>();
            for (DirstateEntry x : es) {
                String p = new String(x.path(), StandardCharsets.UTF_8);
                if (!dirs.contains(p)) {
                    clean.add(x);
                }
            }
            int cc = 0;
            for (DirstateEntry x : clean) {
                cc += x.copySource() != null ? 1 : 0;
            }
            clean.sort(Comparator.comparing(x -> new String(x.path(), StandardCharsets.UTF_8)));
            java.util.Collections.shuffle(clean, r);
            DirstateWriter.write(l, new byte[20], new byte[20], clean);
            assertThat(described(Dirstate.readEntries(l))).isEqualTo(described(clean));
            checkInvariants(l.hgDir(), clean.size(), cc);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static String run(String hg, Path cwd, boolean slow, String... args) throws Exception {
        List<String> a = new ArrayList<>();
        a.addAll(List.of(args));
        if (slow) {
            a.addAll(List.of(SLOW));
        }
        TestHg.Out o = TestHg.runWith(hg, cwd, a.toArray(String[]::new));
        assertThat(o.rc()).as(String.join(" ", a) + "\n" + o.out()).isZero();
        return o.out();
    }

    /** The state character and name from debugstate (mode, size and time are dropped), and the copy lines. */
    private static List<String> stateNames(String hg, Path cwd, boolean slow) throws Exception {
        List<String> out = new ArrayList<>();
        for (String line : run(hg, cwd, slow, "debugstate").split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("copy: ")) {
                out.add(line);
            } else {
                out.add(line.substring(0, 1) + " " + line.substring(line.lastIndexOf(' ') + 1));
            }
        }
        out.sort(null);
        return out;
    }

    @Test
    void 실제_hg_두_판이_이_라이브러리가_쓴_dirstate_를_읽고_같은_상태를_답한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available() && TestHg.rustAvailable());
        Path work = SafeFiles.newTempDir("dsw");
        try {
            String rust = TestHg.RUST;
            run(rust, work, false, "init", "--config", "format.use-dirstate-v2=yes", "r");
            Path repo = work.resolve("r");
            for (String f : new String[] {"a", "a.b", "a-b/c/d", "z", "d/e/f", "d/g"}) {
                Files.createDirectories(repo.resolve(f).getParent());
                Files.writeString(repo.resolve(f), f + "\n");
            }
            run(rust, repo, false, "add", ".");
            run(rust, repo, false, "commit", "-m", "m1");
            Files.writeString(repo.resolve("a"), "changed\n");
            run(rust, repo, false, "cp", "z", "zz");
            run(rust, repo, false, "mv", "d/g", "d/h");
            run(rust, repo, false, "rm", "a.b");
            Files.writeString(repo.resolve("new"), "n\n");
            run(rust, repo, false, "add", "new");
            Files.writeString(repo.resolve("untracked"), "u\n");

            String statusBefore = run(rust, repo, false, "status", "-A");
            List<String> stateBefore = stateNames(rust, repo, false);
            RepoLayout l = RepoLayout.open(repo);
            byte[][] parents = Dirstate.readParents(l);
            List<DirstateEntry> entries = Dirstate.readEntries(l);
            String oldData = onlyDataFile(l.hgDir());
            DirstateWriter.write(l, parents[0], parents[1], entries);
            assertThat(onlyDataFile(l.hgDir())).isNotEqualTo(oldData);
            checkInvariants(l.hgDir(), entries.size(), 2);

            for (String hg : new String[] {rust, "/usr/bin/hg"}) {
                boolean slow = hg.equals("/usr/bin/hg");
                assertThat(stateNames(hg, repo, slow)).as("debugstate " + hg).isEqualTo(stateBefore);
                assertThat(run(hg, repo, slow, "status", "-A")).as("status -A " + hg).isEqualTo(statusBefore);
                assertThat(run(hg, repo, slow, "verify", "-q")).as("verify " + hg).isEmpty();
            }
            // the library can also read the dirstate that hg rewrites after our write
            run(rust, repo, false, "commit", "-m", "m2");
            assertThat(described(Dirstate.readEntries(RepoLayout.open(repo)))).isNotEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
