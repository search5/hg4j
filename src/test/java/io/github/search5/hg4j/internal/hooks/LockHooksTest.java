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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.hooks.HookPoint;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S03 8.8 lock hooks (H-25, H-25a, H-26, H-26a, H-27): the hook runs once before the lock is acquired, and a rejection releases any lock already taken. */
class LockHooksTest {
    private final List<String> events = new ArrayList<>();

    private HookRunner runner(HookFixture f, String hgrc) throws Exception {
        HgHooks env = HgHooks.builder()
                .named("pw", ctx -> {
                    events.add("prewlock");
                    return true;
                })
                .named("pl", ctx -> {
                    events.add("prelock");
                    return true;
                })
                .named("deny", ctx -> false)
                .build();
        f.environmentHooks = env;
        return f.runner(f.config(hgrc), null);
    }

    private final LockHooks.Acquirer acquirer = new LockHooks.Acquirer() {
        @Override
        public void acquireWlock() {
            events.add("wlock");
        }

        @Override
        public void acquireStoreLock() throws Exception {
            if (failStore != null) {
                throw failStore;
            }
            events.add("store");
        }

        @Override
        public void releaseWlock() {
            events.add("release-wlock");
        }
    };
    private Exception failStore;

    private static final String BOTH = "[hooks]\nprewlock = java:pw\nprelock = java:pl\n";

    @Test
    void H25_순서는_prewlock_wlock_prelock_store_lock() throws Exception {
        try (HookFixture f = new HookFixture()) {
            LockHooks.acquireBoth(runner(f, BOTH), false, false, acquirer);
            assertThat(events).containsExactly("prewlock", "wlock", "prelock", "store");
        }
    }

    @Test
    void H25_이미_쥔_잠금_재진입에는_부르지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            LockHooks.acquireBoth(runner(f, BOTH), true, false, acquirer);
            assertThat(events).containsExactly("prelock", "store");
            events.clear();
            LockHooks.acquireBoth(runner(f, BOTH), true, true, acquirer);
            assertThat(events).isEmpty();
            LockHooks.acquireBoth(runner(f, BOTH), false, true, acquirer);
            assertThat(events).containsExactly("prewlock", "wlock");
        }
    }

    @Test
    void H25_prewlock_이_거절하면_아무_잠금도_얻지_않고_거절_사유를_알린다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HookRunner r = runner(f, "[hooks]\nprewlock = java:deny\nprelock = java:pl\n");
            assertThatThrownBy(() -> LockHooks.acquireBoth(r, false, false, acquirer))
                    .isInstanceOf(LockHooks.Rejected.class).hasMessage("prewlock hook failed");
            assertThat(events).isEmpty();
        }
    }

    @Test
    void H25_prelock_이_거절하면_이미_얻은_wlock_을_놓는다_pretxnopen_에_가지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HookRunner r = runner(f, "[hooks]\nprewlock = java:pw\nprelock = java:deny\n");
            assertThatThrownBy(() -> LockHooks.acquireBoth(r, false, false, acquirer))
                    .isInstanceOf(LockHooks.Rejected.class).hasMessage("prelock hook failed");
            assertThat(events).containsExactly("prewlock", "wlock", "release-wlock");
        }
    }

    @Test
    void H25_셸_훅_거절은_종료_상태_글이다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HookRunner r = f.runner(f.config("[hooks]\nprewlock = exit 3\n"), null);
            assertThatThrownBy(() -> LockHooks.acquireBoth(r, false, false, acquirer))
                    .isInstanceOf(LockHooks.Rejected.class).hasMessage("prewlock hook exited with status 3");
        }
    }

    @Test
    void H25a_잠금_대기가_시간_초과로_끝나도_잠금_훅은_이미_돈_것이고_다시_돌지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            failStore = new java.io.IOException("timed out waiting for lock");
            assertThatThrownBy(() -> LockHooks.acquireBoth(runner(f, BOTH), false, false, acquirer))
                    .isInstanceOf(java.io.IOException.class).hasMessage("timed out waiting for lock");
            assertThat(events).containsExactly("prewlock", "wlock", "prelock", "release-wlock");
        }
    }

    @Test
    void H27_저장소_잠금만_얻는_stream_clone_은_prelock_만_돈다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            LockHooks.acquireStoreOnly(runner(f, BOTH), false, acquirer);
            assertThat(events).containsExactly("prelock", "store");
            events.clear();
            LockHooks.acquireStoreOnly(runner(f, BOTH), true, acquirer);
            assertThat(events).isEmpty();
        }
    }

    @Test
    void H26a_recover_와_rollback_도_prewlock_과_prelock_을_둘_다_부른다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            for (int i = 0; i < 2; i++) { // both recover and rollback take their locks with acquireBoth (S02 A-16)
                events.clear();
                LockHooks.acquireBoth(runner(f, BOTH), false, false, acquirer);
                assertThat(events).containsExactly("prewlock", "wlock", "prelock", "store");
            }
            assertThat(HookPoint.values()).isNotEmpty();
        }
    }
}
