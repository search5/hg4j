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
package io.github.search5.hg4j.hooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Unit test of the {@code HgHooks} registry (S03 8.7a, section 10): named hooks, unnamed hooks per hook point, and immutability. No hg needed. */
class HgHooksTest {
    private static final HgHook<HookContext> ALLOW = ctx -> true;
    private static final HgPostHook<HookContext> NOTE = ctx -> { };

    @Test
    void 빈_모음은_아무것도_찾지_못한다() {
        HgHooks h = HgHooks.builder().build();
        assertThat(h.findNamed("x")).isNull();
        assertThat(h.findNamedPost("x")).isNull();
        for (HookPoint p : HookPoint.values()) {
            assertThat(h.unnamedFor(p)).isEmpty();
            assertThat(h.unnamedPostFor(p)).isEmpty();
        }
    }

    @Test
    void 이름_붙은_훅은_앞뒤_공백을_떼고_등록하고_대소문자를_구별한다() {
        HgHooks h = HgHooks.builder().named("  ref-guard ", ALLOW).namedPost("Audit", NOTE).build();
        assertThat(h.findNamed("ref-guard")).isSameAs(ALLOW);
        assertThat(h.findNamed("REF-GUARD")).isNull();
        assertThat(h.findNamedPost("Audit")).isSameAs(NOTE);
        assertThat(h.findNamedPost("audit")).isNull();
        assertThat(h.findNamed("Audit")).as("사전 훅과 사후 훅의 이름은 따로다").isNull();
    }

    @Test
    void 이름은_영문자_숫자_밑줄_점_하이픈만_받고_같은_종류의_같은_이름은_거절한다() {
        assertThatThrownBy(() -> HgHooks.builder().named("a b", ALLOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HgHooks.builder().named("", ALLOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HgHooks.builder().namedPost("한글", NOTE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HgHooks.builder().named("x", ALLOW).named(" x", ALLOW)).isInstanceOf(IllegalArgumentException.class);
        HgHooks.builder().named("x.y_z-1", ALLOW).namedPost("x.y_z-1", NOTE).build();
    }

    @Test
    void 이름_없는_훅은_시점마다_등록_순서로_모인다() {
        HgHook<PushkeyContext> a = ctx -> true;
        HgHook<PushkeyContext> b = ctx -> false;
        HgPostHook<ChangegroupContext> post = ctx -> { };
        HgHooks h = HgHooks.builder().onPrePushkey(a).onPrePushkey(b).onPostChangegroup(post).build();
        assertThat(h.unnamedFor(HookPoint.PRE_PUSHKEY)).containsExactly(a, b);
        assertThat(h.unnamedFor(HookPoint.PRE_CHANGEGROUP)).isEmpty();
        assertThat(h.unnamedPostFor(HookPoint.POST_CHANGEGROUP)).containsExactly(post);
        assertThat(h.unnamedPostFor(HookPoint.POST_PUSHKEY)).isEmpty();
    }

    @Test
    void 사전_시점에_사후_훅_목록을_묻거나_그_반대면_빈_목록이다() {
        HgHooks h = HgHooks.builder().onPrePushkey(ctx -> true).onPostPushkey(ctx -> { }).build();
        assertThat(h.unnamedPostFor(HookPoint.PRE_PUSHKEY)).isEmpty();
        assertThat(h.unnamedFor(HookPoint.POST_PUSHKEY)).isEmpty();
    }

    @Test
    void 모든_시점의_등록_메서드가_자기_시점에_들어간다() {
        HgHook<TransactionContext> pt = ctx -> true;
        HgHook<ChangegroupContext> pc = ctx -> true;
        HgHook<PushkeyContext> pp = ctx -> true;
        HgPostHook<PushkeyContext> qp = ctx -> { };
        HgPostHook<ChangegroupContext> qc = ctx -> { };
        HgHook<CommitContext> cc = ctx -> true;
        HgHooks h = HgHooks.builder().onPreTransaction(pt).onPreChangegroup(pc).onPrePushkey(pp).onPostPushkey(qp)
                .onPostChangegroup(qc).onPreCommitChangeset(cc).build();
        assertThat(h.unnamedFor(HookPoint.PRE_TRANSACTION)).containsExactly(pt);
        assertThat(h.unnamedFor(HookPoint.PRE_CHANGEGROUP)).containsExactly(pc);
        assertThat(h.unnamedFor(HookPoint.PRE_PUSHKEY)).containsExactly(pp);
        assertThat(h.unnamedPostFor(HookPoint.POST_PUSHKEY)).containsExactly(qp);
        assertThat(h.unnamedPostFor(HookPoint.POST_CHANGEGROUP)).containsExactly(qc);
        assertThat(h.unnamedFor(HookPoint.PRE_COMMIT_CHANGESET)).containsExactly(cc);
    }

    @Test
    void 만든_모음은_빌더를_더_바꿔도_변하지_않고_돌려준_목록은_고칠_수_없다() {
        HgHooks.Builder b = HgHooks.builder().onPrePushkey(ctx -> true);
        HgHooks first = b.build();
        b.onPrePushkey(ctx -> false).named("later", ALLOW);
        assertThat(first.unnamedFor(HookPoint.PRE_PUSHKEY)).hasSize(1);
        assertThat(first.findNamed("later")).isNull();
        assertThat(b.build().unnamedFor(HookPoint.PRE_PUSHKEY)).hasSize(2);
        assertThatThrownBy(() -> first.unnamedFor(HookPoint.PRE_PUSHKEY).clear()).isInstanceOf(UnsupportedOperationException.class);
    }
}
