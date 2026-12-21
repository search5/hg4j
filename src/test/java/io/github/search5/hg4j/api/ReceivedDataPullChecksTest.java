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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.ChangegroupWriter;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.exchange.Segment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.revlog.NodeHash;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * pull 과 unbundle 에 적용하는 받은 데이터의 검증(S08 R-51, D-10; S07 R-110, R-111). 입력은 이 시험이 changegroup 03 으로 직접 만든
 * bundle2 파일이고, 어긋나는 곳 하나만 다르다. 어긋나면 적용 전체를 취소하고 저장소는 그대로여야 한다(둘 다 같은 규칙). 받는 쪽 저장소는
 * 비어 있다. 정상 입력은 받는다(통제 사례).
 *
 * <p>의도한 차이(원본보다 엄격 허용): hg 의 pull 과 unbundle 은 여기서 거절하는 입력을 대부분 받고 {@code hg verify} 가 나중에 실패한다
 * (S07 R-110 의 관찰).
 */
class ReceivedDataPullChecksTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] ZERO = new byte[20];
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = SafeFiles.newTempDir("recv-pull-");
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(tmp);
    }

    // ------------------------------------------------------------------ changegroup 만들기

    private record E(byte[] node, byte[] p1, byte[] p2, byte[] link, int flags, byte[] text) {}

    /** 한 changeset(manifest 하나, 파일 개정 여럿)의 changegroup. 틀리게 만들 곳만 호출이 바꾼다. */
    private static final class Cg {
        final Map<String, E> files = new LinkedHashMap<>();
        final Map<String, byte[]> linkOverride = new LinkedHashMap<>();
        final Map<String, Integer> flagsOverride = new LinkedHashMap<>();
        String manifestText;
        byte[] manifestParent = ZERO;
        byte[] changesetParent = ZERO;
        boolean dropManifest;
        byte[] manifestNodeOverride;
        String manifestRefOverride;
        byte[] manifestLink;
        byte[] cnode;
        byte[] mnode;
        final List<String> order = new ArrayList<>();

        Cg file(String path, String text) {
            byte[] t = text.getBytes(StandardCharsets.ISO_8859_1);
            files.put(path, new E(NodeHash.of(ZERO, ZERO, t), ZERO, ZERO, null, 0, t));
            order.add(path);
            return this;
        }

        Cg lfsFile(String path, String pointerText, byte[] node) {
            files.put(path, new E(node, ZERO, ZERO, null, 0x2000, pointerText.getBytes(StandardCharsets.ISO_8859_1)));
            order.add(path);
            return this;
        }

        Cg manifest(String text) {
            manifestText = text;
            return this;
        }

        /** 파일 개정 항목을 changegroup 에 싣지 않는다(manifest 는 그 개정을 가리킨다). */
        Cg dropFile(String path) {
            order.remove(path);
            return this;
        }

        Cg fileLink(String path, byte[] link) {
            linkOverride.put(path, link);
            return this;
        }

        String autoManifest() {
            StringBuilder sb = new StringBuilder();
            files.keySet().stream().sorted().forEach(p -> sb.append(p).append('\0').append(HEX.formatHex(files.get(p).node())).append('\n'));
            return sb.toString();
        }

        /** changegroup 03 의 흐름. */
        byte[] build() throws Exception {
            byte[] mt = (manifestText != null ? manifestText : autoManifest()).getBytes(StandardCharsets.ISO_8859_1);
            mnode = manifestNodeOverride != null ? manifestNodeOverride : NodeHash.of(manifestParent, ZERO, mt);
            StringBuilder cs = new StringBuilder(manifestRefOverride != null ? manifestRefOverride : HEX.formatHex(mnode)).append("\nuser\n0 0\n");
            files.keySet().forEach(p -> cs.append(p).append('\n'));
            cs.append("\nmessage");
            byte[] ct = cs.toString().getBytes(StandardCharsets.ISO_8859_1);
            cnode = NodeHash.of(changesetParent, ZERO, ct);
            java.io.ByteArrayOutputStream po = new java.io.ByteArrayOutputStream();
            ChangegroupWriter cg = new ChangegroupWriter(po, 3);
            cg.startSegment(new Segment(Segment.Kind.CHANGELOG, new byte[0]));
            cg.addDelta(cnode, changesetParent, ZERO, ZERO, cnode, 0, full(ct));
            cg.startSegment(new Segment(Segment.Kind.MANIFEST, new byte[0]));
            if (!dropManifest) {
                cg.addDelta(mnode, manifestParent, ZERO, ZERO, manifestLink != null ? manifestLink : cnode, 0, full(mt));
            }
            for (String p : order) {
                E e = files.get(p);
                cg.startSegment(new Segment(Segment.Kind.FILE, p.getBytes(StandardCharsets.ISO_8859_1)));
                byte[] link = linkOverride.getOrDefault(p, cnode);
                cg.addDelta(e.node(), ZERO, ZERO, ZERO, link, flagsOverride.getOrDefault(p, e.flags()), full(e.text()));
            }
            cg.finish();
            return po.toByteArray();
        }
    }

    private static byte[] full(byte[] text) {
        return ByteBuffer.allocate(12 + text.length).putInt(0).putInt(0).putInt(text.length).put(text).array();
    }

    private static String line(String path, byte[] node, String flag) {
        return path + "\0" + HEX.formatHex(node) + flag + "\n";
    }

    private static byte[] nodeOf(String text) {
        return NodeHash.of(ZERO, ZERO, text.getBytes(StandardCharsets.ISO_8859_1));
    }

    // ------------------------------------------------------------------ 받기

    private enum Way { UNBUNDLE, PULL }

    /** {@code setVerifyReceived} 로 줄 값(S08 R-51b). 기본 true. */
    private boolean verify = true;

    private final java.util.concurrent.atomic.AtomicReference<byte[]> served = new java.util.concurrent.atomic.AtomicReference<>();
    private RemoteFixtures.HgServe serve;
    private TamperProxy proxy;

    /** pull 의 원격: 진짜 hg serve 앞의 프록시가 getbundle 의 changegroup 파트 내용을 {@code served} 로 바꾸고 다른 파트는 뺀다. */
    private int remotePort() throws Exception {
        if (proxy == null) {
            Path srv = tmp.resolve("srv");
            assertThat(TestHg.run(tmp, "init", srv.toString()).rc()).isZero();
            Files.writeString(srv.resolve("z"), "z\n");
            assertThat(TestHg.run(srv, "add", "z").rc()).isZero();
            assertThat(TestHg.run(srv, "commit", "-m", "z", "-d", "0 0", "-u", "t").rc()).isZero();
            serve = new RemoteFixtures.HgServe(tmp, srv, List.of());
            proxy = new TamperProxy(serve.port, Set.of(), Map.of(), "", 0).transform("getbundle", b -> {
                Bundle2Edit.Stream st = Bundle2Edit.parse(b);
                List<Bundle2Edit.P> keep = new ArrayList<>();
                for (Bundle2Edit.P p : st.parts()) {
                    if (p.type.equalsIgnoreCase("CHANGEGROUP")) {
                        p.set("version", "03");
                        p.payload = served.get();
                        keep.add(p);
                    }
                }
                return Bundle2Edit.write(new Bundle2Edit.Stream(st.params(), keep));
            });
        }
        return proxy.port;
    }

    @AfterEach
    void stopRemote() {
        if (proxy != null) {
            proxy.close();
        }
        if (serve != null) {
            serve.close();
        }
    }

    private Path emptyRepo(String name) throws Exception {
        Path dst = tmp.resolve(name);
        Hg.init().setDirectory(dst).call().close();
        return dst;
    }

    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(HgEnvironment.builder()
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).allow("127.0.0.1").build()).build()));
    }

    /** 받는다. 성공하면 null, 거절하면 글. */
    private String receive(Path repo, byte[] changegroup, Way way) throws Exception {
        try (Hg h = open(repo)) {
            if (way == Way.UNBUNDLE) {
                Path f = tmp.resolve("in-" + System.nanoTime() + ".hg");
                try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(f));
                        Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
                    try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "03")))) {
                        po.write(changegroup);
                    }
                    w.finish();
                }
                h.unbundle().setSource(f).setVerifyReceived(verify).call();
            } else {
                served.set(changegroup);
                h.pull().setSource("http://127.0.0.1:" + remotePort() + "/").setForce(true).setFetchObjects(false)
                        .setVerifyReceived(verify).call();
            }
            return null;
        } catch (Exception e) {
            if (System.getenv("DBG") != null) { e.printStackTrace(); }
            Throwable c = e.getCause();
            return String.valueOf(e.getMessage()) + (c == null ? "" : " <- " + c);
        }
    }

    private static List<String> storeListing(Path repo) throws Exception {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(repo.resolve(".hg/store"))) {
            s.filter(Files::isRegularFile).forEach(p -> {
                try {
                    out.add(repo.resolve(".hg/store").relativize(p) + ":" + Files.size(p));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
        }
        java.util.Collections.sort(out);
        return out;
    }

    /** 두 방법(unbundle, pull) 모두 거절하고 저장소가 그대로임을 확인한다. 거절 글을 돌려준다(unbundle 쪽). */
    private String rejected(String name, Cg cg) throws Exception {
        byte[] bytes = cg.build();
        String first = null;
        for (Way way : Way.values()) {
            Path repo = emptyRepo(name + "-" + way);
            List<String> before = storeListing(repo);
            String msg = receive(repo, bytes, way);
            assertThat(msg).as(name + " " + way + ": 거절").isNotNull();
            assertThat(storeListing(repo)).as(name + " " + way + ": 저장소 불변").isEqualTo(before);
            if (first == null) {
                first = msg;
            }
        }
        return first;
    }

    private void accepted(String name, Cg cg) throws Exception {
        byte[] bytes = cg.build();
        for (Way way : Way.values()) {
            Path repo = emptyRepo(name + "-" + way);
            String msg = receive(repo, bytes, way);
            if (msg != null) {
                fail(name + " " + way + ": 정상 입력이 거절됨: " + msg);
            }
        }
    }

    // ------------------------------------------------------------------ 시험

    // ------------------------------------------------------------------ setVerifyReceived(false) (S08 R-51b)

    @Test
    void 끄면_내용과_node_가_다른_개정을_그대로_저장한다_R51b() throws Exception {
        Cg fileNode = new Cg().file("a", "A\n");
        fileNode.files.put("a", new E(nodeOf("other\n"), ZERO, ZERO, null, 0, "A\n".getBytes(StandardCharsets.ISO_8859_1)));
        Cg manifestNode = new Cg().file("a", "A\n");
        manifestNode.manifestNodeOverride = nodeOf("not the manifest\n");
        Cg fileText = new Cg().file("a", "A\n");
        fileText.manifest(line("a", nodeOf("A\n"), ""));
        fileText.files.put("a", new E(nodeOf("A\n"), ZERO, ZERO, null, 0, "different\n".getBytes(StandardCharsets.ISO_8859_1)));
        int n = 0;
        for (Cg cg : new Cg[] {fileNode, manifestNode, fileText}) {
            byte[] bytes = cg.build();
            for (Way way : Way.values()) {
                verify = true;
                assertThat(receive(emptyRepo("on-" + n + "-" + way), bytes, way)).as("켠 기본값은 거절 " + n + " " + way).isNotNull();
                verify = false;
                Path repo = emptyRepo("off-" + n + "-" + way);
                assertThat(receive(repo, bytes, way)).as("끄면 받는다 " + n + " " + way).isNull();
                assertThat(storeListing(repo)).as("저장됨 " + n + " " + way).isNotEmpty();
            }
            n++;
        }
        verify = true;
    }

    @Test
    void 끄면_정상_입력도_받는다_R51b() throws Exception {
        verify = false;
        accepted("control-off", new Cg().file("a", "A\n").file("d/b", "B\n").file("a.c", "C\n"));
        verify = true;
    }

    @Test
    void 끈_상태에서도_구조_검사는_거절한다_R51b() throws Exception {
        verify = false;
        try {
            Cg noManifest = new Cg().file("a", "A\n");
            noManifest.dropManifest = true;
            rejected("off-missing-manifest", noManifest);
            rejected("off-missing-file", new Cg().file("a", "A\n").file("b", "B\n").dropFile("b"));
            Cg unsorted = new Cg().file("a", "A\n").file("b", "B\n");
            unsorted.manifest(line("b", nodeOf("B\n"), "") + line("a", nodeOf("A\n"), ""));
            rejected("off-unsorted", unsorted);
            rejected("off-conflict", new Cg().file("a", "A\n").file("a/b", "B\n"));
            Cg danger = new Cg();
            danger.file("ok", "A\n");
            byte[] t = "A\n".getBytes(StandardCharsets.ISO_8859_1);
            danger.files.put(".hg/x", new E(NodeHash.of(ZERO, ZERO, t), ZERO, ZERO, null, 0, t));
            danger.manifest(line(".hg/x", nodeOf("A\n"), "") + line("ok", nodeOf("A\n"), ""));
            rejected("off-dangerous-path", danger);
            Cg badFlags = new Cg().file("a", "A\n");
            badFlags.flagsOverride.put("a", 0x4000);
            rejected("off-flags", badFlags);
        } finally {
            verify = true;
        }
    }

    @Test
    void 정상_입력은_받는다() throws Exception {
        accepted("control", new Cg().file("a", "A\n").file("d/b", "B\n").file("a.c", "C\n"));
    }

    @Test
    void 받는_쪽에서_dot_hg_가_될_수_있는_경로는_거절한다_P1c() throws Exception {
        int n = 0;
        for (String path : new String[] {".h\u00adg/hgrc", "d/.hg\u200b/hgrc", ".hg::$INDEX_ALLOCATION/hgrc", "a\\.hg\\hgrc", "..\\x"}) {
            String latin = new String(path.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
            rejected("dothg-" + n++, new Cg().file(latin, "[hooks]\n"));
        }
        accepted("lookalike", new Cg().file("a:b", "1\n").file("c\\d", "2\n"));
    }

    @Test
    void 파일_내용과_node_가_다르면_거절한다_R110_1() throws Exception {
        Cg cg = new Cg().file("a", "A\n");
        cg.files.put("a", new E(nodeOf("other\n"), ZERO, ZERO, null, 0, "A\n".getBytes(StandardCharsets.ISO_8859_1)));
        rejected("bad-file-node", cg);
    }

    @Test
    void manifest_내용과_node_가_다르면_거절한다_R110_1() throws Exception {
        Cg cg = new Cg().file("a", "A\n");
        cg.manifestNodeOverride = nodeOf("not the manifest\n");
        rejected("bad-manifest-node", cg);
    }

    @Test
    void 파일_개정의_저장_글이_node_와_다르면_거절한다_R110_1() throws Exception {
        Cg cg = new Cg().file("a", "A\n");
        cg.manifest(line("a", nodeOf("A\n"), ""));
        cg.files.put("a", new E(nodeOf("A\n"), ZERO, ZERO, null, 0, "different\n".getBytes(StandardCharsets.ISO_8859_1)));
        rejected("file-text-differs", cg);
    }

    @Test
    void changeset_의_manifest_가_없으면_거절한다_R110_2() throws Exception {
        Cg cg = new Cg().file("a", "A\n");
        cg.dropManifest = true;
        rejected("missing-manifest", cg);
    }

    @Test
    void 부모와_달라진_항목의_파일_개정이_없으면_거절한다_R110_2() throws Exception {
        Cg cg = new Cg().file("a", "A\n").file("b", "B\n").dropFile("b");
        String msg = rejected("missing-file-revision", cg);
        assertThat(msg).contains("missing file data");
    }

    @Test
    void 이미_저장소에_있는_파일_개정을_가리키면_받는다_R110_2() throws Exception {
        Cg first = new Cg().file("a", "A\n");
        byte[] b1 = first.build();
        // 두 번째 changeset: 같은 파일 a(이미 있음, 싣지 않음)와 새 파일 b
        Cg second = new Cg().file("a", "A\n").file("b", "B\n").dropFile("a");
        second.changesetParent = first.cnode;
        second.manifestParent = first.mnode;
        byte[] b2 = second.build();
        for (Way way : Way.values()) {
            Path repo = emptyRepo("existing-" + way);
            assertThat(receive(repo, b1, way)).isNull();
            assertThat(receive(repo, b2, way)).as(way.toString()).isNull();
        }
    }

    @Test
    void 파일_개정의_linknode_가_이_changegroup_의_changeset_이_아니면_거절한다_R110_3() throws Exception {
        Cg first = new Cg().file("a", "A\n");
        byte[] b1 = first.build();
        Cg second = new Cg().file("g", "G\n");
        second.fileLink("g", first.cnode); // 저장소에는 있지만 이 요청에는 담기지 않은 changeset
        byte[] b2 = second.build();
        for (Way way : Way.values()) {
            Path repo = emptyRepo("link-" + way);
            assertThat(receive(repo, b1, way)).isNull();
            List<String> before = storeListing(repo);
            assertThat(receive(repo, b2, way)).as(way.toString()).isNotNull();
            assertThat(storeListing(repo)).isEqualTo(before);
        }
    }

    @Test
    void manifest_의_linknode_가_이_changegroup_의_changeset_이_아니면_거절한다_R110_3() throws Exception {
        Cg first = new Cg().file("a", "A\n");
        byte[] b1 = first.build();
        Cg second = new Cg().file("g", "G\n");
        second.manifestLink = first.cnode;
        byte[] b2 = second.build();
        for (Way way : Way.values()) {
            Path repo = emptyRepo("mlink-" + way);
            assertThat(receive(repo, b1, way)).isNull();
            List<String> before = storeListing(repo);
            assertThat(receive(repo, b2, way)).as(way.toString()).isNotNull();
            assertThat(storeListing(repo)).isEqualTo(before);
        }
    }

    @Test
    void manifest_항목이_정렬되지_않았으면_거절한다_R110_4() throws Exception {
        Cg cg = new Cg().file("a", "A\n").file("b", "B\n");
        cg.manifest(line("b", nodeOf("B\n"), "") + line("a", nodeOf("A\n"), ""));
        rejected("unsorted", cg);
    }

    @Test
    void manifest_에_같은_경로가_두_번_있으면_거절한다_R110_4() throws Exception {
        Cg cg = new Cg().file("a", "A\n");
        cg.manifest(line("a", nodeOf("A\n"), "") + line("a", nodeOf("A\n"), ""));
        rejected("duplicate", cg);
    }

    @Test
    void manifest_node_가_40자_소문자_16진이_아니면_거절한다_R110_4() throws Exception {
        for (String bad : new String[] {"Z".repeat(40), HEX.formatHex(nodeOf("A\n")).toUpperCase(), "ab".repeat(19) + "a"}) {
            Cg cg = new Cg().file("a", "A\n");
            cg.manifest("a\0" + bad + "\n");
            rejected("badhex-" + bad.hashCode(), cg);
        }
    }

    @Test
    void manifest_flags_는_x_l_이나_없음만_받는다_R110_4() throws Exception {
        for (String flag : new String[] {"y", "xx", "lx", " "}) {
            Cg cg = new Cg().file("a", "A\n");
            cg.manifest(line("a", nodeOf("A\n"), flag));
            rejected("badflag-" + flag.hashCode(), cg);
        }
        for (String flag : new String[] {"x", "l", ""}) {
            accepted("goodflag-" + flag, new Cg().file("a", "A\n").manifest(line("a", nodeOf("A\n"), flag)));
        }
    }

    @Test
    void 파일과_폴더가_같은_이름이면_거절한다_R110_4a() throws Exception {
        rejected("conflict-adjacent", new Cg().file("a", "A\n").file("a/b", "B\n"));
        rejected("conflict-apart", new Cg().file("a", "A\n").file("a.c", "C\n").file("a/b", "B\n"));
        rejected("conflict-deep", new Cg().file("x/a", "A\n").file("x/a.c", "C\n").file("x/a/b/c", "B\n"));
        Cg sym = new Cg().file("l", "target").file("l/x", "X\n");
        sym.manifest(line("l", nodeOf("target"), "l") + line("l/x", nodeOf("X\n"), ""));
        rejected("conflict-symlink", sym);
    }

    @Test
    void 대소문자만_다른_두_파일은_받는다_R110_4a() throws Exception {
        accepted("case-only", new Cg().file("A", "1\n").file("a", "2\n"));
    }

    @Test
    void 위험한_경로는_거절한다_R111() throws Exception {
        String[] bad = {".hg/x", "a/.hg/x", ".HG/x", "hg~1/x", ".hg./x", "a//b", "../x", "a/./b", "/x", "a/", "a\rb", "a\nb", ".hg‌/x"};
        for (String p : bad) {
            String path = p.contains("‌") ? new String(p.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1) : p;
            Cg cg = new Cg();
            cg.file("ok", "A\n");
            // 경로가 위험한 파일 개정과 그것을 가리키는 manifest 항목
            byte[] t = "A\n".getBytes(StandardCharsets.ISO_8859_1);
            cg.files.put(path, new E(NodeHash.of(ZERO, ZERO, t), ZERO, ZERO, null, 0, t));
            cg.order.add(path);
            cg.manifest(line("ok", nodeOf("A\n"), "") + line(path, nodeOf("A\n"), ""));
            rejected("path-" + p.hashCode(), cg);
        }
        for (String p : new String[] {"aux", "a:b", "a\\b", "x.", ".hgsub", ".hgsubstate", "a b", "hg~a", ".hgx"}) {
            accepted("pathok-" + p.hashCode(), new Cg().file(p, "A\n"));
        }
    }

    @Test
    void 파일_구간의_이름이_위험해도_거절한다_R111() throws Exception {
        // manifest 는 올바르고 파일 구간 이름만 위험하다(경로 검사는 구간 이름에도 적용)
        Cg cg = new Cg().file("ok", "A\n");
        byte[] t = "B\n".getBytes(StandardCharsets.ISO_8859_1);
        cg.files.put("a/.hg/x", new E(NodeHash.of(ZERO, ZERO, t), ZERO, ZERO, null, 0, t));
        cg.order.add("a/.hg/x");
        rejected("segment-path", cg);
    }

    @Test
    void LFS_표시_개정의_글이_포인터가_아니면_거절한다_R110_5() throws Exception {
        for (String bad : new String[] {"not a pointer\n", "version https://git-lfs.github.com/spec/v1\noid sha256:" + "ab".repeat(32) + "\n",
            "version https://git-lfs.github.com/spec/v1\nsize 5\n",
            "version https://git-lfs.github.com/spec/v1\noid sha256:" + "AB".repeat(32) + "\nsize 5\n",
            "version https://git-lfs.github.com/spec/v1\noid sha256:" + "ab".repeat(31) + "\nsize 5\n",
            "version https://git-lfs.github.com/spec/v1\noid sha256:" + "ab".repeat(32) + "\nsize abc\n", ""}) {
            Cg cg = new Cg().lfsFile("a", bad, nodeOf("x"));
            rejected("lfs-bad-" + bad.hashCode(), cg);
        }
    }

    @Test
    void 올바른_LFS_포인터는_객체가_없어도_받는다_R90() throws Exception {
        String ok = "version https://git-lfs.github.com/spec/v1\noid sha256:" + "ab".repeat(32) + "\nsize 5\n";
        accepted("lfs-ok-no-object", new Cg().lfsFile("a", ok, nodeOf("anything")));
    }

    private static String sha256(byte[] b) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void 저장소에_있는_LFS_객체의_내용에서_다시_계산한_node_가_다르면_거절한다_R110_1() throws Exception {
        byte[] content = "lfs content\n".getBytes(StandardCharsets.ISO_8859_1);
        String oid = sha256(content);
        String pointer = "version https://git-lfs.github.com/spec/v1\noid sha256:" + oid + "\nsize " + content.length + "\n";
        byte[] goodNode = NodeHash.of(ZERO, ZERO, content);
        // 객체가 저장소에 있는 상태에서: 맞는 node 는 받고, 다른 node 는 거절
        for (Way way : Way.values()) {
            Path repo = emptyRepo("lfsobj-ok-" + way);
            placeObject(repo, oid, content);
            byte[] good = new Cg().lfsFile("a", pointer, goodNode).build();
            assertThat(receive(repo, good, way)).as("good " + way).isNull();

            Path repo2 = emptyRepo("lfsobj-bad-" + way);
            placeObject(repo2, oid, content);
            List<String> before = storeListing(repo2);
            byte[] bad = new Cg().lfsFile("a", pointer, nodeOf("something else")).build();
            assertThat(receive(repo2, bad, way)).as("bad " + way).isNotNull();
            assertThat(storeListing(repo2)).isEqualTo(before);
        }
    }

    private static void placeObject(Path repo, String oid, byte[] content) throws Exception {
        Path f = repo.resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
        Files.createDirectories(f.getParent());
        Files.write(f, content);
    }

    /** changeset 첫 줄의 manifest 참조가 16진 40자가 아니면 거절한다. */
    @org.junit.jupiter.api.Test
    void aChangesetWhoseManifestReferenceIsNotHexIsRejected() throws Exception {
        int i = 0;
        for (String ref : new String[] {"z".repeat(40), "0123", "a".repeat(41), "", " " + "a".repeat(39)}) {
            Cg cg = new Cg().file("a", "a\n");
            cg.manifestRefOverride = ref;
            assertThat(rejected("nothex" + i++, cg)).as("[" + ref + "]").doesNotContain("NullPointer").doesNotContain("IndexOutOfBounds");
        }
    }

}
