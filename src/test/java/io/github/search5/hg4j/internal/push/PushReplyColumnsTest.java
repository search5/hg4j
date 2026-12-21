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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S04 E-89: parameters of the reply parts the server writes go in the columns of the section 5 table. The
 * {@code in-reply-to} and {@code return} parameters of {@code reply:changegroup} and {@code reply:pushkey} belong in the
 * advisory column (observed from the SSH push response bytes under standard 7.2). Requires a real {@code hg} to produce the
 * pushed bundle. The cross test where a real hg client reads this response is {@code http.PushReplyColumnsHgTest}.
 */
class PushReplyColumnsTest {
    private static byte[] body(Path bundle, boolean mandatoryPushkey, String node) throws Exception {
        byte[] cg;
        try (InputStream in = Files.newInputStream(bundle); BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
            Part p;
            byte[] found = null;
            while ((p = r.nextPart()) != null) {
                if (p.kind().equals("changegroup")) {
                    found = p.payload().readAllBytes();
                }
            }
            cg = found;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03\npushkey".getBytes(StandardCharsets.ISO_8859_1));
            try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                po.write(cg);
            }
            w.writePart(mandatoryPushkey ? "PUSHKEY" : "pushkey",
                    List.of(PartParam.mandatory("namespace", "bookmarks"), PartParam.mandatory("key", "bm"),
                            PartParam.mandatory("old", ""), PartParam.mandatory("new", node)),
                    new byte[0]);
            w.finish();
        }
        return out.toByteArray();
    }

    private List<Part> respond(boolean mandatoryPushkey) throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pushcols-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("f"), "v\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "c1", "-d", "1 0").rc()).isZero();
            String node = TestHg.run(src, "-R", src.toString(), "log", "-r", "0", "-T", "{node}").out().trim();
            Path b = dir.resolve("b.hg");
            assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--type", "none-v2", "--base", "null", b.toString()).rc())
                    .isZero();
            Path dest = dir.resolve("dest");
            assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
            OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
            PushResponse r = new PushReceiver(open, new PushPolicy())
                    .unbundle(new UnbundleRequest(new ByteArrayInputStream(body(b, mandatoryPushkey, node))));
            assertThat(r.rejected()).isFalse();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            r.writeTo(o);
            List<Part> parts = new ArrayList<>();
            try (BundleReader rd = BundleReader.open(new ByteArrayInputStream(o.toByteArray()), ExchangeLimits.defaults())) {
                Part p;
                while ((p = rd.nextPart()) != null) {
                    p.payload().readAllBytes();
                    parts.add(p);
                }
            }
            return parts;
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static void assertAdvisoryReply(Part p) {
        assertThat(p.params()).extracting(PartParam::mandatory).as(p.kind()).containsOnly(false);
        assertThat(p.params()).extracting(x -> new String(x.key(), StandardCharsets.ISO_8859_1)).containsExactlyInAnyOrder("in-reply-to",
                "return");
    }

    @Test
    void replyChangegroupAndReplyPushkeyKeepTheirParametersInTheAdvisoryColumn() throws Exception {
        for (boolean mandatoryPushkey : new boolean[] {false, true}) {
            List<Part> parts = respond(mandatoryPushkey);
            Part cg = parts.stream().filter(p -> p.kind().equals("reply:changegroup")).findFirst().orElseThrow();
            assertAdvisoryReply(cg);
            // S07 section 4 table: the reply:pushkey part is mandatory (upper-case) whether or not the request part was, and its parameters stay in the advisory column
            Part pk = parts.stream().filter(p -> p.kind().equals("reply:pushkey")).findFirst().orElseThrow();
            assertAdvisoryReply(pk);
            assertThat(pk.mandatory()).isTrue();
        }
    }
}
