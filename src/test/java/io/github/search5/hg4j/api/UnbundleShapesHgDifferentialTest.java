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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Compares abnormal shapes of incoming changegroup entries (read-rule gap R3-15) and cache part payloads with wrong shapes (R3-16,
 * V08) against {@code unbundle} of real hg (both the standard and the Rust build). What hg refuses is refused (repository unchanged),
 * and what hg accepts is accepted and brings in the same changeset. Cases where hg accepts but this library refuses are recorded in
 * the table as stricter than the original (the allow list).
 */
@Tag("serial")
class UnbundleShapesHgDifferentialTest {
    private record P(String type, List<PartParam> params, byte[] payload) {}

    /** Model of a changegroup payload: changelog section, manifest section, and file sections (name, entries). */
    private static final class Cg {
        final List<byte[]> cl = new ArrayList<>();
        final List<byte[]> mf = new ArrayList<>();
        final List<Object[]> files = new ArrayList<>(); // {byte[] name, List<byte[]> chunks}

        static Cg parse(byte[] pay) {
            Cg c = new Cg();
            int[] pos = {0};
            readGroup(pay, pos, c.cl);
            readGroup(pay, pos, c.mf);
            while (true) {
                int len = u32(pay, pos[0]);
                pos[0] += 4;
                if (len == 0) {
                    break;
                }
                byte[] name = Arrays.copyOfRange(pay, pos[0], pos[0] + len - 4);
                pos[0] += len - 4;
                List<byte[]> g = new ArrayList<>();
                readGroup(pay, pos, g);
                c.files.add(new Object[] {name, g});
            }
            return c;
        }

        @SuppressWarnings("unchecked")
        static List<byte[]> chunks(Object[] f) {
            return (List<byte[]>) f[1];
        }

        private static void readGroup(byte[] pay, int[] pos, List<byte[]> into) {
            while (true) {
                int len = u32(pay, pos[0]);
                pos[0] += 4;
                if (len == 0) {
                    return;
                }
                into.add(Arrays.copyOfRange(pay, pos[0], pos[0] + len - 4));
                pos[0] += len - 4;
            }
        }

        byte[] write() {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            writeGroup(o, cl);
            writeGroup(o, mf);
            for (Object[] f : files) {
                putInt(o, ((byte[]) f[0]).length + 4);
                o.writeBytes((byte[]) f[0]);
                writeGroup(o, chunks(f));
            }
            putInt(o, 0);
            return o.toByteArray();
        }

        private static void writeGroup(ByteArrayOutputStream o, List<byte[]> g) {
            for (byte[] c : g) {
                putInt(o, c.length + 4);
                o.writeBytes(c);
            }
            putInt(o, 0);
        }
    }

    private static int u32(byte[] b, int p) {
        return ((b[p] & 0xff) << 24) | ((b[p + 1] & 0xff) << 16) | ((b[p + 2] & 0xff) << 8) | (b[p + 3] & 0xff);
    }

    private static void putInt(ByteArrayOutputStream o, int v) {
        o.write(v >>> 24);
        o.write(v >>> 16);
        o.write(v >>> 8);
        o.write(v);
    }

    private static List<P> readParts(byte[] file) throws IOException {
        List<P> out = new ArrayList<>();
        BundleReader r = BundleReader.open(new ByteArrayInputStream(file), ExchangeLimits.defaults()).raw();
        for (Part p = r.nextPart(); p != null; p = r.nextPart()) {
            out.add(new P(new String(p.typeBytes(), StandardCharsets.ISO_8859_1), p.params(), p.payloadBytes()));
        }
        return out;
    }

