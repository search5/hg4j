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

import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.admin.Verifier;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Recovery;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.internal.txn.Rollback;
import io.github.search5.hg4j.model.BreakLockResult;
import io.github.search5.hg4j.model.ClearRollbackMarkerResult;
import io.github.search5.hg4j.model.LockState;
import io.github.search5.hg4j.model.RecoverResult;
import io.github.search5.hg4j.model.RepositoryHealth;
import io.github.search5.hg4j.model.RollbackMarker;
import io.github.search5.hg4j.model.RollbackResult;
import io.github.search5.hg4j.model.LargefilesVerification;
import io.github.search5.hg4j.model.VerifyReport;
import io.github.search5.hg4j.verify.Severity;
import io.github.search5.hg4j.verify.VerifyProblem;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Implementations of the repository administration commands (health, recover, rollback, breakLock, clearRollbackMarker,
 * verify).
 *
 * @implNote The underlying rules live in {@code internal.txn} and {@code internal.admin}.
 */
final class AdminCommands {
    private AdminCommands() {}

    /** The only check that leaves a rollback marker. */
    private static final String DETECTED_BY = "stale lock and undo length check";

    private static long lockWait(HgImpl hg) {
        return WriteCommands.lockWait(hg);
    }

    private static Path wlock(RepoLayout l) {
        return l.hgDir().resolve("wlock");
    }

    private static Path storeLock(RepoLayout l) {
        return l.storeDir().resolve("lock");
    }

    private static Path marker(RepoLayout l) {
        return l.storeDir().resolve("rollback-incomplete");
    }

    private static @Nullable LockState lockOf(Path file, LockState.Kind kind) {
        Optional<String> owner = RepoLock.ownerOf(file);
        if (owner.isEmpty()) {
            return null;
        }
        return LockStates.of(kind, owner.get());
    }

    private static HgRepositoryException repo(Throwable e) {
        HgException h = WriteCommands.map(e);
        if (h instanceof HgRejectedException x && x.kind() == HgErrorKind.HOOK) {
            // A hook rejection (preTransaction gate, lock hook): the command declares only repository exceptions, so kind HOOK is carried on one
            return new HgRepositoryException(String.valueOf(x.getMessage()), HgErrorKind.HOOK, e);
        }
        if (h instanceof HgRepositoryException r) {
            return r;
        }
        if (h instanceof io.github.search5.hg4j.errors.HgLimitException) {
            return new HgRepositoryException(String.valueOf(h.getMessage()), h.kind(), e); // keep the limit kind (RESOURCE)
        }
        return new HgRepositoryException("repository operation failed", HgErrorKind.IO, e);
    }

    static final class Health implements HealthCommand {
        private final HgImpl hg;

        Health(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public RepositoryHealth call() throws HgRepositoryException {
            RepoLayout l = hg.repo().layout();
            List<LockState> locks = new ArrayList<>();
            LockState w = lockOf(wlock(l), LockState.Kind.WORKING_COPY);
            LockState s = lockOf(storeLock(l), LockState.Kind.STORE);
            if (w != null) {
                locks.add(w);
            }
            if (s != null) {
                locks.add(s);
            }
            boolean interrupted = Files.exists(l.storeDir().resolve("journal"));
            String name = null;
            if (interrupted) {
                try {
                    String[] desc = new String(Files.readAllBytes(l.hgDir().resolve("journal.desc")), StandardCharsets.UTF_8).split("\n");
                    name = desc.length > 1 ? desc[1] : null;
                } catch (IOException e) {
                    name = null;
                }
            }
            RollbackMarker m = null;
            try {
                if (Files.exists(marker(l))) {
                    m = new RollbackMarker(Files.getLastModifiedTime(marker(l)).toInstant(), DETECTED_BY);
                }
            } catch (IOException e) {
                throw repo(e);
            }
            return new RepositoryHealth(locks, interrupted, name, m);
        }
    }

    static final class Recover implements RecoverCommand {
        private final HgImpl hg;

