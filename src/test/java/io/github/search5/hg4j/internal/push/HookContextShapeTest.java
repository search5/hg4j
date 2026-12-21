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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.ChangegroupContext;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.hooks.HookContext;
import io.github.search5.hg4j.hooks.HookPoint;
import io.github.search5.hg4j.hooks.PushkeyContext;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * S03 section 10 precondition on the hook context type: in a server push, the context an application Java hook receives has the type appropriate to that point (a cast error would cancel the request as J-7 and
 * make this test fail), {@code repository()} is read-only and {@code env()} cannot be modified.
 */
class HookContextShapeTest {
    private record Seen(HookPoint point, Class<?> typed, boolean readOnly, boolean envImmutable, String hookType, boolean usable) {}

    private static Seen look(HookContext ctx, Class<?> typed) {
        boolean readOnly = false;
        boolean usable = false;
        Hg h = ctx.repository();
        try {
            h.tip().call();
            usable = true;
        } catch (Exception e) {
            usable = false;
        }
        try {
            h.commit();
        } catch (IllegalStateException e) {
            readOnly = true;
        }
        boolean immutable = false;
        try {
            ctx.env().put("HG_X", "1");
        } catch (UnsupportedOperationException e) {
            immutable = true;
        }
        return new Seen(ctx.point(), typed, readOnly, immutable, ctx.env().get("HG_HOOKTYPE"), usable);
    }

    @Test
    void serverPushHooksGetTypedReadOnlyContexts() throws Exception {
        List<Seen> seen = new ArrayList<>();
        List<String> order = new ArrayList<>();
        HgHooks hooks = HgHooks.builder()
                .onPreChangegroup(ctx -> {
                    ChangegroupContext c = ctx;
                    order.add("pre-changegroup");
                    seen.add(look(c, ChangegroupContext.class));
                    return true;
                })
                .onPrePushkey(ctx -> {
                    PushkeyContext c = ctx;
                    order.add("pre-pushkey " + c.namespace() + ":" + c.key());
                    seen.add(look(c, PushkeyContext.class));
                    return true;
                })
                .onPostPushkey(ctx -> {
                    PushkeyContext c = ctx;
                    order.add("post-pushkey " + c.namespace() + ":" + c.key());
                    seen.add(look(c, PushkeyContext.class));
                })
                .onPostChangegroup(ctx -> {
                    ChangegroupContext c = ctx;
                    order.add("post-changegroup " + c.nodes().size());
                    seen.add(look(c, ChangegroupContext.class));
                }).build();
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isFalse();
        }
        assertThat(order).hasSize(4);
        assertThat(order.get(0)).isEqualTo("pre-changegroup");
        assertThat(order).anyMatch(s -> s.startsWith("pre-pushkey bookmarks:"));
        assertThat(order).anyMatch(s -> s.startsWith("post-pushkey bookmarks:"));
        assertThat(order.get(3)).startsWith("post-changegroup");
        assertThat(seen).extracting(Seen::point).containsExactly(HookPoint.PRE_CHANGEGROUP, HookPoint.PRE_PUSHKEY,
                HookPoint.POST_PUSHKEY, HookPoint.POST_CHANGEGROUP);
        assertThat(seen).allSatisfy(s -> {
            assertThat(s.readOnly()).as(s.point() + " 쓰기 명령은 거절").isTrue();
            assertThat(s.envImmutable()).as(s.point() + " env 는 바꿀 수 없다").isTrue();
            assertThat(s.usable()).as(s.point() + " 훅 안에서 읽을 수 있다").isTrue();
        });
        assertThat(seen).extracting(Seen::hookType).containsExactly("prechangegroup", "prepushkey", "pushkey", "changegroup");
    }

    @Test
    void contextsStopWorkingAfterTheHookReturns() throws Exception {
        List<HookContext> kept = new ArrayList<>();
        HgHooks hooks = HgHooks.builder()
                .onPreChangegroup(ctx -> {
                    kept.add(ctx);
                    return true;
                })
                .onPostChangegroup(ctx -> kept.add(ctx)).build();
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            assertThat(fx.receiver().unbundle(fx.request(0).hooks(hooks)).rejected()).isFalse();
        }
        assertThat(kept).hasSize(2);
        for (HookContext c : kept) {
            assertThatThrownBy(() -> c.repository().tip().call()).isInstanceOf(IllegalStateException.class);
        }
    }
}
