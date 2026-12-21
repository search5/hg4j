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
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S13 O-11b (c): a damaged getbundle answer (cut, changed bytes) makes pull end with a declared refusal, never INTERNAL. */
class CorruptPullResponseNeverInternalTest {
    @Test
    void aDamagedGetbundleAnswerIsRefusedWithADeclaredKind() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("corruptpull");
        try {
            Path src = work.resolve("src");
            assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
            for (int i = 1; i <= 3; i++) {
                Files.writeString(src.resolve("f" + i), "line" + i + "\n".repeat(i));
                assertThat(TestHg.run(src, "add", "f" + i).rc()).isZero();
                assertThat(TestHg.run(src, "commit", "-m", "c" + i).rc()).isZero();
            }
            assertThat(TestHg.run(src, "bookmark", "-r", "1", "bm").rc()).isZero();
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            AtomicReference<byte[]> original = new AtomicReference<>();
            AtomicReference<byte[]> variant = new AtomicReference<>();
            Map<String, Integer> seen = new TreeMap<>();
            List<String> bad = new ArrayList<>();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
                    TamperProxy proxy = new TamperProxy(serve.port, Set.of(), Map.of(), "", 0).transform("getbundle", b -> {
                        if (original.get() == null) {
                            original.set(b.clone());
                        }
                        return variant.get() == null ? b : variant.get();
                    })) {
                String url = "http://127.0.0.1:" + proxy.port + "/";
                int n = 0;
                Throwable first = pull(work, env, url, n++);
                assertThat(first).as("the intact answer").isNull();
                byte[] good = original.get();
                assertThat(good).isNotNull();
                List<byte[]> variants = new ArrayList<>();
                List<String> names = new ArrayList<>();
                int stride = Math.max(1, good.length / 150);
                for (int cut = 0; cut < good.length; cut += stride) {
                    variants.add(java.util.Arrays.copyOf(good, cut));
                    names.add("cut@" + cut);
                }
                for (int i = 0; i < good.length; i += stride) {
                    for (int v : new int[] {0xFF, 0x80}) {
                        byte[] m = good.clone();
                        m[i] = (byte) v;
                        variants.add(m);
                        names.add("set@" + i + "=" + v);
                    }
                }
                for (int k = 0; k < variants.size(); k++) {
                    variant.set(variants.get(k));
                    Throwable t = pull(work, env, url, n++);
                    String key = t == null ? "ok" : t.getClass().getSimpleName() + (t instanceof HgException h ? ":" + h.kind() : "");
                    seen.merge(key, 1, Integer::sum);
                    boolean declared = t == null || (t instanceof HgException h && h.kind() != HgErrorKind.INTERNAL);
                    if (!declared && bad.size() < 15) {
                        bad.add(names.get(k) + " -> " + t + (t.getCause() != null ? " / cause " + t.getCause() : ""));
                    }
                }
            }
            System.out.println("CORRUPT-PULL " + seen);
            assertThat(bad).as("not a declared refusal: " + seen).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static Throwable pull(Path work, HgEnvironment env, String url, int n) throws Exception {
        Path dst = work.resolve("d" + n);
        assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            try {
                h.pull().setSource(url).call();
                return null;
            } catch (Throwable t) {
                return t;
            }
        } finally {
            SafeFiles.deleteTree(dst);
        }
    }
}
