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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.query.ObsLookup;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.StopCheck;
import io.github.search5.hg4j.model.ObsNode;
import io.github.search5.hg4j.model.PredecessorsResult;
import io.github.search5.hg4j.model.SuccessorFate;
import io.github.search5.hg4j.model.SuccessorsResult;
import io.github.search5.hg4j.server.ObsMarker;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Implementations of {@link SuccessorsCommand} and {@link PredecessorsCommand}. */
final class ObsCommands {
    private ObsCommands() {}

    private abstract static class Base {
        final HgImpl hg;
        @Nullable RevisionSelector selector;
        int limit = -1;
        java.time.@Nullable Duration timeout;

        Base(HgImpl hg) {
            this.hg = hg;
        }

        void target(RevisionSelector s) {
            if (s == null) {
                throw new IllegalArgumentException("the revision must not be null");
            }
            this.selector = s;
        }

        void limitValue(int l) {
            if (l <= 0) {
                throw new IllegalArgumentException("the limit must be positive");
            }
            this.limit = l;
        }

        void timeoutValue(java.time.Duration t) {
            if (t.isZero() || t.isNegative()) {
                throw new IllegalArgumentException("the timeout must be positive");
            }
            this.timeout = t;
        }

        int effectiveLimit() {
            return limit > 0 ? limit : hg.environment().limits().maxSuccessorResults();
        }

        void require() {
            if (selector == null) {
                throw new IllegalArgumentException("a revision is required");
            }
        }
    }

    private static HgLookupException lookupOrThrow(Throwable e) throws HgLimitException, HgRepositoryException {
        HgException h = ApiSupport.map(e);
        if (h instanceof HgLookupException l) {
            return l;
        }
        if (h instanceof HgLimitException l) {
            throw l;
        }
        if (h instanceof HgRepositoryException r) {
            throw r;
        }
        throw new HgRepositoryException(h.getMessage(), h.kind(), h);
    }

    private static ObsNode node(ObsLookup.Item i) {
        return new ObsNode(NodeId.fromBytes(i.node()), i.phase() == 0 ? Phase.PUBLIC : i.phase() == 1 ? Phase.DRAFT : Phase.SECRET,
                i.hidden());
    }

    private static List<ObsNode> nodes(List<ObsLookup.Item> in) {
        List<ObsNode> out = new ArrayList<>(in.size());
        for (ObsLookup.Item i : in) {
            out.add(node(i));
        }
        return List.copyOf(out);
    }

    private static ObsMarker marker(io.github.search5.hg4j.internal.query.ObsMarker m) {
        List<NodeId> succ = new ArrayList<>(m.successors().size());
        for (byte[] s : m.successors()) {
            succ.add(NodeId.fromBytes(s));
        }
        List<NodeId> parents = null;
        if (m.parents() != null) {
            parents = new ArrayList<>(m.parents().size());
            for (byte[] p : m.parents()) {
                parents.add(NodeId.fromBytes(p));
            }
            parents = List.copyOf(parents);
        }
        List<Map.Entry<String, String>> meta = new ArrayList<>(m.metadata().size());
        for (byte[][] kv : m.metadata()) {
            meta.add(Map.entry(new String(kv[0], StandardCharsets.ISO_8859_1), new String(kv[1], StandardCharsets.ISO_8859_1)));
        }
        return new ObsMarker(NodeId.fromBytes(m.precursor()), List.copyOf(succ), m.flags(), m.time(), m.tzSeconds(), parents,
                List.copyOf(meta));
    }

    private static List<ObsMarker> markers(List<io.github.search5.hg4j.internal.query.ObsMarker> in) {
        List<ObsMarker> out = new ArrayList<>(in.size());
        for (var m : in) {
            out.add(marker(m));
        }
        return List.copyOf(out);
    }

    static final class Successors extends Base implements SuccessorsCommand {
        Successors(HgImpl hg) {
            super(hg);
        }

        @Override
        public SuccessorsCommand setRevision(NodeId revision) {
            if (revision == null) {
                throw new IllegalArgumentException("the revision must not be null");
            }
            target(new RevisionSelector.Node(revision));
            return this;
        }

        @Override
        public SuccessorsCommand setRevision(RevisionSelector revision) {
            target(revision);
            return this;
        }

        @Override
        public SuccessorsCommand setLimit(int limit) {
            limitValue(limit);
            return this;
        }

        @Override
        public SuccessorsCommand setTimeout(java.time.Duration timeout) {
            timeoutValue(timeout);
            return this;
        }

        @Override
        public SuccessorsResult call() throws HgLookupException, HgLimitException, HgRepositoryException {
            require();
            try (var ignored = StopCheck.open(timeout)) {
                java.util.Objects.requireNonNull(ignored);
                Query q = hg.query();
                Query.Resolved r = ApiSupport.resolve(q, selector);
                ObsLookup.Successors s = ObsLookup.successors(q.state(), q.scope(), r.node(), effectiveLimit(),
                        hg.environment().limits().maxSuccessorVisits());
                List<List<ObsNode>> sets = new ArrayList<>();
                for (List<ObsLookup.Item> one : s.finalSets()) {
                    sets.add(nodes(one));
                }
                return new SuccessorsResult(NodeId.fromBytes(r.node()), SuccessorFate.valueOf(s.fate().name()), markers(s.markers()),
                        List.copyOf(s.partial()), nodes(s.immediate()), List.copyOf(sets), s.overflow(), nodes(s.all()));
            } catch (java.io.IOException | RuntimeException e) {
                throw lookupOrThrow(e);
            }
        }
    }

    static final class Predecessors extends Base implements PredecessorsCommand {
        Predecessors(HgImpl hg) {
            super(hg);
        }

        @Override
        public PredecessorsCommand setRevision(NodeId revision) {
            if (revision == null) {
                throw new IllegalArgumentException("the revision must not be null");
            }
            target(new RevisionSelector.Node(revision));
            return this;
        }

        @Override
        public PredecessorsCommand setRevision(RevisionSelector revision) {
            target(revision);
            return this;
        }

        @Override
        public PredecessorsCommand setLimit(int limit) {
            limitValue(limit);
            return this;
        }

        @Override
        public PredecessorsCommand setTimeout(java.time.Duration timeout) {
            timeoutValue(timeout);
            return this;
        }

        @Override
        public PredecessorsResult call() throws HgLookupException, HgLimitException, HgRepositoryException {
            require();
            try (var ignored = StopCheck.open(timeout)) {
                java.util.Objects.requireNonNull(ignored);
                Query q = hg.query();
                Query.Resolved r = ApiSupport.resolve(q, selector);
                ObsLookup.Predecessors p = ObsLookup.predecessors(q.state(), q.scope(), r.node(), effectiveLimit(),
                        hg.environment().limits().maxSuccessorVisits());
                return new PredecessorsResult(NodeId.fromBytes(r.node()), markers(p.markers()), nodes(p.immediate()), nodes(p.all()));
            } catch (java.io.IOException | RuntimeException e) {
                throw lookupOrThrow(e);
            }
        }
    }
}
