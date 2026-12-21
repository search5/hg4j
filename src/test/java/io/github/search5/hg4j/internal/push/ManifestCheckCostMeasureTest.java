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

import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Cost of checking a new manifest received by push. Pushes a repository (made with hg debugbuilddag -n) in which the manifest gains one file per revision, timing it
 * at 1000, 2000 and 3000 revisions to see whether the cost grows quadratically. If the environment variable {@code MFCOST_BUNDLE} holds a bundle path, only that bundle is measured.
 */
@Tag("measure")
class ManifestCheckCostMeasureTest {
    @Test
    void measure() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path dir = SafeFiles.newTempDir("mfcost-");
        try {
            String ext = System.getenv("MFCOST_BUNDLE");
            for (int n : ext != null ? new int[] {0} : new int[] {1000, 2000, 3000}) {
                Path b = dir.resolve("b" + n + ".hg");
                if (ext != null) {
                    b = Path.of(ext);
                } else {
                    Path src = dir.resolve("src" + n);
                    assumeTrue(TestHg.run(dir, "init", src.toString()).rc() == 0);
                    TestHg.run(src, "-R", src.toString(), "debugbuilddag", "-n", "+" + n);
                    assumeTrue(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--base", "null", "--type", "none-v2", b.toString()).rc() == 0);
                }
                byte[] cg;
                try (InputStream in = Files.newInputStream(b); BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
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
                    w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03".getBytes(StandardCharsets.ISO_8859_1));
                    try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                        po.write(cg);
                    }
                    w.finish();
                }
                Path dest = dir.resolve("dest" + n);
                TestHg.run(dir, "init", dest.toString());
                OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
                long t0 = System.nanoTime();
                PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(out.toByteArray())));
                long ms = (System.nanoTime() - t0) / 1_000_000;
                System.out.println("MFCOST revs=" + n + " bytes=" + cg.length + " ms=" + ms + " rejected=" + r.rejected() + (r.rejected() ? " " + new String(r.bodyBytes(), StandardCharsets.ISO_8859_1).replace((char) 0, (char) 126).replace((char) 10, (char) 124) : ""));
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
