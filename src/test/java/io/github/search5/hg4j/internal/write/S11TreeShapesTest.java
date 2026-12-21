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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.format.ManifestEntry;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.model.PathEntry;
import io.github.search5.hg4j.model.TreeEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** S11 5.1 의 트리 모양: TR-8(파일 {@code a} 와 {@code a/x} 가 한 manifest 에 있음)과 12만 파일 트리와 150만 파일 트리(TR-5)와 max 없이 전체 받기. */
class S11TreeShapesTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /**
     * 트리는 게으르게 내므로 {@code setIncludeSize} 와 {@code setIncludeLastChange} 의 읽기 오류는
     * {@code call()} 이 아니라 항목을 받을 때 {@link io.github.search5.hg4j.errors.HgCursorException} 으로 나온다(입력 오류인 없는 폴더는 {@code call()}).
     */
    @Test
    void sizeAndLastChangeReadErrorsSurfaceAsCursorExceptionsWhenReceivingEntries() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            b.commit(Map.of("a", "file a\n".getBytes(StandardCharsets.UTF_8)), -1, -1, 1);
            Path index = b.root.resolve(".hg/store/data/a.i");
            assertThat(index).exists();
            Files.write(index, new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10});
            try (Hg h = Hg.open(b.root, options())) {
                NodeId tip = h.tip().call();
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.tree().setRevision(tip).setFolder("nosuch").call())
                        .isInstanceOf(io.github.search5.hg4j.errors.HgLookupException.class);
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setIncludeSize(true).call()) {
                    org.assertj.core.api.Assertions.assertThatThrownBy(() -> c.iterator().next())
                            .isInstanceOf(io.github.search5.hg4j.errors.HgCursorException.class);
                }
            }
        } finally {
            b.cleanup();
        }
    }

    @Test
    void fileAndFolderWithTheSameNameAreBothReported() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            b.commit(Map.of("a", "file a\n".getBytes(StandardCharsets.UTF_8), "b", "b\n".getBytes(StandardCharsets.UTF_8)), -1, -1, 1);
            int rev = b.commit(Map.of("a/x", "under a\n".getBytes(StandardCharsets.UTF_8)), 0, -1, 2);
            assertThat(rev).isEqualTo(1);
            try (Hg h = Hg.open(b.root, options())) {
                NodeId tip = h.tip().call();
                List<String> got = new ArrayList<>();
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setUnlimitedDepth().call()) {
                    for (TreeEntry e : c) {
                        got.add((e instanceof TreeEntry.Folder ? "d " : "f ") + e.path());
                    }
                }
                // 파일 a 와 폴더 a 가 둘 다(바이트 순서: a, a/, a/x, b)
                assertThat(got).containsExactly("f a", "d a", "f a/x", "f b");
                // 폴더 a 의 아래는 a/x 뿐
                List<String> under = new ArrayList<>();
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setFolder("a").setUnlimitedDepth().call()) {
                    for (TreeEntry e : c) {
                        under.add(e.path());
                    }
                }
                assertThat(under).containsExactly("a/x");
                // cat 은 파일 a, 폴더 경로의 cat 이 아니다
                assertThat(new String(h.cat().setRevision(tip).setPath("a").call(), StandardCharsets.UTF_8)).isEqualTo("file a\n");
                assertThat(new String(h.cat().setRevision(tip).setPath("a/x").call(), StandardCharsets.UTF_8)).isEqualTo("under a\n");
                // 항목 질의는 파일로 답한다
                PathEntry one = h.manifest().setRevision(tip).setPath("a").findOne();
                assertThat(one).isInstanceOf(PathEntry.File.class);
                assertThat(h.manifest().setRevision(tip).setPath("a/x").findOne()).isInstanceOf(PathEntry.File.class);
                // 목록과 크기와 마지막 변경
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setUnlimitedDepth().setIncludeSize(true).setIncludeLastChange(true).call()) {
                    int n = 0;
                    for (TreeEntry e : c) {
                        n++;
                        assertThat(e.path()).isNotEmpty();
                    }
                    assertThat(n).isEqualTo(4);
                }
                // 이어 받기: 열쇠 "a"(파일) 뒤에서 폴더 a/ 부터
                List<String> rest = new ArrayList<>();
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setUnlimitedDepth().setAfterKey("a").call()) {
                    for (TreeEntry e : c) {
                        rest.add(e.path());
                    }
                }
                assertThat(rest).containsExactly("a", "a/x", "b");
                // 깊이 1 은 파일 a 와 폴더 a 와 b
                List<String> top = new ArrayList<>();
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setDepth(1).call()) {
                    for (TreeEntry e : c) {
                        top.add(e.path());
                    }
                }
                assertThat(top).containsExactly("a", "a", "b");
            }
        } finally {
            b.cleanup();
        }
    }

    /** 파일 수만큼의 manifest 를 filelog 없이 만든다(트리는 filelog 를 읽지 않는다: TR-6). */
    private static void bigManifest(RepoBuilder b, int dirs, int perDir) throws Exception {
        try (Transaction tx = Transaction.open(b.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            List<ManifestEntry> entries = new ArrayList<>();
            List<byte[]> files = new ArrayList<>();
            for (int d = 0; d < dirs; d++) {
                for (int f = 0; f < perDir; f++) {
                    String p = String.format("dir%04d/sub%02d/file%05d.txt", d, f % 10, f);
                    byte[] node = new byte[20];
                    int v = d * perDir + f;
                    node[0] = (byte) (v >>> 16);
                    node[1] = (byte) (v >>> 8);
                    node[2] = (byte) v;
                    node[19] = 1;
                    entries.add(new ManifestEntry(p.getBytes(StandardCharsets.UTF_8), HexFormat.of().formatHex(node), ""));
                    files.add(p.getBytes(StandardCharsets.UTF_8));
                }
            }
            entries.sort((x, y) -> java.util.Arrays.compareUnsigned(x.path(), y.path()));
            byte[] mnode = sw.addRevision("00manifest.i", ManifestCodec.serialize(entries), -1, -1, 0);
            ChangesetData cd = new ChangesetData(HexFormat.of().formatHex(mnode), "t".getBytes(StandardCharsets.UTF_8), 1, 0, List.<ExtraEntry>of(),
                    files, "big tree".getBytes(StandardCharsets.UTF_8));
            sw.addRevision("00changelog.i", ChangesetCodec.serialize(cd), -1, -1, 0);
            tx.commit();
        }
    }

    @Test
    @Tag("heavy")
    void treeOf120000FilesStreamsAndPagesInSmallHeap() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            bigManifest(b, 120, 1000);
            try (Hg h = Hg.open(b.root, options())) {
                NodeId tip = h.tip().call();
                // max 없이 전체: 항목 수 120000 파일 + 폴더 120*(1+10)
                long files = 0;
                long folders = 0;
                String prev = "";
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setUnlimitedDepth().call()) {
                    for (TreeEntry e : c) {
                        if (e instanceof TreeEntry.Folder) {
                            folders++;
                        } else {
                            files++;
                        }
                        assertThat(e.sortKey().compareTo(prev)).isGreaterThan(0);
                        prev = e.sortKey();
                    }
                }
                assertThat(files).isEqualTo(120_000);
                assertThat(folders).isEqualTo(120 * 11);
                // 나눠 받기: 5000 개씩 이은 것이 한 번에 받은 것과 같다
                long total = 0;
                String after = "";
                int pages = 0;
                String last = null;
                while (true) {
                    int n = 0;
                    try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setUnlimitedDepth().setAfterKey(after).setMaxEntries(5000).call()) {
                        for (TreeEntry e : c) {
                            n++;
                            last = e.sortKey();
                        }
                    }
                    if (n == 0) {
                        break;
                    }
                    total += n;
                    after = last;
                    pages++;
                }
                assertThat(total).isEqualTo(files + folders);
                assertThat(pages).isEqualTo((int) Math.ceil((files + folders) / 5000.0));
                // 한 폴더만
                long one = 0;
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setFolder("dir0007").setUnlimitedDepth().call()) {
                    for (TreeEntry e : c) {
                        one++;
                    }
                }
                assertThat(one).isEqualTo(1000 + 10);
            }
        } finally {
            b.cleanup();
        }
    }

    /**
     * 파일 150만 개(manifest 약 85 MB)를 {@code -Xmx256m} 에서 최대 개수 없이 전부 받는다. 항목을 모아 두면(항목마다 키, 16진 글, 객체)
     * 힙이 넘치는 크기이므로 게으르게 만들어야 통과한다(S11 TR-5, TR-6, M-3; 의 "항목 수에 비례").
     */
    @Test
    @Tag("heavy")
    @Tag("heavyMargin")
    void treeOf1500000FilesWithoutMaxIsStreamed() throws Exception {
        RepoBuilder b = new RepoBuilder();
        Path text = Files.createTempFile(b.root.getParent(), "s11tree", ".mf");
        try {
            long length = 0;
            int dirs = 1500;
            int perDir = 1000;
            try (java.io.OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(text), 1 << 20)) {
                for (int d = 0; d < dirs; d++) {
                    for (int f = 0; f < perDir; f++) {
                        byte[] line = String.format("d%04d/f%06d\0%040x\n", d, f, (long) d * perDir + f + 1).getBytes(StandardCharsets.US_ASCII);
                        out.write(line);
                        length += line.length;
                    }
                }
            }
            try (Transaction tx = Transaction.open(b.layout(), "commit", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                byte[] mnode = sw.addRevisionFromFile("00manifest.i", text, length, -1, -1, 0);
                ChangesetData cd = new ChangesetData(HexFormat.of().formatHex(mnode), "t".getBytes(StandardCharsets.UTF_8), 1, 0,
                        List.<ExtraEntry>of(), List.of(), "huge tree".getBytes(StandardCharsets.UTF_8));
                sw.addRevision("00changelog.i", ChangesetCodec.serialize(cd), -1, -1, 0);
                tx.commit();
            }
            Files.delete(text);
            try (Hg h = Hg.open(b.root, options())) {
                NodeId tip = h.tip().call();
                long n = 0;
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setUnlimitedDepth().call()) {
                    for (TreeEntry e : c) {
                        n++;
                    }
                }
                assertThat(n).isEqualTo(1_500_000L + 1500);
                // 깊이 1 은 폴더 1500 개만
                long top = 0;
                try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setDepth(1).call()) {
                    for (TreeEntry e : c) {
                        top++;
                    }
                }
                assertThat(top).isEqualTo(1500);
            }
        } finally {
            Files.deleteIfExists(text);
            b.cleanup();
        }
    }
}