    private static byte[] writeParts(List<P> parts) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Bundle2Writer.Compression.NONE)) {
            for (P p : parts) {
                w.writePart(p.type(), p.params(), p.payload());
            }
            w.finish();
        }
        return bo.toByteArray();
    }

    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(HgEnvironment.builder()
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build()));
    }

    private static String nodes(Path dir, String hg, Path repo) throws Exception {
        TestHg.Out o = TestHg.runWith(hg, dir, "-R", repo.toString(), "log", "--hidden", "-T", "{node}\n");
        return o.out().trim();
    }

    /**
     * Intended differences. file-linknode-null: hg accepts a file revision whose linknode is null and stores it with linkrev -1 (which
     * corrupts the repository); this library refuses it (stricter than the original is allowed). fnodes-40, 41, 80: hg terminates
     * abnormally with a TypeError on the fnode record of a changeset that is not in the repository; here it is an advisory cache part
     * that the server does not read, so it is accepted and discarded (C-4, the fnode list exception of spec E-24).
     */
    private static final java.util.Set<String> STRICTER = java.util.Set.of("file-linknode-null", "fnodes-40", "fnodes-41",
            "fnodes-80");

    @Test
    void receivedChangegroupShapesAndCachePartsMatchRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s04-shapes");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            assertThat(TestHg.run(dir, "-R", src.toString(), "debugbuilddag", "-m", "-o", "-n", "+4 :a +2 <a +2 /a +1").rc())
                    .isZero();
            Path base = dir.resolve("base.hg");
            assertThat(TestHg.run(dir, "-R", src.toString(), "bundle", "-q", "-a", "-t", "none-v2;phases=true", base.toString())
                    .rc()).isZero();
            List<P> orig = readParts(Files.readAllBytes(base));
            int cgIndex = -1;
            for (int i = 0; i < orig.size(); i++) {
                if (orig.get(i).type().equalsIgnoreCase("changegroup")) {
                    cgIndex = i;
                }
            }
            final int cgi = cgIndex;
            Map<String, Consumer<List<P>>> cases = new LinkedHashMap<>();
            cases.put("control", parts -> { });
            cases.put("cl-dup-node", cg(cgi, c -> c.cl.add(c.cl.get(c.cl.size() - 1))));
            cases.put("file-dup-section", cg(cgi, c -> c.files.add(1, c.files.get(0))));
            cases.put("file-dup-node-in-group", cg(cgi, c -> {
                List<byte[]> g = Cg.chunks(c.files.get(0));
                g.add(g.get(g.size() - 1));
            }));
            cases.put("cl-parent-missing", cg(cgi, c -> {
                byte[] x = c.cl.get(c.cl.size() - 1).clone();
                Arrays.fill(x, 20, 40, (byte) 0x77);
                c.cl.set(c.cl.size() - 1, x);
            }));
            cases.put("file-linknode-unknown", cg(cgi, c -> {
                byte[] x = Cg.chunks(c.files.get(0)).get(0).clone();
                Arrays.fill(x, 80, 100, (byte) 0x55);
                Cg.chunks(c.files.get(0)).set(0, x);
            }));
            cases.put("file-linknode-null", cg(cgi, c -> {
                byte[] x = Cg.chunks(c.files.get(0)).get(0).clone();
                Arrays.fill(x, 80, 100, (byte) 0);
                Cg.chunks(c.files.get(0)).set(0, x);
            }));
            cases.put("cl-reversed", cg(cgi, c -> java.util.Collections.reverse(c.cl)));
            cases.put("file-null-node-entry", cg(cgi, c -> {
                byte[] x = Cg.chunks(c.files.get(0)).get(0).clone();
                Arrays.fill(x, 0, 20, (byte) 0);
                Cg.chunks(c.files.get(0)).set(0, x);
            }));
            cases.put("file-header-90", cg(cgi, c -> {
                byte[] x = Cg.chunks(c.files.get(0)).get(0);
                Cg.chunks(c.files.get(0)).set(0, Arrays.copyOf(x, 90));
            }));
            cases.put("file-header-100-no-delta", cg(cgi, c -> {
                byte[] x = Cg.chunks(c.files.get(0)).get(0);
                Cg.chunks(c.files.get(0)).set(0, Arrays.copyOf(x, 100));
            }));
            cases.put("cl-header-100-no-delta", cg(cgi, c -> c.cl.set(0, Arrays.copyOf(c.cl.get(0), 100))));
            // cache part (R3-16)
            int rbc = -1;
            for (int i = 0; i < orig.size(); i++) {
                if (orig.get(i).type().equalsIgnoreCase("cache:rev-branch-cache")) {
                    rbc = i;
                }
            }
            final int rbci = rbc;
            if (rbci >= 0) {
                cases.put("rbc-open-count-too-big", parts -> {
                    byte[] x = parts.get(rbci).payload().clone();
                    x[4] = 0;
                    x[5] = 0;
                    x[6] = 0x10;
                    x[7] = 0;
                    parts.set(rbci, new P(parts.get(rbci).type(), parts.get(rbci).params(), x));
                });
                cases.put("rbc-name-too-long", parts -> {
                    byte[] x = parts.get(rbci).payload().clone();
                    x[0] = 0x7f;
                    parts.set(rbci, new P(parts.get(rbci).type(), parts.get(rbci).params(), x));
                });
                cases.put("rbc-trailing-garbage", parts -> {
                    byte[] x = Arrays.copyOf(parts.get(rbci).payload(), parts.get(rbci).payload().length + 7);
                    parts.set(rbci, new P(parts.get(rbci).type(), parts.get(rbci).params(), x));
                });
                cases.put("rbc-truncated-3", parts -> {
                    byte[] x = parts.get(rbci).payload();
                    parts.set(rbci, new P(parts.get(rbci).type(), parts.get(rbci).params(),
                            Arrays.copyOf(x, x.length - 3)));
                });
            }
            for (int len : new int[] {0, 39, 40, 41, 80}) {
                final int n = len;
                cases.put("fnodes-" + len, parts -> {
                    byte[] x = new byte[n];
                    Arrays.fill(x, (byte) 0x21);
                    parts.add(parts.size() - 1, new P("hgtagsfnodes", List.of(), x));
                });
            }
            List<String> bad = new ArrayList<>();
            String[] hgs = TestHg.rustAvailable() ? new String[] {"/usr/bin/hg", TestHg.RUST} : new String[] {"/usr/bin/hg"};
            int n = 0;
            for (Map.Entry<String, Consumer<List<P>>> e : cases.entrySet()) {
                n++;
                List<P> parts = new ArrayList<>(orig);
                e.getValue().accept(parts);
                Path f = dir.resolve("case-" + n + ".hg");
                Files.write(f, writeParts(parts));
                String ours;
                String oursNodes = "";
                Path mine = dir.resolve("mine-" + n);
                assertThat(TestHg.run(dir, "init", mine.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
                try (Hg h = open(mine)) {
                    h.unbundle().setSource(f).call();
                    ours = "받음";
                } catch (Exception ex) {
                    ours = "거절 " + ex.getClass().getSimpleName() + ": " + String.valueOf(ex.getMessage()).replace('\n', ' ');
                }
                oursNodes = nodes(dir, "/usr/bin/hg", mine);
                StringBuilder line = new StringBuilder(String.format("%-26s 우리 %s", e.getKey(), ours.length() > 90 ? ours.substring(0, 90) : ours));
                for (String hg : hgs) {
                    Path r = dir.resolve("hg-" + n + "-" + hg.hashCode());
                    assertThat(TestHg.runWith(hg, dir, "init", r.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
                    TestHg.Out o = TestHg.runWith(hg, dir, "-R", r.toString(), "unbundle", f.toString());
                    boolean hgAccepts = o.rc() == 0;
                    String hgNodes = nodes(dir, hg, r);
                    String[] hl = o.out().trim().split("\n");
                    String hm = hl[hl.length - 1];
                    line.append(" | ").append(hg.contains("rust") ? "Rust" : "표준").append(' ')
                            .append(hgAccepts ? "받음" : "거절 " + hm.substring(0, Math.min(90, hm.length())));
                    boolean oursAccepts = ours.startsWith("받음");
                    if (hgAccepts != oursAccepts && !STRICTER.contains(e.getKey())) {
                        bad.add(e.getKey() + ": hg(" + hg + ") " + (hgAccepts ? "받음" : "거절") + ", 우리 " + ours);
                    } else if (hgAccepts && oursAccepts && !hgNodes.equals(oursNodes)) {
                        bad.add(e.getKey() + ": 둘 다 받았으나 들어온 changeset 이 다르다");
                    }
                }
                System.out.println("R3 모양 " + line);
            }
            bad.forEach(System.out::println);
            assertThat(bad).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static Consumer<List<P>> cg(int index, Consumer<Cg> mutate) {
        return parts -> {
            Cg c = Cg.parse(parts.get(index).payload());
            mutate.accept(c);
            parts.set(index, new P(parts.get(index).type(), parts.get(index).params(), c.write()));
        };
    }
}
