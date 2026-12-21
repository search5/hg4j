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
package io.github.search5.hg4j.internal.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.hooks.ChangegroupContext;
import io.github.search5.hg4j.hooks.HgHook;
import io.github.search5.hg4j.hooks.HgHookAbortException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.hooks.HgPostHook;
import io.github.search5.hg4j.hooks.HookContext;
import io.github.search5.hg4j.hooks.HookPoint;
import io.github.search5.hg4j.hooks.PushkeyContext;
import io.github.search5.hg4j.hooks.TransactionContext;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S03 8.7 (H-21), 8.7a (H-21a) and 10.3 (J-1, J-5 to J-8): {@code python:} and {@code java:} hooks. */
class JavaHooksTest {
    private final List<String> events = new ArrayList<>();

    private HgHook<HookContext> pre(String name, boolean result) {
        return ctx -> {
            events.add(name);
            return result;
        };
    }

    private HgPostHook<HookContext> post(String name) {
        return ctx -> events.add(name);
    }

    private HookResult run(HookFixture f, String type, String hgrc, HgHooks env, HgHooks request, ByteArrayOutputStream out)
            throws Exception {
        f.environmentHooks = env;
        HookContext ctx = typedContext(type);
        return f.runner(f.config(hgrc), request).run(type, Map.of("HG_X", "1"), ctx, out);
    }

    /** A context of the type matching the hook kind (in production the server creates it). */
    private static HookContext typedContext(String type) {
        HookPoint point = HookKinds.javaPoint(type);
        Map<String, String> env = Map.of("HG_X", "1");
        if (point == HookPoint.PRE_PUSHKEY || point == HookPoint.POST_PUSHKEY) {
            return new FakePushkey(point, env);
        }
        if (point == HookPoint.PRE_CHANGEGROUP || point == HookPoint.POST_CHANGEGROUP) {
            return new FakeChangegroup(point, env);
        }
        return HookFixture.context(point, env);
    }

    private record FakePushkey(HookPoint point, Map<String, String> env) implements PushkeyContext {
        @Override
        public String namespace() {
            return "bookmarks";
        }

        @Override
        public String key() {
            return "main";
        }

        @Override
        public String oldValue() {
            return "";
        }

        @Override
        public String newValue() {
            return "abc";
        }

        @Override
        public io.github.search5.hg4j.api.Hg repository() {
            throw new UnsupportedOperationException();
        }
    }

    private record FakeChangegroup(HookPoint point, Map<String, String> env) implements ChangegroupContext {
        @Override
        public List<io.github.search5.hg4j.NodeId> nodes() {
            return List.of();
        }

        @Override
        public List<io.github.search5.hg4j.NodeId> revealedNodes() {
            return List.of();
        }

        @Override
        public io.github.search5.hg4j.api.Hg repository() {
            throw new UnsupportedOperationException();
        }
    }

    private HookResult run(HookFixture f, String type, String hgrc, HgHooks env, HgHooks request) throws Exception {
        return run(f, type, hgrc, env, request, new ByteArrayOutputStream());
    }

    private static final HgHooks NONE = HgHooks.builder().build();

