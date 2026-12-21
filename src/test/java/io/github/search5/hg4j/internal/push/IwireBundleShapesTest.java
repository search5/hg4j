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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S04 E-95: the server gives the same result for 11 malformed changegroup shapes in {@code HG10UN} (version 01) and bundle2 (version 02). E-94: the zstd frame header. */
class IwireBundleShapesTest {
    /** The sections: changelog, manifest, then {name chunk, entries}. */
    private static final class Cg {
        final List<List<byte[]>> groups = new ArrayList<>();
        final List<byte[]> names = new ArrayList<>();

        static Cg parse(byte[] b) {
            Cg c = new Cg();
            java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(b);
            c.groups.add(group(in));
            c.groups.add(group(in));
            byte[] name;
            while ((name = chunk(in)) != null) {
                c.names.add(name);
                c.groups.add(group(in));
            }
            return c;
        }

        private static byte[] chunk(java.nio.ByteBuffer in) {
            int len = in.getInt();
            if (len == 0) {
                return null;
            }
            byte[] x = new byte[len - 4];
            in.get(x);
            return x;
        }

        private static List<byte[]> group(java.nio.ByteBuffer in) {
            List<byte[]> g = new ArrayList<>();
            byte[] x;
            while ((x = chunk(in)) != null) {
                g.add(x);
            }
            return g;
        }

        private static void put(ByteArrayOutputStream o, byte[] x) {
            int n = x == null ? 0 : x.length + 4;
            o.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(n).array());
            if (x != null) {
                o.writeBytes(x);
            }
        }

