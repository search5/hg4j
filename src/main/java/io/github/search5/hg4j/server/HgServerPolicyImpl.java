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
package io.github.search5.hg4j.server;

import io.github.search5.hg4j.hooks.HgHooks;
import java.util.Objects;

/** Immutable implementation of {@link HgServerPolicy}. */
final class HgServerPolicyImpl extends HgServerPolicy {
    static final HgServerPolicy DEFAULTS = new BuilderImpl().build();

    private final HgHooks hooks;
    private final boolean readOnly;
    private final boolean evolutionExchange;
    private final ObsMarkerPolicy obsMarkerPolicy;
    private final boolean topicSupport;
    private final boolean rejectPublishCreatingHeads;
    private final PublishPolicy publishPolicy;

    private HgServerPolicyImpl(HgHooks hooks, boolean readOnly, boolean evolutionExchange, ObsMarkerPolicy obsMarkerPolicy,
            boolean topicSupport, boolean rejectPublishCreatingHeads, PublishPolicy publishPolicy) {
        this.topicSupport = topicSupport;
        this.rejectPublishCreatingHeads = rejectPublishCreatingHeads;
        this.publishPolicy = publishPolicy;
        this.hooks = hooks;
        this.readOnly = readOnly;
        this.evolutionExchange = evolutionExchange;
        this.obsMarkerPolicy = obsMarkerPolicy;
    }

    @Override
    public boolean evolutionExchange() {
        return evolutionExchange;
    }

    @Override
    public ObsMarkerPolicy obsMarkerPolicy() {
        return obsMarkerPolicy;
    }

    @Override
    public boolean topicSupport() {
        return topicSupport;
    }

    @Override
    public boolean rejectPublishCreatingHeads() {
        return rejectPublishCreatingHeads;
    }

    @Override
    public PublishPolicy publishPolicy() {
        return publishPolicy;
    }

    @Override
    public HgHooks hooks() {
        return hooks;
    }

    @Override
    public boolean readOnly() {
        return readOnly;
    }

    static final class BuilderImpl implements Builder {
        private HgHooks hooks = HgHooks.builder().build();
        private boolean readOnly;
        private boolean evolutionExchange;
        private ObsMarkerPolicy obsMarkerPolicy = ObsMarkerPolicy.allowAll();
        private boolean topicSupport;
        private boolean rejectPublishCreatingHeads;
        private PublishPolicy publishPolicy = PublishPolicy.allowAll();

        @Override
        public Builder topicSupport(boolean enabled) {
            this.topicSupport = enabled;
            return this;
        }

        @Override
        public Builder rejectPublishCreatingHeads(boolean enabled) {
            this.rejectPublishCreatingHeads = enabled;
            return this;
        }

        @Override
        public Builder publishPolicy(PublishPolicy policy) {
            this.publishPolicy = Objects.requireNonNull(policy);
            return this;
        }

        @Override
        public Builder evolutionExchange(boolean enabled) {
            this.evolutionExchange = enabled;
            return this;
        }

        @Override
        public Builder obsMarkerPolicy(ObsMarkerPolicy policy) {
            this.obsMarkerPolicy = Objects.requireNonNull(policy);
            return this;
        }

        @Override
        public Builder hooks(HgHooks hooks) {
            this.hooks = Objects.requireNonNull(hooks);
            return this;
        }

        @Override
        public Builder readOnly(boolean readOnly) {
            this.readOnly = readOnly;
            return this;
        }

        @Override
        public HgServerPolicy build() {
            return new HgServerPolicyImpl(hooks, readOnly, evolutionExchange, obsMarkerPolicy, topicSupport,
                    rejectPublishCreatingHeads, publishPolicy);
        }
    }
}
