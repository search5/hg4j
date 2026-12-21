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

import io.github.search5.hg4j.BookmarkMove;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.commit.CommitRequests;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.sig.OpenPgpSigner;
import io.github.search5.hg4j.internal.sig.SignCommit;
import io.github.search5.hg4j.model.SignResult;
import io.github.search5.hg4j.spi.Signer;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Implementation of the signing command {@code hg.sign()}; it delegates to {@code internal.sig.SignCommit}. */
final class SignCommands {
    private SignCommands() {}

    static final class SignCmd extends WriteCommands.Parented<SignCommand> implements SignCommand {
        private @Nullable List<NodeId> targets;
        private @Nullable Signer signer;
        private @Nullable List<byte[]> signatures;
        private boolean local;

        SignCmd(HgImpl hg) {
            super(hg);
        }

        @Override
        SignCommand self() {
            return this;
        }

        @Override
        public SignCommand setTargets(List<NodeId> targets) {
            this.targets = List.copyOf(targets);
            if (signatures != null && signatures.size() != this.targets.size()) {
                throw new IllegalArgumentException("the number of signatures must equal the number of targets");
            }
            return this;
        }

        @Override
        public SignCommand setSigner(Signer signer) {
            if (signatures != null) {
                throw new IllegalArgumentException("a signer and prebuilt signatures cannot be combined");
            }
            this.signer = signer;
            return this;
        }

        @Override
        public SignCommand setSignatures(List<byte[]> signatures) {
            if (signer != null) {
                throw new IllegalArgumentException("a signer and prebuilt signatures cannot be combined");
            }
            if (targets != null && signatures.size() != targets.size()) {
                throw new IllegalArgumentException("the number of signatures must equal the number of targets");
            }
            List<byte[]> copy = new ArrayList<>();
            for (byte[] s : signatures) {
                copy.add(s.clone());
            }
            this.signatures = copy;
            return this;
        }

        @Override
        public SignCommand setLocal(boolean local) {
            this.local = local;
            return this;
        }

        @Override
        public SignResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgCancelledException {
            if (targets == null) {
                throw new IllegalArgumentException("targets are required");
            }
            if (signer == null && signatures == null) {
                throw new IllegalArgumentException("a signer or signatures are required");
            }
            if (!local && user == null) {
                throw new IllegalArgumentException("a user is required");
            }
            if (!local && parent == null && bookmark == null) {
                throw new IllegalArgumentException("a parent or a bookmark is required");
            }
            if (hg.repo().closed()) {
                throw new IllegalStateException("the repository handle is closed");
            }
            try {
                List<byte[]> nodes = new ArrayList<>();
                for (NodeId t : targets) {
                    nodes.add(t.toBytes());
                }
                precheck(nodes);
                List<byte[]> sigs = signatures != null ? signatures : sign(nodes);
                if (local) {
                    SignCommit.local(hg.repo(), WriteCommands.lockWait(hg), hg.scope().includesSecret(), nodes, sigs);
                    hg.repo().markWritten(io.github.search5.hg4j.OperationKind.SIGN);
                    return new SignResult(null, false, sigs.size(), List.of());
                }
                CommitRequests.Common common = new CommitRequests.Common();
                fill(common);
                CommitRequests.Outcome r = SignCommit.commit(hg.repo(), new SignCommit.Request(common, nodes, sigs, message));
                return new SignResult(NodeId.fromHex(r.nodeHex()), r.alreadyExisted(), sigs.size(), WriteCommands.moves(r.bookmarkMoves()));
            } catch (IOException | UncheckedIOException e) {
                return WriteCommands.fail(e, guard);
            }
        }

        /** Rejects, by reading only, before the signing facility is called (a missing, hidden or empty target, or the null node); no lock is taken. */
        private void precheck(List<byte[]> nodes) throws IOException, HgRepositoryException {
            SignCommit.requireTargets(nodes);
            Query q = hg.query();
            for (byte[] n : nodes) {
                SignCommit.requireNotNull(n);
                q.resolveNode(n);
            }
        }

        /** Calls the signing facility once per target in the given order, without holding a lock; a failure is {@code SIGNATURE}. */
        private List<byte[]> sign(List<byte[]> nodes) throws IOException {
            List<byte[]> out = new ArrayList<>();
            for (byte[] n : nodes) {
                byte[] text = OpenPgpSigner.signingText(n);
                byte[] s;
                try {
                    s = signer.sign(text);
                } catch (Exception | LinkageError e) {
                    throw new io.github.search5.hg4j.internal.txn.TxnException(HgErrorKind.SIGNATURE, "error while signing", null, null);
                }
                if (s == null) {
                    throw new io.github.search5.hg4j.internal.txn.TxnException(HgErrorKind.SIGNATURE, "error while signing");
                }
                out.add(s);
            }
            return out;
        }
    }
}
