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
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S07 R-43b: inside a before-close hook of a persistent-nodemap repository, {@code hg log} sees up to the new changeset and finds it by node (Rust build). */
class IwireNodemapHookTest {
    private static void hg(Path cwd, Path repo, String... a) throws Exception {
        List<String> args = new ArrayList<>(List.of("-R", repo.toString()));
        args.addAll(List.of(a));
        TestHg.Out o = TestHg.runWith(TestHg.RUST, cwd, args.toArray(String[]::new));
        assertThat(o.rc()).as(o.out()).isZero();
    }

    @Test
    void preCloseHooksSeeTheNewChangesetsThroughHgLog() throws Exception {
        Assumptions.assumeTrue(TestHg.rustAvailable());
        Path dir = SafeFiles.newTempDir("iwire-nm-");
        try {
            Path dst = dir.resolve("dst");
            assertThat(TestHg.runWith(TestHg.RUST, dir, "init", dst.toString(), "--config", "format.use-persistent-nodemap=yes").rc())
                    .isZero();
            Files.writeString(dst.resolve("f"), "one\n");
            hg(dst, dst, "ci", "-qAm", "c1", "-u", "t", "-d", "1 0");
            Path src = dir.resolve("src");
            assertThat(TestHg.runWith(TestHg.RUST, dir, "clone", "-q", "--pull", dst.toString(), src.toString()).rc()).isZero();
            Files.writeString(src.resolve("f"), "two\n");
            hg(src, src, "ci", "-qm", "c2", "-u", "t", "-d", "2 0");
            String node = TestHg.runWith(TestHg.RUST, src, "-R", src.toString(), "log", "-r", "tip", "-T", "{node}").out().trim();
            Path bundle = dir.resolve("b.hg");
            hg(src, src, "bundle", "-q", "--base", "0", "-r", "tip", "-t", "none-v2", bundle.toString());
            Path log = dir.resolve("log");
            StringBuilder rc = new StringBuilder("[hooks]\n");
            for (String h : new String[] {"pretxnchangegroup", "prepushkey", "pretxnclose-bookmark", "pretxnclose"}) {
                rc.append(h).append(".t = echo ").append(h).append(" $(HGRCPATH=/dev/null ").append(TestHg.RUST)
                        .append(" log -T '{rev}' ; echo \" \" ; HGRCPATH=/dev/null ").append(TestHg.RUST).append(" log -r ").append(node)
                        .append(" -T '{rev}') >> ").append(log).append('\n');
            }
            Files.writeString(dst.resolve(".hg/hgrc"), rc.toString());
            byte[] cg = null;
            BundleReader r = BundleReader.open(new ByteArrayInputStream(Files.readAllBytes(bundle)), ExchangeLimits.defaults());
            for (Part p = r.nextPart(); p != null; p = r.nextPart()) {
                if (p.kind().equals("changegroup")) {
                    cg = p.payload().readAllBytes();
                }
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (Bundle2Writer w = Bundle2Writer.create(body, Bundle2Writer.Compression.NONE)) {
                w.writePart("REPLYCAPS", List.of(), "HG20\nerror=abort".getBytes(StandardCharsets.UTF_8));
                w.writePart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")), cg);
                w.writePart("PUSHKEY", List.of(PartParam.mandatory("namespace", "bookmarks"), PartParam.mandatory("key", "m"),
                        PartParam.mandatory("old", ""), PartParam.mandatory("new", node)), new byte[0]);
                w.finish();
            }
            PushResponse resp = new PushReceiver(OpenRepo.open(dst, HgEnvironment.builder().build()), new PushPolicy())
                    .unbundle(new UnbundleRequest(new ByteArrayInputStream(body.toByteArray())));
            assertThat(resp.rejected()).isFalse();
            assertThat(Files.readAllLines(log)).containsExactly("pretxnchangegroup 10 1", "prepushkey 10 1",
                    "pretxnclose-bookmark 10 1", "pretxnclose 10 1");
            hg(dst, dst, "verify", "-q");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
