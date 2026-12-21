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
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Running out of heap while receiving (unbundle, pull, push reception) ends with {@code RESOURCE} instead of an
 * {@code OutOfMemoryError}, as it already does for merge and query, and the repository is left unchanged. Push reception
 * answers with a rejection rather than throwing. Requires a real {@code hg} to build the source repository. The injection
 * point is a JVM-wide setting, so the test runs serially.
 */
@Tag("serial")
class ReceiveHeapRuleTest {
    @AfterEach
    void clear() {
        HeapInjection.at = null;
    }

    private static void exhaustWhileApplying() {
        HeapInjection.at = "exchange.apply"::equals;
    }

    private static Path source(Path dir) throws Exception {
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
        Files.writeString(src.resolve("x"), "x\n");
        assertThat(TestHg.run(src, "ci", "-qAm", "x", "-d", "2 0").rc()).isZero();
        return src;
    }

    private static Path empty(Path dir, String name) throws Exception {
        Path dest = dir.resolve(name);
        assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
        return dest;
    }

    private static void unchanged(Path dest) throws Exception {
        assertThat(TestHg.run(dest, "log", "-T", "{rev} ").out().trim()).isEmpty();
        assertThat(TestHg.run(dest, "verify", "-q").rc()).isZero();
        assertThat(dest.resolve(".hg/store/journal")).doesNotExist();
    }

    @Test
    void unbundleAndPullReportResource() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("rheap-");
        try {
            Path src = source(dir);
            Path bundle = dir.resolve("b.hg");
            assertThat(TestHg.run(src, "bundle", "-q", "--all", bundle.toString()).rc()).isZero();
            Path a = empty(dir, "a");
            Path b = empty(dir, "b");
            exhaustWhileApplying();
            try (Hg hg = Hg.open(a)) {
                Throwable t = catchThrowable(() -> hg.unbundle().setSource(bundle).call());
                assertThat(t).isInstanceOfSatisfying(HgLimitException.class,
                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
            }
            var options = io.github.search5.hg4j.OpenOptions.defaults().environment(HgEnvironment.builder()
                    .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build());
            try (Hg hg = Hg.open(b, options)) {
                Throwable t = catchThrowable(() -> hg.pull().setSource(src.toString()).call());
                assertThat(t).isInstanceOfSatisfying(HgLimitException.class,
                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
            }
            unchanged(a);
            unchanged(b);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void pushReceptionRefusesInsteadOfThrowing() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("rheappush-");
        try {
            Path src = source(dir);
            Path bundle = dir.resolve("b.hg");
            assertThat(TestHg.run(src, "bundle", "-q", "--all", "--type", "none-v2", bundle.toString()).rc()).isZero();
            Path dest = empty(dir, "dest");
            exhaustWhileApplying();
            PushResponse r = new PushReceiver(OpenRepo.open(dest, HgEnvironment.builder().build()), new PushPolicy())
                    .unbundle(new UnbundleRequest(new ByteArrayInputStream(Files.readAllBytes(bundle))));
            assertThat(r.rejected()).isTrue();
            assertThat(new String(r.bodyBytes(), StandardCharsets.UTF_8)).contains("not enough memory to finish the request");
            unchanged(dest);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
