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
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S03 8.4: {@code pretxnchangegroup} and its environment variables for a push that carries two changegroup parts (the
 * second bundle). The expected values are the hook order and environment variables observed by giving a real hg 7.2 the same
 * request, a bundle2 with the two parts joined, via {@code hg unbundle}. Requires a real {@code hg}.
 */
class TwoChangegroupPartsTest {
    private static final String HOOK =
            "echo \"$HG_HOOKNAME NODE=${HG_NODE:-} LAST=${HG_NODE_LAST:-} SOURCE=${HG_SOURCE:-} BUNDLE2=${HG_BUNDLE2:-} TXNNAME=${HG_TXNNAME:-}"
                    + " URLSET=${HG_URL:+set} TXNIDSET=${HG_TXNID:+set} tip=$(hg log -r tip -T '{rev}')\" >> hook.log";

    private static final List<String> NAMES = List.of("prechangegroup", "pretxnchangegroup", "pretxnclose", "changegroup");

    private static Path hgrcWithHooks(Path repo, String extra) throws Exception {
        StringBuilder s = new StringBuilder("[hooks]\n");
        for (String n : NAMES) {
            s.append(n).append(" = ").append(HOOK).append('\n');
        }
        s.append(extra);
        Files.writeString(repo.resolve(".hg/hgrc"), s.toString());
        return repo;
    }

    private static byte[] changegroupPart(Path bundle) throws Exception {
        try (InputStream in = Files.newInputStream(bundle);
                BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
            Part p;
            while ((p = r.nextPart()) != null) {
                if (p.kind().equals("changegroup")) {
                    return p.payload().readAllBytes();
                }
            }
        }
        throw new IllegalStateException("no changegroup part");
    }

    /** Request body: a REPLYCAPS part followed by two changegroup parts (version 02). */
    private static byte[] twoPartBody(Path b1, Path b2) throws Exception {
        return body(List.of(b1, b2), List.of());
    }