        Recover(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public RecoverResult call() throws HgRepositoryException {
            RepoLayout l = hg.repo().layout();
            try {
                boolean hadMarker = Rollback.hasIncompleteMarker(l);
                String[] preserved = new String[1];
                boolean[] bookmarksKept = new boolean[1];
                Recovery.Outcome o = Recovery.recover(l, lockWait(hg), io.github.search5.hg4j.internal.write.WriteSupport.hooks(hg.repo(), null)
                        .forOperation(io.github.search5.hg4j.OperationKind.RECOVER), name -> preserved[0] = name, () -> bookmarksKept[0] = true);
                boolean markerCleared = hadMarker && !Rollback.hasIncompleteMarker(l);
                if (o == Recovery.Outcome.ROLLED || markerCleared) {
                    hg.repo().markWritten(io.github.search5.hg4j.OperationKind.RECOVER);
                    io.github.search5.hg4j.internal.query.BranchCache.refreshLocked(hg.repo(), lockWait(hg));
                }
                return new RecoverResult(o == Recovery.Outcome.ROLLED, markerCleared, o == Recovery.Outcome.MARKER_KEPT, preserved[0],
                        bookmarksKept[0]);
            } catch (IOException | RuntimeException e) {
                throw repo(e);
            }
        }
    }

    static final class RollbackCmd implements RollbackCommand {
        private final HgImpl hg;
        private boolean dryRun;

        RollbackCmd(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public RollbackCommand setDryRun(boolean dryRun) {
            this.dryRun = dryRun;
            return this;
        }

        @Override
        public RollbackResult call() throws HgRepositoryException, HgRejectedException {
            RepoLayout l = hg.repo().layout();
            try {
                // If rollback is disabled by settings, reject before the lock and lock hooks (a dry run too)
                if (!new io.github.search5.hg4j.internal.config.ServerSettings(hg.repo().config().toConfigSet()).uiRollback()) {
                    throw new HgRejectedException("rollback is disabled because it is unsafe", HgErrorKind.USAGE);
                }
                Revlog cl = Revlog.open(l.storeDir().resolve("00changelog.i"), l.storeDir().resolve("00changelog.d"));
                int before = cl.count();
                Rollback.Result r = Rollback.rollback(l, lockWait(hg), dryRun, io.github.search5.hg4j.internal.write.WriteSupport.hooks(hg.repo(), null)
                        .forOperation(dryRun ? null : io.github.search5.hg4j.OperationKind.ROLLBACK));
                if (!r.applied()) {
                    throw new HgRejectedException("no rollback information available", HgErrorKind.NOCHANGE);
                }
                if (!dryRun) {
                    hg.repo().markWritten(io.github.search5.hg4j.OperationKind.ROLLBACK);
                    io.github.search5.hg4j.internal.query.BranchCache.refreshLocked(hg.repo(), lockWait(hg));
                }
                int tip = r.tipAfter();
                NodeId node = NodeId.zero();
                if (dryRun) {
                    if (tip >= 0 && tip < cl.count()) {
                        node = NodeId.fromBytes(cl.node(tip));
                    }
                } else {
                    Revlog after = Revlog.open(l.storeDir().resolve("00changelog.i"), l.storeDir().resolve("00changelog.d"));
                    if (after.count() > 0) {
                        node = NodeId.fromBytes(after.node(after.count() - 1));
                    }
                    tip = after.count() - 1;
                }
                return new RollbackResult(!dryRun, r.transactionName(), Math.max(0, before - (tip + 1)), node, r.bookmarksNotRolledBack(), r.bookmarksPreservedAs());
            } catch (IOException | RuntimeException e) {
                HgException h = WriteCommands.map(e);
                if (h instanceof HgRejectedException x) {
                    throw x;
                }
                throw repo(e);
            }
        }
    }

    static final class BreakLock implements BreakLockCommand {
        private final HgImpl hg;
        private @Nullable LockState expected;

        BreakLock(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public BreakLockCommand setExpected(LockState expected) {
            this.expected = expected;
            return this;
        }

        @Override
        public BreakLockResult call() throws HgRejectedException, HgRepositoryException {
            if (expected == null) {
                throw new HgRejectedException("the lock to break must be given", HgErrorKind.USAGE);
            }
            RepoLayout l = hg.repo().layout();
            Path file = expected.kind() == LockState.Kind.STORE ? storeLock(l) : wlock(l);
            LockState now = lockOf(file, expected.kind());
            if (now == null || !now.ownerHost().equals(expected.ownerHost()) || !java.util.Objects.equals(now.ownerPid(), expected.ownerPid())) {
                throw new HgRejectedException("the lock is not the one that was seen", HgErrorKind.CONCURRENT);
            }
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw repo(e);
            }
            return new BreakLockResult(now);
        }
    }