    @Test
    void H21a_등록한_이름은_불리고_문맥을_받는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().named("guard", ctx -> {
                events.add("guard:" + ctx.env().get("HG_X"));
                return true;
            }).build();
            HookResult r = run(f, "prepushkey", "[hooks]\nprepushkey.g = java:guard\n", env, null);
            assertThat(r.rejected()).isFalse();
            assertThat(events).containsExactly("guard:1");
            assertThat(r.ran()).containsExactly("prepushkey.g");
        }
    }

    @Test
    void H21a_등록하지_않은_이름은_거절_종류에서_동작_취소_조용히_건너뛰지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HookResult r = run(f, "prechangegroup", "[hooks]\nprechangegroup.g = java:nobody\n", NONE, null);
            assertThat(r.rejected()).isTrue();
            assertThat(r.message()).isEqualTo("prechangegroup.g hook is invalid: no such java hook");
        }
    }

    @Test
    void H21a_등록하지_않은_이름은_사후_종류에서_경고만_하고_나머지를_돌린다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().namedPost("ok", post("ok")).build();
            HookResult r = run(f, "changegroup", "[hooks]\nchangegroup.a = java:nobody\nchangegroup.b = java:ok\n", env, null);
            assertThat(r.rejected()).isFalse();
            assertThat(r.warnings()).hasSize(1).first().asString().contains("changegroup.a").contains("no such java hook");
            assertThat(events).containsExactly("ok");
        }
    }

    @Test
    void H21a_사후_시점에_사전_훅_이름을_연결하면_없는_이름과_같다_사전_시점에_사후_훅_이름도_같다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().named("pre-only", pre("pre-only", true)).namedPost("post-only", post("post-only")).build();
            assertThat(run(f, "changegroup", "[hooks]\nchangegroup = java:pre-only\n", env, null).warnings()).hasSize(1);
            assertThat(run(f, "prechangegroup", "[hooks]\nprechangegroup = java:post-only\n", env, null).rejected()).isTrue();
            assertThat(events).isEmpty();
        }
    }

    @Test
    void H21a_이름_모양이_틀리면_등록되지_않은_것이다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HookResult r = run(f, "prechangegroup", "[hooks]\nprechangegroup = java:bad name!\n", NONE, null);
            assertThat(r.rejected()).isTrue();
            assertThat(r.message()).contains("is invalid");
        }
    }

    @Test
    void J1_같은_종류의_셸_훅이_모두_성공한_뒤_Java_훅을_부른다_설정_순서와_무관하다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().named("g", pre("java-g", true)).onPrePushkey(ctx -> {
                events.add("java-unnamed-env");
                return true;
            }).build();
            HgHooks request = HgHooks.builder().onPrePushkey(ctx -> {
                events.add("java-unnamed-request");
                return true;
            }).build();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            HookResult r = run(f, "prepushkey", "[hooks]\nprepushkey.a = java:g\nprepushkey.b = echo shell-b\nprepushkey.c = echo shell-c\n",
                    env, request, out);
            assertThat(r.rejected()).isFalse();
            assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("shell-b\nshell-c\n");
            assertThat(events).containsExactly("java-g", "java-unnamed-env", "java-unnamed-request");
            assertThat(r.ran()).containsExactly("prepushkey.b", "prepushkey.c", "prepushkey.a", "prepushkey", "prepushkey");
        }
    }

    @Test
    void H21a_셸_훅이_거절하면_Java_훅은_돌지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().named("g", pre("java-g", true)).build();
            HookResult r = run(f, "prepushkey", "[hooks]\nprepushkey.a = java:g\nprepushkey.b = exit 4\n", env, null);
            assertThat(r.rejected()).isTrue();
            assertThat(r.message()).isEqualTo("prepushkey.b hook exited with status 4");
            assertThat(events).isEmpty();
        }
    }

    @Test
    void J5_사전_훅이_false_면_요청_전체_취소_메시지는_이름_hook_failed_이고_뒤_훅은_돌지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().named("no", pre("no", false)).named("later", pre("later", true)).build();
            HookResult r = run(f, "prepushkey", "[hooks]\nprepushkey.x = java:no\nprepushkey.y = java:later\n", env, null);
            assertThat(r.rejected()).isTrue();
            assertThat(r.message()).isEqualTo("prepushkey.x hook failed");
            assertThat(r.reason()).isNull();
            assertThat(events).containsExactly("no");
        }
    }

    @Test
    void J5_이름_없는_훅의_거절_글은_종류_이름을_쓴다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().onPreChangegroup(ctx -> false).build();
            HookResult r = run(f, "prechangegroup", "[hooks]\n", env, null);
            assertThat(r.message()).isEqualTo("prechangegroup hook failed");
        }
    }

    @Test
    void J6_HgHookAbortException_의_이유는_그대로_전한다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().named("g", ctx -> {
                throw new HgHookAbortException("protected bookmark main");
            }).build();
            HookResult r = run(f, "prepushkey", "[hooks]\nprepushkey.g = java:g\n", env, null);
            assertThat(r.rejected()).isTrue();
            assertThat(r.reason()).isEqualTo("protected bookmark main");
            assertThat(r.message()).isEqualTo("prepushkey.g hook failed: protected bookmark main");
        }
    }

    @Test
    void J7_그_밖의_예외도_취소하되_글에_내부_정보를_싣지_않고_원인으로만_보존한다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            IllegalStateException boom = new IllegalStateException("/srv/secret/path 에서 실패");
            HgHooks env = HgHooks.builder().named("g", ctx -> {
                throw boom;
            }).build();
            HookResult r = run(f, "prepushkey", "[hooks]\nprepushkey.g = java:g\n", env, null);
            assertThat(r.rejected()).isTrue();
            assertThat(r.message()).isEqualTo("prepushkey.g hook failed").doesNotContain("secret");
            assertThat(r.reason()).isNull();
            assertThat(r.cause()).isSameAs(boom);
        }
    }

    @Test
    void 요청의_이름은_같은_이름의_환경_훅을_이긴다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().named("g", pre("env-g", true)).build();
            HgHooks request = HgHooks.builder().named("g", pre("request-g", true)).build();
            run(f, "prepushkey", "[hooks]\nprepushkey = java:g\n", env, request);
            assertThat(events).containsExactly("request-g");
        }
    }

    @Test
    void J8_사후_Java_훅의_예외는_경고로만_남고_나머지를_모두_돌린다_반환은_취소가_아니다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HgHooks env = HgHooks.builder().namedPost("bad", ctx -> {
                throw new IllegalStateException("x");
            }).namedPost("good", post("good")).onPostPushkey(ctx -> events.add("unnamed")).build();
            HookResult r = run(f, "pushkey", "[hooks]\npushkey.a = java:bad\npushkey.b = java:good\n", env, null);
            assertThat(r.rejected()).isFalse();
            assertThat(r.warnings()).hasSize(1);
            assertThat(events).containsExactly("good", "unnamed");
        }
    }

    @Test
    void 형이_있는_이름_없는_훅은_받은_문맥을_그_형으로_받는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            List<String> seen = new ArrayList<>();
            HgHooks env = HgHooks.builder().onPrePushkey(ctx -> {
                seen.add(ctx.namespace() + ":" + ctx.key() + ":" + ctx.oldValue() + ":" + ctx.newValue());
                return true;
            }).build();
            f.environmentHooks = env;
            PushkeyContext pk = new PushkeyContext() {
                @Override
                public String namespace() {
                    return "bookmarks";
                }

                @Override
                public String key() {
                    return "main";
                }

                @Override
                public String oldValue() {
                    return "";
                }

                @Override
                public String newValue() {
                    return "abc";
                }

                @Override
                public HookPoint point() {
                    return HookPoint.PRE_PUSHKEY;
                }

                @Override
                public io.github.search5.hg4j.api.Hg repository() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Map<String, String> env() {
                    return Map.of();
                }
            };
            HookResult r = f.runner(f.config("[hooks]\n"), null).run("prepushkey", Map.of(), pk, new ByteArrayOutputStream());
            assertThat(r.rejected()).isFalse();
            assertThat(seen).containsExactly("bookmarks:main::abc");
        }
    }

    @Test
    void D15_runJavaPoint_는_셸_훅_없이_그_시점의_이름_없는_Java_훅만_돌린다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            f.environmentHooks = HgHooks.builder().onPreTransaction(ctx -> {
                events.add("tx");
                return true;
            }).build();
            HgHooks request = HgHooks.builder().onPreTransaction(ctx -> false).build();
            HookRunner r = f.runner(f.config("[hooks]\npretxnopen = exit 1\n"), request);
            TransactionContext tx = new TransactionContext() {
                @Override
                public io.github.search5.hg4j.OperationKind operation() {
                    return io.github.search5.hg4j.OperationKind.UNBUNDLE;
                }

                @Override
                public HookPoint point() {
                    return HookPoint.PRE_TRANSACTION;
                }

                @Override
                public io.github.search5.hg4j.api.Hg repository() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Map<String, String> env() {
                    return Map.of();
                }
            };
            HookResult res = r.runJavaPoint(HookPoint.PRE_TRANSACTION, tx);
            assertThat(events).containsExactly("tx");
            assertThat(res.rejected()).isTrue();
            assertThat(res.message()).isEqualTo("pretransaction hook failed");
        }
    }

    @Test
    void H21_python_값은_조용히_건너뛰지_않는다_거절_종류는_그_자리에서_취소_뒤의_훅은_돌지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran3 r = new Ran3(f, "[hooks]\npretxnchangegroup.a = echo a\npretxnchangegroup.b = python:mod.func\n"
                    + "pretxnchangegroup.c = echo c\n", "pretxnchangegroup");
            assertThat(r.result.rejected()).isTrue();
            assertThat(r.result.message()).isEqualTo("pretxnchangegroup.b hook is invalid: python hooks are not supported");
            assertThat(r.output).isEqualTo("a\n");
        }
    }

    @Test
    void H21_사후_종류의_python_값은_경고만_남기고_계속한다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran3 r = new Ran3(f, "[hooks]\nchangegroup.a = python:mod.func\nchangegroup.b = echo b\n", "changegroup");
            assertThat(r.result.rejected()).isFalse();
            assertThat(r.result.warnings()).hasSize(1).first().asString().contains("changegroup.a").contains("python");
            assertThat(r.output).isEqualTo("b\n");
        }
    }

    /**
     * R3b1-02, observed with hg 7.2 (pretxncommit): only the lowercase prefix {@code python:} makes a Python hook (even with an empty or whitespace-containing remainder it is a Python hook
     * with an invalid value). A different case such as {@code Python:x} or {@code JAVA:x} is a shell command (status 127 because the command does not exist), and leading whitespace is already stripped from the configuration
     * value. {@code java:} is a prefix that exists only in this library: it binds only in lowercase, and an empty name or a name containing whitespace is an unregistered
     * name.
     */
    @Test
    void R3b1_02_접두어_모양은_소문자_python_만_파이썬_훅이고_java_는_소문자만_연결한다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            for (String v : List.of("python:x", " python:x", "python:", "python: ", "python:a b", "python:a.b.c")) {
                Ran3 r = new Ran3(f, "[hooks]\npretxncommit.a = " + v + "\n", "pretxncommit");
                assertThat(r.result.rejected()).as(v).isTrue();
                assertThat(r.result.message()).as(v).isEqualTo("pretxncommit.a hook is invalid: python hooks are not supported");
            }
            for (String v : List.of("Python:x", "JAVA:foo", "PYTHON:x")) {
                Ran3 r = new Ran3(f, "[hooks]\npretxncommit.a = " + v + "\n", "pretxncommit");
                assertThat(r.result.rejected()).as(v).isTrue();
                assertThat(r.result.message()).as(v).isEqualTo("pretxncommit.a hook exited with status 127");
            }
            for (String v : List.of("java:", "java: a b", "java:a.b", "java:a:b")) {
                Ran3 r = new Ran3(f, "[hooks]\npretxncommit.a = " + v + "\n", "pretxncommit");
                assertThat(r.result.rejected()).as(v).isTrue();
                assertThat(r.result.message()).as(v).contains("pretxncommit.a hook is invalid");
            }
        }
    }

    /** Small helper that runs one hook and collects its result and output. */
    private static final class Ran3 {
        final HookResult result;
        final String output;

        Ran3(HookFixture f, String hgrc, String type) throws Exception {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            this.result = f.runner(hgrc).run(type, Map.of(), null, out);
            this.output = out.toString(StandardCharsets.UTF_8);
        }
    }
}