    private static byte[] body(List<Path> bundles, List<PartParam> pushvars) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03".getBytes(StandardCharsets.ISO_8859_1));
            if (!pushvars.isEmpty()) {
                w.writePart("PUSHVARS", pushvars, new byte[0]);
            }
            for (Path b : bundles) {
                try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                    po.write(changegroupPart(b));
                }
            }
            w.finish();
        }
        return out.toByteArray();
    }

    private record Setup(Path dir, Path dest, byte[] body, Path b1, Path b2) {}

    private static Setup setup(String extraHgrc) throws Exception {
        Path dir = SafeFiles.newTempDir("twocg-");
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        for (int i = 1; i <= 4; i++) {
            Files.writeString(src.resolve("f" + i), "v" + i + "\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "c" + i, "-d", i + " 0").rc()).isZero();
        }
        Path b1 = dir.resolve("b1.hg");
        Path b2 = dir.resolve("b2.hg");
        assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--type", "none-v2", "-r", "1", "--base", "null", b1.toString()).rc()).isZero();
        assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--type", "none-v2", "-r", "3", "--base", "1", b2.toString()).rc()).isZero();
        Path dest = dir.resolve("dest");
        assertThat(TestHg.run(dir, "init", dest.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        hgrcWithHooks(dest, extraHgrc);
        return new Setup(dir, dest, twoPartBody(b1, b2), b1, b2);
    }

    private static List<String> hookLog(Path dest) throws Exception {
        Path f = dest.resolve("hook.log");
        return Files.exists(f) ? Files.readAllLines(f) : List.of();
    }

    private static List<String> names(List<String> log) {
        return log.stream().map(l -> l.split(" ")[0]).toList();
    }

    /** Observed from a real hg 7.2 unbundling a bundle2 with two joined changegroup parts: prechangegroup and pretxnchangegroup each run once per part. */
    @Test
    void preAndPretxnChangegroupRunOncePerChangegroupPart() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Setup s = setup("");
        try {
            OpenRepo open = OpenRepo.open(s.dest(), HgEnvironment.builder().build());
            PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(s.body())));
            assertThat(r.rejected()).isFalse();
            List<String> log = hookLog(s.dest());
            assertThat(names(log)).containsExactly("prechangegroup", "pretxnchangegroup", "prechangegroup", "pretxnchangegroup",
                    "pretxnclose", "changegroup", "changegroup");
            assertThat(log.get(1)).contains("tip=1");
            assertThat(log.get(3)).contains("tip=3");
            // Observed from a real hg: the environment variables (NODE, NODE_LAST) are per part, and pretxnclose sees the first part's values
            List<String> n = List.of(TestHg.run(s.dir(), "-R", s.dir().resolve("src").toString(), "log", "-T", "{node} ").out().trim()
                    .split(" "));
            String r0 = n.get(3);
            String r1 = n.get(2);
            String r2 = n.get(1);
            String r3 = n.get(0);
            assertThat(log.get(0)).contains("NODE= LAST= ").contains("BUNDLE2=1").contains("URLSET=set").contains("TXNIDSET=set");
            assertThat(log.get(1)).contains("NODE=" + r0 + " LAST=" + r1 + " ");
            assertThat(log.get(2)).contains("NODE=" + r0 + " LAST=" + r1 + " "); // a real hg also carries the first part's values into the second prechangegroup
            assertThat(log.get(3)).contains("NODE=" + r2 + " LAST=" + r3 + " ").contains("SOURCE=serve").contains("TXNIDSET=set");
            assertThat(log.get(4)).contains("NODE=" + r0 + " LAST=" + r1 + " ");
            assertThat(log.get(5)).contains("NODE=" + r0 + " LAST=" + r1 + " ");
            assertThat(log.get(6)).contains("NODE=" + r2 + " LAST=" + r3 + " ");
        } finally {
            SafeFiles.deleteTree(s.dir());
        }
    }

    @Test
    void rejectionOfTheSecondPartRollsBackBothParts() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Setup s = setup("");
        try {
            Files.writeString(s.dest().resolve(".hg/hgrc"), "[hooks]\npretxnchangegroup = test \"$(hg log -r tip -T '{rev}')\" != 3\n");
            OpenRepo open = OpenRepo.open(s.dest(), HgEnvironment.builder().build());
            PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(s.body())));
            assertThat(r.rejected()).isTrue();
            assertThat(TestHg.run(s.dir(), "-R", s.dest().toString(), "log", "-T", "{rev} ").out().trim()).isEmpty();
            assertThat(TestHg.run(s.dir(), "-R", s.dest().toString(), "verify", "-q").rc()).isZero();
        } finally {
            SafeFiles.deleteTree(s.dir());
        }
    }

    /** H-15, observed from a real hg 7.2: a pushvars key that cannot be an environment variable name (containing an equals sign, NUL, space, dot and so on) drops only that entry, and the push proceeds. */
    @Test
    void pushvarsWithKeysThatCannotBeEnvironmentNamesAreDroppedAndThePushProceeds() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Setup s = setup("[push]\npushvars.server = true\n");
        try {
            Files.writeString(s.dest().resolve(".hg/hgrc"), "[push]\npushvars.server = true\n[hooks]\n"
                    + "pretxnchangegroup = env | grep -a '^HG_USERVAR' | sort >> uservars.log\n");
            List<PartParam> vars = List.of(PartParam.advisory("ok", "v0"), PartParam.advisory("a=b", "v1"),
                    PartParam.advisory("a\0b", "v2"), PartParam.advisory("Cd", "v3"), PartParam.advisory("x y", "v4"),
                    PartParam.advisory("a-b", "v5"), PartParam.advisory("\u00e9", "v6"));
            byte[] body = body(List.of(s.b1()), vars);
            OpenRepo open = OpenRepo.open(s.dest(), HgEnvironment.builder().build());
            PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(body)));
            assertThat(r.rejected()).isFalse();
            assertThat(Files.readAllLines(s.dest().resolve("uservars.log"))).containsExactly("HG_USERVAR_CD=v3", "HG_USERVAR_OK=v0");
        } finally {
            SafeFiles.deleteTree(s.dir());
        }
    }

    /** B-31: in a persistent-nodemap repository using strict nodemap mode, the pre-close hook of a received push reads the new revisions consistently with the pending docket ({@code .n.a}). */
    @Test
    void pendingReadInAPersistentNodemapRepositoryFollowsThePendingDocket() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Setup s = setup("");
        try {
            Path nm = s.dir().resolve("nm");
            assertThat(TestHg.run(s.dir(), "init", nm.toString(), "--config", "format.use-persistent-nodemap=true", "--config", "storage.revlog.persistent-nodemap.slow-path=allow").rc()).isZero();
            assertThat(Files.readString(nm.resolve(".hg/store/requires"))).contains("persistent-nodemap");
            List<String> seen = new java.util.ArrayList<>();
            io.github.search5.hg4j.hooks.HgHooks hooks = io.github.search5.hg4j.hooks.HgHooks.builder()
                    .named("count", ctx -> {
                        try {
                            seen.add(ctx.repository().tip().call().toHex());
                        } catch (Exception e) {
                            seen.add("ERR " + e);
                        }
                        return true;
                    }).build();
            Files.writeString(nm.resolve(".hg/hgrc"), "[hooks]\npretxnchangegroup.c = java:count\n");
            OpenRepo open = OpenRepo.open(nm, HgEnvironment.builder().strictNodemap(true).build());
            PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(
                    new UnbundleRequest(new ByteArrayInputStream(s.body())).hooks(hooks));
            assertThat(r.rejected()).isFalse();
            String tip = TestHg.run(s.dir(), "-R", s.dir().resolve("src").toString(), "log", "-r", "tip", "-T", "{node}").out().trim();
            assertThat(seen).hasSize(2);
            assertThat(seen.get(1)).isEqualTo(tip);
            assertThat(Files.exists(nm.resolve(".hg/store/00changelog.n.a"))).as("닫은 뒤 닫기 전 도킷은 없다").isFalse();
        } finally {
            SafeFiles.deleteTree(s.dir());
        }
    }

    /** Request body in which a pushkey (bookmark) part sits between the two changegroup parts. */
    private static byte[] bodyWithPushkeyBetween(Path b1, Path b2, String node) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03\npushkey".getBytes(StandardCharsets.ISO_8859_1));
            for (int i = 0; i < 2; i++) {
                try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                    po.write(changegroupPart(i == 0 ? b1 : b2));
                }
                if (i == 0) {
                    w.writePart("PUSHKEY", List.of(PartParam.mandatory("namespace", "bookmarks"), PartParam.mandatory("key", "bm"),
                            PartParam.mandatory("old", ""), PartParam.mandatory("new", node)), new byte[0]);
                }
            }
            w.finish();
        }
        return out.toByteArray();
    }

    /** B-30: a pushkey part between two changegroup parts is accepted, with the same hook order and result as a real hg 7.2 unbundle. */
    @Test
    void changegroupPartAfterPushkeyPartIsAcceptedLikeHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Setup s = setup("");
        try {
            String hooks = "[hooks]\nprepushkey = echo prepushkey >> hook.log\npushkey = echo pushkey >> hook.log\n";
            Files.writeString(s.dest().resolve(".hg/hgrc"), Files.readString(s.dest().resolve(".hg/hgrc")) + hooks);
            String node = TestHg.run(s.dir(), "-R", s.dir().resolve("src").toString(), "log", "-r", "1", "-T", "{node}").out().trim();
            byte[] body = bodyWithPushkeyBetween(s.b1(), s.b2(), node);
            Path oracle = s.dir().resolve("oracle");
            assertThat(TestHg.run(s.dir(), "init", oracle.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            Files.copy(s.dest().resolve(".hg/hgrc"), oracle.resolve(".hg/hgrc"));
            Path bf = s.dir().resolve("req.hg");
            Files.write(bf, body);
            var hgOut = TestHg.run(oracle, "-R", oracle.toString(), "unbundle", bf.toString());
            OpenRepo open = OpenRepo.open(s.dest(), HgEnvironment.builder().build());
            PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(body)));
            if (hgOut.rc() == 0) {
                assertThat(r.rejected()).isFalse();
                assertThat(names(hookLog(s.dest()))).isEqualTo(names(hookLog(oracle)));
                assertThat(TestHg.run(s.dir(), "-R", s.dest().toString(), "log", "-T", "{rev} ").out().trim()).isEqualTo("3 2 1 0");
                assertThat(names(hookLog(s.dest()))).contains("prepushkey", "pushkey");
            } else {
                assertThat(r.rejected()).isTrue();
                assertThat(TestHg.run(s.dir(), "-R", s.dest().toString(), "log", "-T", "{rev} ").out().trim()).isEmpty();
            }
            assertThat(hgOut.rc()).as("oracle rc=" + hgOut.rc()).isZero();
            System.out.println("B30 oracle rc=" + hgOut.rc() + " hooks=" + names(hookLog(oracle)) + " ours=" + names(hookLog(s.dest())) + " out=" + hgOut.out());
        } finally {
            SafeFiles.deleteTree(s.dir());
        }
    }
}