    static final class ClearMarker implements ClearRollbackMarkerCommand {
        private final HgImpl hg;
        private @Nullable RollbackMarker expected;

        ClearMarker(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public ClearRollbackMarkerCommand setExpected(RollbackMarker expected) {
            this.expected = expected;
            return this;
        }

        @Override
        public ClearRollbackMarkerResult call() throws HgRejectedException, HgRepositoryException {
            if (expected == null) {
                throw new HgRejectedException("the marker to clear must be given", HgErrorKind.USAGE);
            }
            Path m = marker(hg.repo().layout());
            try {
                if (!Files.exists(m)) {
                    throw new HgRejectedException("there is no rollback marker", HgErrorKind.CONCURRENT);
                }
                RollbackMarker now = new RollbackMarker(Files.getLastModifiedTime(m).toInstant(), DETECTED_BY);
                if (!now.createdAt().equals(expected.createdAt())) {
                    throw new HgRejectedException("the marker is not the one that was seen", HgErrorKind.CONCURRENT);
                }
                Files.delete(m);
                return new ClearRollbackMarkerResult(now);
            } catch (IOException e) {
                throw repo(e);
            }
        }
    }

    static final class Verify implements VerifyCommand {
        private final HgImpl hg;
        private boolean large;
        private boolean lfa;
        private boolean lfc;
        private int maxKept = 1000;
        private boolean lockless;
        private @Nullable Duration timeout;
        private @Nullable HgProgressMonitor monitor;

        Verify(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public VerifyCommand setCheckLargefiles(boolean checkLargefiles) {
            this.large = checkLargefiles;
            this.lfa = checkLargefiles;
            this.lfc = checkLargefiles;
            return this;
        }

        @Override
        public VerifyCommand setCheckAllLargefileRevisions(boolean allRevisions) {
            this.lfa = allRevisions;
            return this;
        }

        @Override
        public VerifyCommand setCheckLargefileContents(boolean contents) {
            this.lfc = contents;
            return this;
        }

        @Override
        public VerifyCommand setMaxKeptProblems(int maxKeptProblems) {
            this.maxKept = Math.max(1, maxKeptProblems);
            return this;
        }

        @Override
        public VerifyCommand setLockless(boolean lockless) {
            this.lockless = lockless;
            return this;
        }

        @Override
        public VerifyCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public VerifyCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public VerifyReport call() throws HgRepositoryException, HgCancelledException {
            Verifier.Options o = new Verifier.Options();
            o.checkLargefiles = large || lfa || lfc;
            o.largefilesAllRevisions = lfa;
            o.largefilesContents = lfc;
            o.lockless = lockless;
            o.maxKept = maxKept;
            o.lockWaitMillis = lockWait(hg);
            RunGuard guard = new RunGuard(timeout, monitor);
            o.cancelled = guard.supplier();
            String[] current = {null};
            long[] last = {0};
            o.progress = (stage, done) -> { // done is cumulative within a stage: on a stage change close the task and open a new one, and report only the new amount
                if (!stage.equals(current[0])) {
                    current[0] = stage;
                    last[0] = 0;
                    guard.task(stage, 0);
                }
                guard.update(done - last[0]);
                last[0] = done;
            };
            try {
                guard.check();
                Verifier.Report r = Verifier.run(hg.repo(), o);
                List<VerifyProblem> ps = new ArrayList<>();
                for (Verifier.Problem p : r.kept()) {
                    ps.add(new VerifyProblem(p.warning() ? Severity.WARNING : Severity.ERROR, p.target(), p.rev() < 0 ? null : p.rev(), p.text()));
                }
                return new VerifyReport(r.errors() == 0, r.errors(), r.warnings(), r.changesets(), r.fileRevisions(), r.files(), ps,
                        r.truncated(), r.firstDamaged() < 0 ? null : r.firstDamaged(), r.abandoned(), r.lockless(),
                        r.largefiles() == null ? null : new LargefilesVerification(r.largefiles().changesets(), r.largefiles().revisions(),
                                r.largefiles().files(), lfa, lfc));
            } catch (IOException | RuntimeException e) {
                HgException h = guard.adapt(WriteCommands.map(e));
                if (h instanceof HgCancelledException x) {
                    throw x;
                }
                throw repo(e);
            } finally {
                guard.finish();
            }
        }
    }
}
