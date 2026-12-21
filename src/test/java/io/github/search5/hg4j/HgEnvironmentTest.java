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
package io.github.search5.hg4j;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.hooks.HgHooks;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.Test;

/** The HgEnvironment builder (00 1.5, S03 C-8, D-7): immutability, independent builds, and defaults. */
class HgEnvironmentTest {
    @Test
    void 기본값() {
        HgEnvironment e = HgEnvironment.builder().build();
        assertThat(e.strictNodemap()).isFalse();
        assertThat(e.hooks().findNamed("x")).isNull();
        assertThat(e.hgExecutableForHooks()).isNull();
        assertThat(e.cloneBundlePublisher()).isNull();
        assertThat(e.bookmarkExclusion()).isNull();
        assertThat(e.eventListener()).isNull();
        assertThat(e.configOverride("a", "b")).isNull();
        assertThat(e.clock().getZone()).isEqualTo(Clock.systemDefaultZone().getZone());
        assertThat(e.environmentVariables()).isEqualTo(System.getenv());
        Executor ex = e.callbackExecutor();
        assertThat(ex).isNotNull();
    }

    @Test
    void 기본_콜백_실행기는_가상_스레드에서_돌린다() throws Exception {
        HgEnvironment e = HgEnvironment.builder().build();
        java.util.concurrent.CompletableFuture<Boolean> f = new java.util.concurrent.CompletableFuture<>();
        e.callbackExecutor().execute(() -> f.complete(Thread.currentThread().isVirtual()));
        assertThat(f.get(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void 설정한_값이_그대로_나오고_환경_변수와_덮어쓰기는_복사본이다() {
        Map<String, String> vars = new java.util.HashMap<>(Map.of("HGRCPATH", "x"));
        Clock fixed = Clock.fixed(Instant.parse("2020-01-01T00:00:00Z"), ZoneOffset.UTC);
        HgHooks hooks = HgHooks.builder().named("g", ctx -> true).build();
        Path hg = Path.of("/opt/hg");
        HgEnvironment e = HgEnvironment.builder().environmentVariables(vars).configOverride("lfs", "url", "null://")
                .clock(fixed).strictNodemap(true).hooks(hooks).hgExecutableForHooks(hg).bookmarkExclusion(n -> n.startsWith("x"))
                .build();
        vars.put("LATER", "1");
        assertThat(e.environmentVariables()).containsOnly(Map.entry("HGRCPATH", "x"));
        assertThatThrownBy(() -> e.environmentVariables().put("a", "b")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(e.configOverride("lfs", "url")).isEqualTo("null://");
        assertThat(e.configOverride("lfs", "other")).isNull();
        assertThat(e.clock()).isSameAs(fixed);
        assertThat(e.strictNodemap()).isTrue();
        assertThat(e.hooks()).isSameAs(hooks);
        assertThat(e.hgExecutableForHooks()).isEqualTo(hg);
        assertThat(e.bookmarkExclusion().test("xy")).isTrue();
    }

    @Test
    void 같은_빌더로_여러_번_build_해도_각각_독립이다() {
        HgEnvironment.Builder b = HgEnvironment.builder().configOverride("a", "b", "1");
        HgEnvironment first = b.build();
        b.configOverride("a", "b", "2").strictNodemap(true);
        HgEnvironment second = b.build();
        assertThat(first.configOverride("a", "b")).isEqualTo("1");
        assertThat(first.strictNodemap()).isFalse();
        assertThat(second.configOverride("a", "b")).isEqualTo("2");
        assertThat(second.strictNodemap()).isTrue();
    }

    @Test
    void 덮어쓰기의_section_에_점이_있어도_이름과_섞이지_않는다() {
        HgEnvironment e = HgEnvironment.builder().configOverride("clone-bundles", "auto-generate.formats", "gzip-v2")
                .configOverride("a.c", "k", "v").build();
        assertThat(e.configOverride("clone-bundles", "auto-generate.formats")).isEqualTo("gzip-v2");
        assertThat(e.configOverride("clone-bundles.auto-generate", "formats")).isNull();
        assertThat(e.configOverride("a.c", "k")).isEqualTo("v");
    }
}
