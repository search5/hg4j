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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * R3-25 (S10 B-70 to B-74): the effect of abnormally shaped {@code obsstore} records (a record that is its own successor,
 * unknown flag bits, an infinite timestamp, a single parent, duplicate or empty metadata keys, no metadata, unknown
 * predecessors and successors, the null node) on the hidden computation matches a real hg 7.2. The test only checks whether the
 * single revision 2 gets hidden. Requires a real {@code hg}.
 */
@Tag("serial")
class ObsstoreInputsHgTest {
    private static final String HG = "/usr/bin/hg";
    private Path root;
    private Path repo;
    private String n2;

    private String hg(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "x", HG, "--config", "experimental.evolution=all"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(false);
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("HGUSER", "t <t@x>");
        pb.environment().put("HGRCPATH", "");
        pb.environment().put("LC_ALL", "C.UTF-8");
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        p.getErrorStream().readAllBytes();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return p.exitValue() == 0 ? new String(out, StandardCharsets.UTF_8).trim() : "ERROR";
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(Files.isExecutable(Path.of(HG))).isTrue();
        root = SafeFiles.newTempDir("pin");
        repo = root.resolve("r");
        Files.createDirectories(repo);
        hg("init");
        for (int i = 0; i < 3; i++) {
            Files.writeString(repo.resolve("f" + i), i + "\n");
            hg("add", "f" + i);
            hg("commit", "-m", "c" + i, "-d", "0 0"); // pins the node, so the commit hash stays stable
        }
        n2 = hg("log", "-r", "2", "-T", "{node}");
        hg("update", "-r", "0", "-q");
        assertThat(hg("log", "-T", "{rev} ")).isEqualTo("2 1 0");
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private String ours() throws Exception {
        RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
        StringBuilder sb = new StringBuilder();
        List<Integer> revs = new ArrayList<>();
        for (int r : st.visibleRevs(io.github.search5.hg4j.HgScope.INCLUDING_SECRET)) {
            revs.add(r);
        }
        for (int i = revs.size() - 1; i >= 0; i--) {
            sb.append(sb.length() == 0 ? "" : " ").append(revs.get(i));
        }
        return sb.toString();
    }

    private void same(String what) throws Exception {
        assertThat(ours()).as(what).isEqualTo(hg("log", "-T", "{rev} "));
    }

    private static byte[] meta(String... kv) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < kv.length; i += 2) {
            out.write(kv[i].length());
            out.write(kv[i + 1].length());
        }
        for (String s : kv) {
            out.writeBytes(s.getBytes(StandardCharsets.ISO_8859_1));
        }
        return out.toByteArray();
    }

    /** One version 1 record: size, time, timezone, flags, successor count, parent count (3 = none), metadata count, predecessor, successors, parents, metadata. */
    private static byte[] record(byte[] prec, byte[][] succs, int flags, double time, byte[][] parents, int nmeta, byte[] meta) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(4096);
        b.putInt(0);
        b.putDouble(time);
        b.putShort((short) 0);
        b.putShort((short) flags);
        b.put((byte) succs.length);
        b.put((byte) (parents == null ? 3 : parents.length));
        b.put((byte) nmeta);
        b.put(prec);
        for (byte[] s : succs) {
            b.put(s);
        }
        if (parents != null) {
            for (byte[] p : parents) {
                b.put(p);
            }
        }
        b.put(meta);
        int len = b.position();
        b.putInt(0, len);
        byte[] out = new byte[len + 1];
        out[0] = 1; // version 1 header byte
        System.arraycopy(b.array(), 0, out, 1, len);
        return out;
    }

    @Test
    void oddObsstoreRecordsHideTheSameRevisionsAsHg() throws Exception {
        byte[] p = java.util.HexFormat.of().parseHex(n2);
        byte[] other = new byte[20];
        java.util.Arrays.fill(other, (byte) 0x11);
        byte[] m = meta("user", "u");
        byte[][] none = {};
        Path file = repo.resolve(".hg/store/obsstore");
        Object[][] cases = {
            {"prune", record(p, none, 0, 1.0, null, 1, m)},
            {"자기 자신이 후계", record(p, new byte[][] {p}, 0, 1.0, null, 1, m)},
            {"모르는 flags 비트", record(p, none, 0x80, 1.0, null, 1, m)},
            {"시각 inf", record(p, none, 0, Double.POSITIVE_INFINITY, null, 1, m)},
            {"시각 NaN", record(p, none, 0, Double.NaN, null, 1, m)},
            {"부모 한 개", record(p, none, 0, 1.0, new byte[][] {other}, 1, m)},
            {"중복 metadata 키", record(p, none, 0, 1.0, null, 2, meta("user", "u", "user", "v"))},
            {"빈 metadata 키", record(p, none, 0, 1.0, null, 1, meta("", "u"))},
            {"metadata 없음", record(p, none, 0, 1.0, null, 0, new byte[0])},
            {"모르는 후계", record(p, new byte[][] {other}, 0, 1.0, null, 0, new byte[0])},
            {"모르는 선행", record(other, none, 0, 1.0, null, 0, new byte[0])},
            {"영 선행", record(new byte[20], none, 0, 1.0, null, 0, new byte[0])},
        };
        List<String> bad = new ArrayList<>();
        for (Object[] c : cases) {
            Files.write(file, (byte[]) c[1]);
            try {
                same("obsstore " + c[0]);
            } catch (Throwable t) {
                bad.add(c[0] + ": " + t.getMessage());
            }
        }
        assertThat(bad).isEmpty();
    }

    /**
     * For a record with a parent count of 4, the outcome of hg 7.2 depends on the bytes of the first parent node (observed: a node
     * starting with {@code 00 00}, {@code 01 01} or {@code 10 10} succeeds and hides revision 2, while one starting with
     * {@code 30 30} or {@code ff ff} dies with an exception). Using a real revision's node as the parent made the result depend on
     * the commit time and the test flaky, so two fixed byte patterns are used instead. This library rejects both cases, which is
     * stricter than hg.
     */
    @Test
    void aRecordWithMoreThanTwoParentsIsACleanErrorWhateverHgDoes() throws Exception {
        byte[] p = java.util.HexFormat.of().parseHex(n2);
        Path file = repo.resolve(".hg/store/obsstore");
        for (int fill : new int[] {0xff, 0x00}) {
            byte[] other = new byte[20];
            java.util.Arrays.fill(other, (byte) fill);
            Files.write(file, record(p, new byte[][] {}, 0, 1.0, new byte[][] {other, other, other, other}, 1, meta("user", "u")));
            assertThat(hg("log", "-T", "{rev} ")).as("hg 7.2, 부모 node 채움 %02x", fill).isEqualTo(fill == 0xff ? "ERROR" : "1 0");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> ours()).isInstanceOf(java.io.IOException.class);
        }
    }

    /** One version 0 record: successor count, metadata length, flags, predecessor, successors, metadata. */
    private static byte[] v0(byte[] prec, int flags, String metadata) {
        byte[] md = metadata.getBytes(StandardCharsets.ISO_8859_1);
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(1 + 1 + 4 + 1 + 20 + md.length);
        b.put((byte) 0).put((byte) 0).putInt(md.length).put((byte) flags).put(prec).put(md);
        return b.array();
    }

    @Test
    void oddVersionZeroRecordsHideTheSameRevisionAsHg() throws Exception {
        byte[] p = java.util.HexFormat.of().parseHex(n2);
        Path file = repo.resolve(".hg/store/obsstore");
        String[] metadata = {"", "user:u", "date:abc", "date:nan 0", "date:1 0\0user:a:b", "date:1 0\0", "p1:zz", "p1:zz\0p2:12", "date:1 x"};
        List<String> bad = new ArrayList<>();
        for (String md : metadata) {
            for (int flags : new int[] {0, 255}) {
                Files.write(file, v0(p, flags, md));
                try {
                    // For date:nan 0, hg's hidden computation works and only printing the date fails, so the comparison uses a log that prints just the rev
                    assertThat(hg("log", "-T", "{rev} ")).as("hg itself " + md).isEqualTo("1 0");
                    same("v0 " + md.replace('\0', '|') + " flags " + flags);
                } catch (Throwable t) {
                    bad.add(md.replace('\0', '|') + ": " + t.getMessage());
                }
            }
        }
        assertThat(bad).isEmpty();
    }

    @Test
    void versionZeroRecordsThatHgCannotReadAreCleanErrors() throws Exception {
        byte[] p = java.util.HexFormat.of().parseHex(n2);
        Path file = repo.resolve(".hg/store/obsstore");
        byte[] tooShort = java.util.Arrays.copyOf(v0(p, 0, "user:u"), 1 + 6 + 20 + 3);
        for (byte[] data : new byte[][] {v0(p, 0, "nocolon"), tooShort, java.util.Arrays.copyOf(v0(p, 0, "user:u"), 10)}) {
            Files.write(file, data);
            assertThat(hg("log", "-T", "{rev} ")).isEqualTo("ERROR");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> ours()).isInstanceOf(java.io.IOException.class);
        }
        Files.write(file, tooShort);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ours())
                .hasMessageContaining("metadata is too short, 6 bytes expected, got 3");
    }

    @Test
    void recordsWith32ByteNodesHideNothing() throws Exception {
        byte[] p = java.util.HexFormat.of().parseHex(n2);
        Path file = repo.resolve(".hg/store/obsstore");
        for (int pad : new int[] {0, 7}) {
            byte[] wide = java.util.Arrays.copyOf(p, 32);
            wide[31] = (byte) pad;
            Files.write(file, record(wide, new byte[][] {}, 2, 1.0, null, 0, new byte[0]));
            assertThat(hg("log", "-T", "{rev} ")).isEqualTo("2 1 0");
            same("flags 2 pad " + pad);
        }
        Files.write(file, record(p, new byte[][] {}, 2, 1.0, null, 0, new byte[0]));
        assertThat(hg("log", "-T", "{rev} ")).isEqualTo("ERROR");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ours()).isInstanceOf(java.io.IOException.class);
    }
}
