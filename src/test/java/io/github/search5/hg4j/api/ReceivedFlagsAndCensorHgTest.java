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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * Compares the flags checks on the receive paths (unbundle, pull) (the flags table of S04 7.3; applying received data is S08 R-51, S07 R-110) and the receiving of censored revisions (S01 F-37b, S04 E-37) with real hg 7.2
 * {@code unbundle} and {@code pull}. The input is a small bundle made by hg (test resource {@code gapa/}) in which only the flags field is altered by this test. The hg
 * observations are in the recording {@code gapa-received-flags.jsonl.xz} (modes and keys are described in {@link HgRecording}).
 *
 * <p>Intended differences: (1) hg accepts the unknown bits {@code 0x0100} and {@code 0x0800}, but this library rejects them as specified in 7.3 (stricter than the original).
 * (2) For a censored revision with a parent received over 01, hg stores it without a censor mark, but this library adds the mark (S01 F-37b, settled).
 */
class ReceivedFlagsAndCensorHgTest {
    private static final String HG = "/usr/bin/hg";

    private static byte[] res(String name) throws IOException {
        try (InputStream in = ReceivedFlagsAndCensorHgTest.class.getResourceAsStream("/gapa/" + name)) {
            assertThat(in).as(name).isNotNull();
            return in.readAllBytes();
        }
    }

    // ---- helpers that alter the changegroup payload of a bundle2 (they rewrite the chunk lengths)

    private static int u32(byte[] b, int p) {
        return ByteBuffer.wrap(b, p, 4).getInt();
    }

    private static void putInt(ByteArrayOutputStream o, int v) {
        o.writeBytes(ByteBuffer.allocate(4).putInt(v).array());
    }

