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

import io.github.search5.hg4j.internal.hooks.HookRegistry;
import org.jspecify.annotations.Nullable;
import java.util.List;

/** Implementation of {@link HgHooks}; the content lives in {@link HookRegistry}. It is in this package because the public class has a package-private constructor. */
final class HgHooksImpl extends HgHooks {
    private final HookRegistry registry;

    HgHooksImpl(HookRegistry registry) {
        this.registry = registry;
    }

    @Override
    public @Nullable HgHook<? super HookContext> findNamed(String name) {
        return registry.findNamed(name);
    }

    @Override
    public @Nullable HgPostHook<? super HookContext> findNamedPost(String name) {
        return registry.findNamedPost(name);
    }

    @Override
    public List<HgHook<? extends HookContext>> unnamedFor(HookPoint point) {
        return registry.unnamedFor(point);
    }

    @Override
    public List<HgPostHook<? extends HookContext>> unnamedPostFor(HookPoint point) {
        return registry.unnamedPostFor(point);
    }

    /** Builder implementation. */
    static final class BuilderImpl implements HgHooks.Builder {
        private final HookRegistry.Builder b = new HookRegistry.Builder();

        @Override
        public Builder named(String name, HgHook<? super HookContext> hook) {
            b.named(name, hook);
            return this;
        }

        @Override
        public Builder namedPost(String name, HgPostHook<? super HookContext> hook) {
            b.namedPost(name, hook);
            return this;
        }

        @Override
        public Builder onPreTransaction(HgHook<TransactionContext> hook) {
            b.pre(HookPoint.PRE_TRANSACTION, hook);
            return this;
        }

        @Override
        public Builder onPreChangegroup(HgHook<ChangegroupContext> hook) {
            b.pre(HookPoint.PRE_CHANGEGROUP, hook);
            return this;
        }

        @Override
        public Builder onPrePushkey(HgHook<PushkeyContext> hook) {
            b.pre(HookPoint.PRE_PUSHKEY, hook);
            return this;
        }

        @Override
        public Builder onPostPushkey(HgPostHook<PushkeyContext> hook) {
            b.post(HookPoint.POST_PUSHKEY, hook);
            return this;
        }

        @Override
        public Builder onPostChangegroup(HgPostHook<ChangegroupContext> hook) {
            b.post(HookPoint.POST_CHANGEGROUP, hook);
            return this;
        }

        @Override
        public Builder onPreCommitChangeset(HgHook<CommitContext> hook) {
            b.pre(HookPoint.PRE_COMMIT_CHANGESET, hook);
            return this;
        }

        @Override
        public HgHooks build() {
            return new HgHooksImpl(b.build());
        }
    }
}
