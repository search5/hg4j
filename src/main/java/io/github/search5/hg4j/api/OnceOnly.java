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

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Enforces that a command object is used once (the contract of {@code HgCommand}).
 *
 * <p>A consuming method (such as {@code call}, {@code copyTo} or {@code iterator}) may run only once. A second consuming call,
 * or any setter (a method whose name starts with {@code set}, {@code add} or {@code unset}) on a command that has run or is
 * running, throws {@link IllegalStateException}.
 *
 * @implNote A run that ends with a programming error ({@link IllegalArgumentException}, for example a missing required argument)
 * did not touch the repository, so it does not count as a use and the command may be filled in and run again. Command objects
 * are confined to the creating thread, so the state is not synchronized. For the read, exchange and write command interfaces
 * listed below, an {@code OutOfMemoryError} is converted into a resource error ({@code RESOURCE}) of the exception type the method
 * declares; transactions are rolled back before an {@code Error} is rethrown, so the repository stays unchanged.
 */
final class OnceOnly implements InvocationHandler {
    private final Object target;
    private Object proxy;
    private boolean used;

    /** Read commands: when the heap is really exhausted they end with a resource error ({@code RESOURCE}) instead of an {@code OutOfMemoryError}. */
    private static final Set<Class<?>> READS = Set.of(io.github.search5.hg4j.api.CatCommand.class, ArchiveCommand.class, LogCommand.class,
            ManifestCommand.class, TreeCommand.class, StatusCommand.class, TagsCommand.class, BranchesCommand.class, BookmarkListCommand.class,
            ChangesetsCommand.class, RangeCommand.class, AncestryCommand.class, CopySourceCommand.class, ResolveCommand.class, TipCommand.class,
            SignaturesCommand.class, SigLinesAtCommand.class, LfsFilesCommand.class, AnnotateCommand.class);

    /** Receiving and exchange commands: the same rule. The transaction is rolled back even on an {@code Error}, so the repository is unchanged. */
    private static final Set<Class<?>> EXCHANGES = Set.of(UnbundleCommand.class, PullCommand.class, BundleCommand.class,
            ForkCommand.class, FetchObjectsCommand.class, CloneBundlesCommand.class);

    /** Repository write commands: heap exhaustion before the change is applied ends with the same resource error after the transaction rolled back; exhaustion after it is absorbed by the transaction. */
    private static final Set<Class<?>> WRITES = Set.of(CommitCommand.class, TagCommand.class, BookmarkCommand.class,
            PhaseCommand.class, SignCommand.class);

    private final boolean guardsHeap;

    private OnceOnly(Object target, boolean guardsHeap) {
        this.target = target;
        this.guardsHeap = guardsHeap;
    }

    /** Wraps {@code impl} in a proxy that has all public interfaces it implements; a setter that returns the implementation itself returns the proxy instead. */
    @SuppressWarnings("unchecked")
    static <T> T wrap(Class<T> type, T impl) {
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        interfaces.add(type);
        collect(impl.getClass(), interfaces);
        OnceOnly h = new OnceOnly(impl, READS.contains(type) || EXCHANGES.contains(type) || WRITES.contains(type));
        Object p = Proxy.newProxyInstance(type.getClassLoader(), interfaces.toArray(new Class<?>[0]), h);
        h.proxy = p;
        return (T) p;
    }

    private static void collect(Class<?> c, Set<Class<?>> out) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Class<?> i : k.getInterfaces()) {
                if (out.add(i)) {
                    collect(i, out);
                }
            }
        }
    }

    private static boolean builder(Method m) {
        String n = m.getName();
        return n.startsWith("set") || n.startsWith("add") || n.startsWith("unset");
    }

    @Override
    public Object invoke(Object p, Method m, Object[] args) throws Throwable {
        if (m.getDeclaringClass() == Object.class) {
            return switch (m.getName()) {
                case "equals" -> p == args[0];
                case "hashCode" -> System.identityHashCode(p);
                default -> target.toString();
            };
        }
        if (m.getName().equals("setTimeout") && args != null && args[0] instanceof java.time.Duration d
                && (d.isZero() || d.isNegative())) {
            throw new IllegalArgumentException("the timeout must be positive");
        }
        boolean consume = !builder(m);
        if (used) {
            throw new IllegalStateException(consume ? "the command was already executed (a command runs once)"
                    : "the command was already executed (its setters can no longer be used)");
        }
        if (consume) {
            used = true;
        }
        try {
            Object r = m.invoke(target, args);
            return r == target ? proxy : r;
        } catch (InvocationTargetException e) {
            if (consume && e.getCause() instanceof IllegalArgumentException) {
                used = false; // a programming error before the repository was touched: the command can be filled in and used again
            }
            if (guardsHeap && e.getCause() instanceof OutOfMemoryError oom) {
                throw heap(m, oom);
            }
            throw e.getCause();
        }
    }

    /** Builds the resource error that fits the declared exceptions: a limit exception if declared, else a repository exception (kind {@code RESOURCE}), else the original error. */
    private static Throwable heap(Method m, OutOfMemoryError oom) {
        for (Class<?> t : m.getExceptionTypes()) {
            if (t == io.github.search5.hg4j.errors.HgLimitException.class) {
                return new io.github.search5.hg4j.errors.HgLimitException("not enough memory to finish the request",
                        io.github.search5.hg4j.errors.HgErrorKind.RESOURCE);
            }
        }
        for (Class<?> t : m.getExceptionTypes()) {
            if (t == io.github.search5.hg4j.errors.HgRepositoryException.class) {
                return new io.github.search5.hg4j.errors.HgRepositoryException("not enough memory to finish the request",
                        io.github.search5.hg4j.errors.HgErrorKind.RESOURCE);
            }
        }
        return oom;
    }
}