        byte[] write() {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            for (int i = 0; i < groups.size(); i++) {
                if (i >= 2) {
                    put(o, names.get(i - 2));
                }
                groups.get(i).forEach(x -> put(o, x));
                put(o, null);
            }
            put(o, null);
            return o.toByteArray();
        }
    }

    /** The shapes. {@code header} is the version's header length (01: 80, 02: 100); the linknode is the last 20 bytes of the header. */
    private static Map<String, Consumer<Cg>> shapes(int header) {
        Map<String, Consumer<Cg>> m = new LinkedHashMap<>();
        m.put("control", c -> { });
        m.put("cl-dup", c -> c.groups.get(0).add(c.groups.get(0).get(c.groups.get(0).size() - 1)));
        m.put("file-dup-section", c -> {
            c.names.add(1, c.names.get(0));
            c.groups.add(3, c.groups.get(2));
        });
        m.put("file-dup-node", c -> c.groups.get(2).add(c.groups.get(2).get(c.groups.get(2).size() - 1)));
        m.put("parent-missing", c -> mutate(c, 2, 0, x -> Arrays.fill(x, 20, 40, (byte) 0x77)));
        m.put("parent-later", c -> java.util.Collections.reverse(c.groups.get(0)));
        m.put("linknode-unknown", c -> mutate(c, 2, 0, x -> Arrays.fill(x, header - 20, header, (byte) 0x55)));
        m.put("linknode-null", c -> mutate(c, 2, 0, x -> Arrays.fill(x, header - 20, header, (byte) 0)));
        m.put("null-node", c -> mutate(c, 2, 0, x -> Arrays.fill(x, 0, 20, (byte) 0)));
        m.put("file-header-only", c -> c.groups.get(2).set(0, Arrays.copyOf(c.groups.get(2).get(0), header)));
        m.put("header-short-10", c -> c.groups.get(2).set(0, Arrays.copyOf(c.groups.get(2).get(0), header - 10)));
        m.put("cl-header-only", c -> c.groups.get(0).set(0, Arrays.copyOf(c.groups.get(0).get(0), header)));
        return m;
    }

    private static void mutate(Cg c, int group, int entry, Consumer<byte[]> f) {
        byte[] x = c.groups.get(group).get(entry).clone();
        f.accept(x);
        c.groups.get(group).set(entry, x);
    }

    private static Path source(Path dir) throws Exception {
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
        for (int i = 1; i <= 3; i++) {
            Files.writeString(src.resolve("f"), "line\n".repeat(i * 20));
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "c" + i, "-u", "t", "-d", i + " 0").rc()).isZero();
        }
        return src;
    }

    private static byte[] bundle(Path src, Path dir, String type) throws Exception {
        Path b = dir.resolve(type.replace(';', '-') + ".hg");
        assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "-a", "-t", type, b.toString()).rc()).isZero();
        return Files.readAllBytes(b);
    }

    private static byte[] changegroupOf(byte[] bundle2) throws Exception {
        BundleReader r = BundleReader.open(new ByteArrayInputStream(bundle2), ExchangeLimits.defaults());
        for (Part p = r.nextPart(); p != null; p = r.nextPart()) {
            if (p.kind().equals("changegroup")) {
                return p.payload().readAllBytes();
            }
        }
        throw new AssertionError("no changegroup");
    }

    private static byte[] request(byte[] cg) throws Exception {
        return request(cg, Bundle2Writer.Compression.NONE);
    }

    private static byte[] request(byte[] cg, Bundle2Writer.Compression compression) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, compression)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nerror=abort".getBytes(StandardCharsets.UTF_8));
            w.writePart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")), cg);
            w.finish();
        }
        return out.toByteArray();
    }

    /** Pushes into a new repository and returns {whether it was rejected, the changesets that arrived}. */
    private static String push(Path dir, String name, byte[] body) throws Exception {
        Path repo = dir.resolve(name);
        assertThat(TestHg.run(dir, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        PushResponse r = new PushReceiver(OpenRepo.open(repo, HgEnvironment.builder().build()), new PushPolicy())
                .unbundle(new UnbundleRequest(new ByteArrayInputStream(body)));
        String text = new String(r.bodyBytes(), StandardCharsets.ISO_8859_1);
        assertThat(text).doesNotContain(dir.toString()).doesNotContain("Exception");
        return (r.rejected() ? "rejected " : "accepted ") + TestHg.run(repo, "-R", repo.toString(), "log", "-T", "{node} ").out();
    }

    @Test
    void bundle1AndBundle2HaveTheSameResultForOddChangegroups() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("iwire-shapes-");
        try {
            Path src = source(dir);
            byte[] one = bundle(src, dir, "none-v1");
            byte[] cg1 = Arrays.copyOfRange(one, 6, one.length);
            byte[] cg2 = changegroupOf(bundle(src, dir, "none-v2"));
            List<String> differ = new ArrayList<>();
            int n = 0;
            for (String shape : shapes(80).keySet()) {
                Cg a = Cg.parse(cg1);
                shapes(80).get(shape).accept(a);
                Cg b = Cg.parse(cg2);
                shapes(100).get(shape).accept(b);
                ByteArrayOutputStream h = new ByteArrayOutputStream();
                h.writeBytes("HG10UN".getBytes(StandardCharsets.US_ASCII));
                h.writeBytes(a.write());
                n++;
                String r1 = push(dir, "one" + n, h.toByteArray());
                String r2 = push(dir, "two" + n, request(b.write()));
                if (!r1.equals(r2)) {
                    differ.add(shape + ": bundle1 " + r1 + " / bundle2 " + r2);
                }
                if (shape.equals("control")) {
                    assertThat(r1).startsWith("accepted ");
                }
            }
            assertThat(differ).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** E-95 through the file {@code unbundle} path as well: both formats give the same result, and a shape hg rejects is rejected here too. */
    @Test
    void fileUnbundleOfOddChangegroupsAgreesBetweenFormatsAndWithHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("iwire-unb-");
        try {
            Path src = source(dir);
            byte[] one = bundle(src, dir, "none-v1");
            byte[] cg1 = Arrays.copyOfRange(one, 6, one.length);
            byte[] cg2 = changegroupOf(bundle(src, dir, "none-v2"));
            List<String> differ = new ArrayList<>();
            int n = 0;
            for (String shape : shapes(80).keySet()) {
                Cg a = Cg.parse(cg1);
                shapes(80).get(shape).accept(a);
                Cg b = Cg.parse(cg2);
                shapes(100).get(shape).accept(b);
                ByteArrayOutputStream h = new ByteArrayOutputStream();
                h.writeBytes("HG10UN".getBytes(StandardCharsets.US_ASCII));
                h.writeBytes(a.write());
                n++;
                String r1 = unbundle(dir, "u1-" + n, h.toByteArray());
                String r2 = unbundle(dir, "u2-" + n, request(b.write()));
                if (!r1.equals(r2)) {
                    differ.add(shape + ": HG10UN " + r1 + " / bundle2 " + r2);
                }
                Path hgRepo = dir.resolve("hg-" + n);
                assertThat(TestHg.run(dir, "init", hgRepo.toString()).rc()).isZero();
                Path file = Files.write(dir.resolve("hg-" + n + ".hg"), h.toByteArray());
                boolean hgAccepts = TestHg.run(hgRepo, "-R", hgRepo.toString(), "unbundle", file.toString()).rc() == 0;
                if (!hgAccepts && r1.startsWith("accepted ")) {
                    differ.add(shape + ": hg 는 거절, 우리는 받음");
                }
            }
            assertThat(differ).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    // ---------------------------------------------------------------- E-94

    /** Inserts a 4-byte content size or a 1-byte dictionary id into the header of a stream frame made by hg (which carries no content size). */
    private static byte[] reframe(byte[] bundle, Long contentSize, Integer dictId) {
        int at = 8 + java.nio.ByteBuffer.wrap(bundle, 4, 4).getInt();
        assertThat(bundle[at + 4] & 0xe3).as("흐름 프레임").isZero();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(bundle, 0, at + 4);
        o.write((bundle[at + 4] & 0xff) | (contentSize == null ? 0 : 0x80) | (dictId == null ? 0 : 1));
        o.write(bundle[at + 5]);
        if (dictId != null) {
            o.write(dictId);
        }
        if (contentSize != null) {
            o.writeBytes(java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(contentSize.intValue()).array());
        }
        o.write(bundle, at + 6, bundle.length - at - 6);
        return o.toByteArray();
    }

    /** Unbundles from a file into a new repository: a rejection must be an hg4j exception (E-79). */
    private static String unbundle(Path dir, String name, byte[] bundle) throws Exception {
        Path repo = dir.resolve(name);
        assertThat(TestHg.run(dir, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        Path file = Files.write(dir.resolve(name + ".hg"), bundle);
        String result = "accepted ";
        try (io.github.search5.hg4j.api.Hg hg = io.github.search5.hg4j.api.Hg.open(repo, io.github.search5.hg4j.OpenOptions.defaults()
                .environment(HgEnvironment.builder().addressPolicy(
                        io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build()))) {
            hg.unbundle().setSource(file).call();
        } catch (io.github.search5.hg4j.errors.HgException e) {
            result = "rejected ";
        }
        return result + TestHg.run(repo, "-R", repo.toString(), "log", "-T", "{node} ").out();
    }

    @Test
    void zstdFrameContentSizeAndDictionaryId() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("iwire-zs-");
        try {
            byte[] zs = bundle(source(dir), dir, "zstd-v2");
            int at = 8 + java.nio.ByteBuffer.wrap(zs, 4, 4).getInt();
            long real;
            try (var plain = new com.github.luben.zstd.ZstdInputStream(new ByteArrayInputStream(zs, at, zs.length - at))) {
                real = plain.readAllBytes().length;
            }
            assertThat(unbundle(dir, "plain", zs)).startsWith("accepted ");
            assertThat(unbundle(dir, "exact", reframe(zs, real, null))).startsWith("accepted ");
            assertThat(unbundle(dir, "dict0", reframe(zs, null, 0))).startsWith("accepted ");
            assertThat(unbundle(dir, "dict5", reframe(zs, null, 5))).isEqualTo("rejected ");
            for (long off : new long[] {1, -1, 100, -100}) {
                assertThat(unbundle(dir, "size" + off, reframe(zs, real + off, null))).as("%d", off).isEqualTo("rejected ");
            }
            // the server push path behaves the same (a push needs replycaps)
            byte[] sent = request(changegroupOf(zs), Bundle2Writer.Compression.ZSTD);
            int from = 8 + java.nio.ByteBuffer.wrap(sent, 4, 4).getInt();
            long size;
            try (var plain = new com.github.luben.zstd.ZstdInputStream(new ByteArrayInputStream(sent, from, sent.length - from))) {
                size = plain.readAllBytes().length;
            }
            assertThat(push(dir, "p-plain", sent)).startsWith("accepted ");
            assertThat(push(dir, "p-exact", reframe(sent, size, null))).startsWith("accepted ");
            assertThat(push(dir, "p-dict0", reframe(sent, null, 0))).startsWith("accepted ");
            assertThat(push(dir, "p-dict5", reframe(sent, null, 5))).isEqualTo("rejected ");
            for (long off : new long[] {1, -1, 100, -100}) {
                assertThat(push(dir, "p-size" + off, reframe(sent, size + off, null))).as("push %d", off).isEqualTo("rejected ");
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
