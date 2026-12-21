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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 17.3 {@code many-big}(M-2, M-3): 20 MiB 글 16개를 모두 줄 병합해야 하는 병합 한 번과, 파일마다 커밋 하나인 16개의 graft(미리 보기와 실행),
 * 같은 파일을 고친 400개 changeset 의 graft 연쇄.
 * 결과 글을 모두 힙에 들면 320 MiB 라 {@code -Xmx256m} 에서 못 돈다. 결과는 실제 hg {@code verify} 가 깨끗하고 파일마다 양쪽의 바꿈이 모두 든다.
 */
class MergeBigChainHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final int FILES = 16;
    private static final long SIZE = 20L << 20;
    private static final int LINE = 64;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** 줄마다 앞 8자리가 줄 번호라 모든 줄이 서로 다르다. 변형 1 은 첫 줄 첫 글자를, 변형 2 는 마지막 줄 첫 글자를 바꾸고(겹치지 않음), 변형 3 은 첫 줄과 마지막 줄의 첫 글자를 모두 바꾼다. */
    static FileContent generated(long size, long lineLen, int variant) {
        return () -> new InputStream() {
            long done;

            @Override
            public int read() {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
            }

            @Override
            public int read(byte[] buf, int off, int len) {
                if (done >= size) {
                    return -1;
                }
                int n = (int) Math.min(len, size - done);
                for (int i = 0; i < n; i++) {
                    long p = done + i;
                    long col = p % lineLen;
                    long line = p / lineLen;
                    byte c = col == lineLen - 1 ? (byte) '\n'
                            : col < 8 ? (byte) "0123456789abcdef".charAt((int) ((line >> (4 * (7 - col))) & 15))
                            : (byte) ('a' + (int) ((line + col / 4096) % 26));
                    if (col == 0 && ((variant == 1 && line == 0) || (variant == 2 && p == size - lineLen))) {
                        c = (byte) 'Z';
                    }
                    if (col == 0 && variant == 3 && (line == 0 || p == size - lineLen)) {
                        c = (byte) 'Z';
                    }
                    buf[off + i] = c;
                }
                done += n;
                return n;
            }
        };
    }

    /** 줄 번호가 {@code changed} 에 든 줄의 첫 글자만 'Z' 로 바꾼 글(변형 0 과 같은 줄 모양). */
    static FileContent changed(long size, long lineLen, java.util.function.LongPredicate changed) {
        return () -> new InputStream() {
            long done;

            @Override
            public int read() {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
            }

            @Override
            public int read(byte[] buf, int off, int len) {
                if (done >= size) {
                    return -1;
                }
                int n = (int) Math.min(len, size - done);
                for (int i = 0; i < n; i++) {
                    long p = done + i;
                    long col = p % lineLen;
                    long line = p / lineLen;
                    byte c = col == lineLen - 1 ? (byte) '\n'
                            : col < 8 ? (byte) "0123456789abcdef".charAt((int) ((line >> (4 * (7 - col))) & 15))
                            : (byte) ('a' + (int) ((line + col / 4096) % 26));
                    if (col == 0 && changed.test(line)) {
                        c = (byte) 'Z';
                    }
                    buf[off + i] = c;
                }
                done += n;
                return n;
            }
        };
    }

    static String sha256(FileContent c) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (InputStream in = c.open()) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) >= 0;) {
                md.update(buf, 0, n);
            }
        }
        return java.util.HexFormat.of().formatHex(md.digest());
    }

    /** 실제 hg 가 읽은 파일 내용의 SHA-256(힙에 모으지 않고 흘려 센다). */
    static String hgCatSha(Path repo, String node, String path) throws Exception {
        Process p = new ProcessBuilder("sh", "-c", "ulimit -v 4000000; HGRCPATH= exec /usr/bin/hg -R \"$0\" cat -r " + node + " \"path:$1\"",
                repo.toString(), path).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) >= 0;) {
                md.update(buf, 0, n);
            }
        }
        assertThat(p.waitFor()).isZero();
        return java.util.HexFormat.of().formatHex(md.digest());
    }

    private static String commit(Hg hg, ParentSpec parent, String msg, List<FileChange> changes) throws Exception {
        var c = hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN);
        for (FileChange ch : changes) {
            c.addChange(ch);
        }
        return c.call().node().toHex();
    }

    private static List<FileChange> all(int variant) {
        List<FileChange> l = new ArrayList<>();
        for (int i = 0; i < FILES; i++) {
            l.add(new FileChange.Put("f" + i + ".txt", generated(SIZE, LINE, variant), null));
        }
        return l;
    }

    @Test
    @Tag("heavy")
    void 큰_글_열여섯_개의_병합_한_번은_결과_글을_모두_들지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("mbc");
        String node;
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", all(0));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", all(1));
            List<FileChange> t = new ArrayList<>();
            for (int i = 0; i < FILES; i++) {
                t.add(new FileChange.Put("f" + i + ".txt", generated(SIZE, LINE, 2), null));
            }
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", t);
            MergeOutcome dry = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN)
                    .setDryRun(true).call();
            MergeOutcome run = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN).call();
            node = ((MergeOutcome.Created) run).node().toHex();
            assertThat(node).isEqualTo(((MergeOutcome.Created) dry).node().toHex());
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        // 모든 파일의 결과가 양쪽의 바꿈(첫 줄과 마지막 줄)을 모두 가진다: 실제 hg 가 읽은 내용의 SHA-256 이 기대 글과 같다
        long lines = SIZE / LINE;
        String want = sha256(changed(SIZE, LINE, l -> l == 0 || l == lines - 1));
        for (int i = 0; i < FILES; i++) {
            assertThat(hgCatSha(work.resolve("r"), node, "f" + i + ".txt")).as("f" + i).isEqualTo(want);
        }
        SafeFiles.deleteTree(work);
    }

    /**
     * 큰 파일 넷(20 MiB)을 번갈아 고치는 긴 graft. 새 개정 내용 기억 예산(48 MiB)보다 커서 앞 단계 결과를 다시 계산해야 해도
     * 단계 수에 따라 연쇄로 깊어지지 않고(12 단계가 {@code -Xmx256m} 과 시간 한도 안), 결과 글이 맞다.
     */
    @Test
    @Tag("heavy")
    @org.junit.jupiter.api.Timeout(240)
    void 큰_파일을_번갈아_고치는_긴_graft_의_시간() throws Exception {
        final int files = 4;
        final int steps = 12;
        long lines = SIZE / LINE;
        Path work = SafeFiles.newTempDir("mbc");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            List<FileChange> first = new ArrayList<>();
            List<FileChange> last = new ArrayList<>();
            for (int f = 0; f < files; f++) {
                first.add(new FileChange.Put("f" + f + ".txt", generated(SIZE, LINE, 0), null));
                last.add(new FileChange.Put("f" + f + ".txt", changed(SIZE, LINE, l -> l == lines - 1), null));
            }
            String base = commit(hg, new ParentSpec.Root(), "base", first);
            String dest = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "dest", last);
            List<NodeId> sources = new ArrayList<>();
            String parent = base;
            for (int k = 0; k < steps; k++) {
                int at = k;
                parent = commit(hg, new ParentSpec.Node(NodeId.fromHex(parent)), "s" + k, List.of(new FileChange.Put("f" + (k % files) + ".txt",
                        changed(SIZE, LINE, l -> l >= 1 && l <= at + 1 && (l - 1) % files == at % files), null)));
                sources.add(NodeId.fromHex(parent));
            }
            long t0 = System.nanoTime();
            GraftOutcome.Applied a = (GraftOutcome.Applied) hg.graft().setDestination(NodeId.fromHex(dest)).setSources(sources).call();
            System.out.println("graft " + steps + " steps " + (System.nanoTime() - t0) / 1_000_000 + " ms");
            String tip = a.steps().get(steps - 1).result().toHex();
            for (int f = 0; f < files; f++) {
                int file = f;
                assertThat(hgCatSha(work.resolve("r"), tip, "f" + f + ".txt")).as("f" + f).isEqualTo(
                        sha256(changed(SIZE, LINE, l -> l == lines - 1 || l >= 1 && l <= steps && (l - 1) % files == file)));
            }
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        SafeFiles.deleteTree(work);
    }

    @Test
    @Tag("heavy")
    void 파일마다_커밋_하나인_열여섯_graft_는_결과_글을_모두_들지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("mbc");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", all(0));
            String dest = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "dest", all(1));
            List<NodeId> sources = new ArrayList<>();
            for (int i = 0; i < FILES; i++) {
                sources.add(NodeId.fromHex(commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "s" + i,
                        List.of(new FileChange.Put("f" + i + ".txt", generated(SIZE, LINE, 2), null)))));
            }
            GraftOutcome dry = hg.graft().setDestination(NodeId.fromHex(dest)).setSources(sources).setDryRun(true).call();
            assertThat(dry).isInstanceOf(GraftOutcome.Applied.class);
            GraftOutcome run = hg.graft().setDestination(NodeId.fromHex(dest)).setSources(sources).call();
            GraftOutcome.Applied a = (GraftOutcome.Applied) run;
            assertThat(a.steps()).hasSize(FILES);
            assertThat(a.steps().stream().map(s -> s.result().toHex()).toList())
                    .isEqualTo(((GraftOutcome.Applied) dry).steps().stream().map(s -> s.result().toHex()).toList());
            // 파일 i 는 원본 i 를 옮긴 단계에서 양쪽의 바꿈을 얻는다: 마지막 결과에서 모든 파일이 첫 줄과 마지막 줄을 가진다
            long lines = SIZE / LINE;
            String want = sha256(changed(SIZE, LINE, l -> l == 0 || l == lines - 1));
            String tip = a.steps().get(FILES - 1).result().toHex();
            for (int i = 0; i < FILES; i++) {
                assertThat(hgCatSha(work.resolve("r"), tip, "f" + i + ".txt")).as("f" + i).isEqualTo(want);
            }
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        SafeFiles.deleteTree(work);
    }

    /**
     * 17.3 {@code many-commits}: 2 MiB 파일을 고친 400개 changeset 의 연쇄를 graft 한다(미리 보기, 실행). 단계마다 만든 글을 모두 모으면 800 MiB 라
     * -Xmx256m 에서 못 돈다. 목적지는 첫 줄 근처를 따로 고쳐 단계마다 줄 병합이 든다.
     */
    @Test
    @Tag("heavy")
    void 같은_파일을_고친_400개를_graft_해도_단계_글을_모두_들지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("mbc");
        int n = 400;
        long size = 2L << 20;
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", List.of(new FileChange.Put("a.txt", changed(size, LINE, l -> false), null)));
            String dest = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "dest",
                    List.of(new FileChange.Put("a.txt", changed(size, LINE, l -> l == 5), null)));
            List<NodeId> sources = new ArrayList<>();
            String parent = base;
            for (int k = 1; k <= n; k++) {
                int kk = k;
                parent = commit(hg, new ParentSpec.Node(NodeId.fromHex(parent)), "s" + k,
                        List.of(new FileChange.Put("a.txt", changed(size, LINE, l -> l >= 10 && (l - 10) % 70 == 0 && (l - 10) / 70 < kk), null)));
                sources.add(NodeId.fromHex(parent));
            }
            GraftOutcome dry = hg.graft().setDestination(NodeId.fromHex(dest)).setSources(sources).setDryRun(true).call();
            assertThat(dry).isInstanceOf(GraftOutcome.Applied.class);
            GraftOutcome run = hg.graft().setDestination(NodeId.fromHex(dest)).setSources(sources).call();
            GraftOutcome.Applied a = (GraftOutcome.Applied) run;
            assertThat(a.steps()).hasSize(n);
            assertThat(a.steps().stream().map(s -> s.result().toHex()).toList())
                    .isEqualTo(((GraftOutcome.Applied) dry).steps().stream().map(s -> s.result().toHex()).toList());
            String want = sha256(changed(size, LINE, l -> l == 5 || l >= 10 && (l - 10) % 70 == 0 && (l - 10) / 70 < n));
            assertThat(hgCatSha(work.resolve("r"), a.steps().get(n - 1).result().toHex(), "a.txt")).isEqualTo(want);
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        SafeFiles.deleteTree(work);
    }
}