    /** Replaces the payload of the first CHANGEGROUP part in a bundle2 file with the result of {@code mut} and rewrites the file (each part is a single-chunk payload). */
    private static byte[] rewriteChangegroup(byte[] file, UnaryOperator<byte[]> mut) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int pos = 4;
        o.writeBytes(java.util.Arrays.copyOfRange(file, 0, 4));
        int plen = u32(file, pos);
        o.writeBytes(java.util.Arrays.copyOfRange(file, pos, pos + 4 + plen));
        pos += 4 + plen;
        boolean done = false;
        while (true) {
            int hl = u32(file, pos);
            pos += 4;
            if (hl == 0) {
                putInt(o, 0);
                break;
            }
            byte[] hdr = java.util.Arrays.copyOfRange(file, pos, pos + hl);
            pos += hl;
            ByteArrayOutputStream pay = new ByteArrayOutputStream();
            while (true) {
                int cl = u32(file, pos);
                pos += 4;
                if (cl == 0) {
                    break;
                }
                pay.writeBytes(java.util.Arrays.copyOfRange(file, pos, pos + cl));
                pos += cl;
            }
            byte[] payload = pay.toByteArray();
            String type = new String(hdr, 1, hdr[0], java.nio.charset.StandardCharsets.ISO_8859_1);
            if (!done && type.equalsIgnoreCase("changegroup")) {
                payload = mut.apply(payload);
                done = true;
            }
            putInt(o, hl);
            o.writeBytes(hdr);
            if (payload.length > 0) {
                putInt(o, payload.length);
                o.writeBytes(payload);
            }
            putInt(o, 0);
        }
        return o.toByteArray();
    }

    /** In a 03 changegroup, changes the flags field (2 bytes starting at the 100th byte of the entry header) of the first manifest entry or the first entry of the first file (f). */
    private static UnaryOperator<byte[]> setFlags(Integer fileFlags, Integer manifestFlags) {
        return pay -> {
            byte[] b = pay.clone();
            Integer mf = manifestFlags;
            int pos = 0;
            for (int g = 0; g < 2; g++) { // the changelog and manifest sections
                while (true) {
                    int l = u32(b, pos);
                    if (l == 0) {
                        pos += 4;
                        break;
                    }
                    if (g == 1 && mf != null && l - 4 >= 102) {
                        b[pos + 4 + 100] = (byte) (mf >> 8);
                        b[pos + 4 + 101] = (byte) mf.intValue();
                        mf = null;
                    }
                    pos += l;
                }
            }
            pos += 4; // end of the directory section in 03
            int l = u32(b, pos);
            pos += 4 + (l - 4);
            int l2 = u32(b, pos);
            if (fileFlags != null) {
                b[pos + 4 + 100] = (byte) (fileFlags >> 8);
                b[pos + 4 + 101] = (byte) fileFlags.intValue();
            }
            assertThat(l2).isGreaterThan(100);
            return b;
        };
    }

    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(HgEnvironment.builder()
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build()));
    }

    /** The flag bits (hex text) of the revisions of {@code data/f.i} in the repository; follows inline storage too. */
    private static List<String> fileFlags(Path repo) throws IOException {
        Path idx = repo.resolve(".hg/store/data/f.i");
        List<String> out = new ArrayList<>();
        if (!Files.exists(idx)) {
            return out;
        }
        byte[] b = Files.readAllBytes(idx);
        boolean inline = (ByteBuffer.wrap(b).getInt(0) & 0x10000) != 0;
        int off = 0;
        while (off + 64 <= b.length) {
            int flags = ((b[off + 6] & 0xff) << 8) | (b[off + 7] & 0xff);
            out.add(Integer.toHexString(flags));
            int stored = ByteBuffer.wrap(b).getInt(off + 8);
            off += 64 + (inline ? stored : 0);
        }
        return out;
    }

    private static String lastLine(String s) {
        String[] l = s.trim().split("\n");
        return l[l.length - 1];
    }

    private record Step(boolean accepted, List<String> flags, String message) {}

    private static Step ours(Path work, String name, List<byte[]> bundles) throws Exception {
        Path repo = work.resolve("ours-" + name);
        assertThat(TestHg.run(work, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        boolean accepted = true;
        String msg = "";
        for (int i = 0; i < bundles.size(); i++) {
            Path f = work.resolve(name + "-" + i + ".hg");
            Files.write(f, bundles.get(i));
            try (Hg h = open(repo)) {
                h.unbundle().setSource(f).call();
            } catch (Exception e) {
                accepted = false;
                msg = String.valueOf(e.getMessage());
            }
        }
        return new Step(accepted, fileFlags(repo), msg);
    }

    /** What hg did: the result of unbundling (or pulling) the bundles in order. Whether the last bundle was accepted, the revision flags, and the last error line. */
    private static Map<String, Object> hgObserve(Path work, String name, List<byte[]> bundles, boolean pull) throws Exception {
        Path repo = work.resolve("hg-" + name + (pull ? "-pull" : ""));
        assertThat(TestHg.run(work, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        boolean accepted = true;
        String msg = "";
        for (int i = 0; i < bundles.size(); i++) {
            Path f = work.resolve("h" + name + "-" + i + (pull ? "p" : "u") + ".hg");
            Files.write(f, bundles.get(i));
            TestHg.Out o = TestHg.run(work, "-R", repo.toString(), pull ? "pull" : "unbundle", f.toString());
            if (o.rc() != 0) {
                accepted = false;
                msg = lastLine(o.out());
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accepted", accepted);
        m.put("flags", new ArrayList<Object>(fileFlags(repo)));
        m.put("message", msg.replaceAll("[^\\x20-\\x7e]", "?"));
        return m;
    }

    private static String script(String name, List<byte[]> bundles, boolean pull) {
        StringBuilder sb = new StringBuilder(name).append(pull ? " pull" : " unbundle");
        for (byte[] b : bundles) {
            sb.append(' ').append(HgRecording.sha256(new String(b, java.nio.charset.StandardCharsets.ISO_8859_1)));
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static boolean accepted(Map<String, Object> o) {
        return (Boolean) o.get("accepted");
    }

    @SuppressWarnings("unchecked")
    private static List<String> flagsOf(Map<String, Object> o) {
        List<String> l = new ArrayList<>();
        for (Object x : (List<Object>) o.get("flags")) {
            l.add(String.valueOf(x));
        }
        return l;
    }

    /** What hg accepts but this library rejects (stricter than the original): spec 7.3 says "reject any other bit". */
    private static final java.util.Set<String> STRICTER = java.util.Set.of("file-0100", "file-0800");

    /**
     * Without the lfs extension hg refuses a {@code 0x2000} file revision (missing processor), but this library's receive adds the lfs requirement itself and accepts it
     * (S08 R-52; a standing decision, not something this test changes).
     */
    private static final java.util.Set<String> LFS_AUTO_REQUIREMENT = java.util.Set.of("file-2000");

    @Test
    void 받기_경로는_flags_를_hg_처럼_거른다() throws Exception {
        HgRecording rec = HgRecording.open("gapa-received-flags", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        byte[] base = res("flags-cg3.hg");
        Map<String, byte[]> cases = new LinkedHashMap<>();
        cases.put("control", base);
        for (int f : new int[] {0x4000, 0x0001, 0x0100, 0x8000, 0x2000, 0x1000, 0x0800}) {
            cases.put("file-" + String.format("%04x", f), rewriteChangegroup(base, setFlags(f, null)));
        }
        for (int f : new int[] {0x4000, 0x0001, 0x8000, 0x2000, 0x1000}) {
            cases.put("manifest-" + String.format("%04x", f), rewriteChangegroup(base, setFlags(null, f)));
        }
        Path work = SafeFiles.newTempDir("gapa-flags");
        List<String> bad = new ArrayList<>();
        try {
            for (Map.Entry<String, byte[]> e : cases.entrySet()) {
                List<byte[]> one = List.of(e.getValue());
                Map<String, Object> hgU = rec.obtain(e.getKey() + ":u", script(e.getKey(), one, false),
                        () -> hgObserve(work, e.getKey(), one, false));
                Map<String, Object> hgP = rec.obtain(e.getKey() + ":p", script(e.getKey(), one, true),
                        () -> hgObserve(work, e.getKey(), one, true));
                Step mine = ours(work, e.getKey(), one);
                boolean hgAccepts = accepted(hgU);
                assertThat(accepted(hgP)).as(e.getKey() + ": hg 의 unbundle 과 pull 이 같다").isEqualTo(hgAccepts);
                if (hgAccepts && !mine.accepted() && STRICTER.contains(e.getKey())) {
                    assertThat(mine.flags()).as(e.getKey() + ": 거절하면 저장소 불변").isEmpty();
                    continue;
                }
                if (!hgAccepts && mine.accepted() && LFS_AUTO_REQUIREMENT.contains(e.getKey())) {
                    continue;
                }
                if (hgAccepts != mine.accepted()) {
                    bad.add(e.getKey() + ": hg " + (hgAccepts ? "받음" : "거절 " + hgU.get("message")) + ", 우리 "
                            + (mine.accepted() ? "받음" : "거절 " + mine.message()));
                } else if (hgAccepts && !flagsOf(hgU).equals(mine.flags())) {
                    bad.add(e.getKey() + ": 표시가 다르다 hg " + flagsOf(hgU) + " 우리 " + mine.flags());
                } else if (!hgAccepts) {
                    assertThat(mine.flags()).as(e.getKey() + ": 거절하면 저장소 불변").isEmpty();
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
        rec.flush(false);
        assertThat(bad).isEmpty();
        assertThat(rec.mismatches()).isEmpty();
    }

    @Test
    void 검열_개정_받기는_표시를_되살리고_바탕이_검열이면_거절한다() throws Exception {
        HgRecording rec = HgRecording.open("gapa-received-flags", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Map<String, List<byte[]>> cases = new LinkedHashMap<>();
        cases.put("censor-full-v1", List.of(res("censor-v1.hg")));
        cases.put("censor-head1-v1", List.of(res("censor-head1-v1.hg")));
        cases.put("censor-head1-v2", List.of(res("censor-head1-v2.hg")));
        cases.put("censor-full-v2", List.of(res("censor-v2.hg")));
        cases.put("censor-full-v3", List.of(res("censor-v3.hg")));
        cases.put("censor-tail-v1", List.of(res("censor-head3.hg"), res("censor-tail-v1.hg")));
        cases.put("censor-tail-v2", List.of(res("censor-head3.hg"), res("censor-tail-v2.hg")));
        cases.put("censor-tail-full", List.of(res("censor-head3.hg"), res("censor-tail-full.hg")));
        Path work = SafeFiles.newTempDir("gapa-censor");
        try {
            for (Map.Entry<String, List<byte[]>> e : cases.entrySet()) {
                Map<String, Object> hg = rec.obtain(e.getKey() + ":u", script(e.getKey(), e.getValue(), false),
                        () -> hgObserve(work, e.getKey(), e.getValue(), false));
                Step mine = ours(work, e.getKey(), e.getValue());
                switch (e.getKey()) {
                    case "censor-full-v1" -> {
                        // hg receives it with the censor mark lost and builds a repository where the text of the later revision is corrupt (an hg bug, not followed). This library marks
                        // the censored revision of the same bundle, and accepts the later revision when it is a delta (0, 0, length) that puts the whole text on an empty base and the node matches (S04 E-37)
                        assertThat(accepted(hg)).isTrue();
                        assertThat(flagsOf(hg)).containsExactly("0", "0", "0", "0");
                        assertThat(mine.accepted()).isTrue();
                        assertThat(mine.flags()).containsExactly("0", "8000", "0", "0");
                    }
                    case "censor-head1-v1" -> {
                        // receiving a censored revision that has a parent directly over 01: hg stores it without the mark, this library stores it with the mark (S01 F-37b, settled)
                        assertThat(accepted(hg)).isTrue();
                        assertThat(flagsOf(hg)).containsExactly("0", "0");
                        assertThat(mine.accepted()).isTrue();
                        assertThat(mine.flags()).containsExactly("0", "8000");
                    }
                    case "censor-head1-v2" -> {
                        assertThat(accepted(hg)).isTrue();
                        assertThat(flagsOf(hg)).containsExactly("0", "8000");
                        assertThat(mine.accepted()).isTrue();
                        assertThat(mine.flags()).isEqualTo(flagsOf(hg));
                    }
                    case "censor-full-v2", "censor-full-v3", "censor-tail-v2" -> {
                        assertThat(accepted(hg)).isTrue();
                        assertThat(mine.accepted()).isTrue();
                        assertThat(mine.flags()).isEqualTo(flagsOf(hg));
                        assertThat(mine.flags()).contains("8000");
                    }
                    default -> {
                        assertThat(accepted(hg)).isFalse();
                        assertThat(mine.accepted()).isFalse();
                        assertThat(mine.flags()).as("거절하면 앞의 두 개정만").isEqualTo(flagsOf(hg));
                        if (e.getKey().equals("censor-tail-v1")) {
                            assertThat(String.valueOf(hg.get("message"))).isEqualTo("abort: received delta base is censored: f");
                            assertThat(mine.message()).contains("received delta base is censored: f");
                        }
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
        rec.flush(false);
        assertThat(rec.mismatches()).isEmpty();
    }
}
