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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.ssh.SshSession;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Implementation of {@link HgSshServer}; session handling is done by {@link SshSession}. It does not change after the configuration is finished. */
final class HgSshServerImpl extends HgSshServer {
    private final SshSession session;

    private HgSshServerImpl(SshSession session) {
        this.session = session;
    }

    @Override
    public void handle(InputStream in, OutputStream out, @Nullable OutputStream err, boolean readOnly) throws IOException {
        session.run(in, out, err, readOnly);
    }

    static final class BuilderImpl implements Builder {
        private final Hg repository;
        private final HgServerPolicy policy;
        private String remoteAddress = "";
        private LfsServing lfs = LfsServing.FOLLOW_CONFIG;

        BuilderImpl(Hg repository, HgServerPolicy policy) {
            this.repository = Objects.requireNonNull(repository);
            this.policy = Objects.requireNonNull(policy);
            ServedRoot.of(repository);
        }

        @Override
        public Builder remoteAddress(String address) {
            this.remoteAddress = Objects.requireNonNull(address);
            return this;
        }

        @Override
        public Builder lfsServing(LfsServing serving) {
            this.lfs = Objects.requireNonNull(serving);
            return this;
        }

        @Override
        public HgSshServer build() {
            Path root = ServedRoot.of(repository);
            return new HgSshServerImpl(new SshSession(root, repository.environment(), policy.hooks(), policy.readOnly(), remoteAddress, lfs)
                    .displayName(ServedRoot.displayName(repository)).serverPolicy(policy));
        }
    }
}
