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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.hooks.HgHook;
import io.github.search5.hg4j.hooks.HgHookAbortException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.hooks.HgPostHook;
import io.github.search5.hg4j.hooks.HookContext;
import io.github.search5.hg4j.hooks.HookPoint;
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.txn.TxnException;
import org.jspecify.annotations.Nullable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Runs the hooks of one type for an operation.
 *
 * <p>For one type, first the shell hooks run in configuration order. A rejectable type stops at the first failure; a post type
 * runs all of them even if some fail. If all succeeded, the Java hooks are called: the {@code java:name} entries of the
 * configuration in configuration order, then the unnamed hooks of the environment, then the unnamed hooks of the request.
 * Everything runs on the calling thread.
 *
 * @apiNote A {@code python:} value is never run: for a rejectable type the operation is cancelled at that point, for a post
 *     type only a warning is recorded. An unregistered {@code java:} name is treated the same way. A hook that is defined only
 *     in an untrusted configuration file is not run either (rejection for a pre type, a warning for a post type), as in
 *     Mercurial 7.2. A client that cannot receive the output does not stop the hooks. Shell hooks are cancelled with the
 *     request's cancellation and deadline, or by a thread interrupt; see {@link #withCancel}. Failures of post hooks never
 *     change the outcome of the operation; they only appear in {@link HookResult#warnings()} and in the log.
 * @implNote Warnings about python hooks, unregistered java hooks, untrusted hooks, and failing post Java hooks are written to
 *     the log and, if the runner knows its repository, also sent to the application as a {@code WARNING} event with the
 *     attributes {@code source=hooks}, {@code hook}, and {@code reason}. An exception thrown by a Java hook (including a
 *     {@link LinkageError}) rejects a pre operation but keeps its stack out of the text; only {@code HgHookAbortException}
 *     supplies a reason, which is sent to the client first as the line {@code error: <hook> hook failed: <reason>}.
 */
public final class HookRunner {
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.hooks");

    private final ConfigSet config;
    private final HookRuntime runtime;
    private final @Nullable HgHooks requestHooks;
    private final @Nullable OpenRepo repo;
    private final ShellHooks.Cancel cancel;

    /**
     * Creates a runner without a repository.
     *
     * @param config effective configuration
     * @param runtime environment in which shell hooks run
     * @param requestHooks Java hooks registered for the request, or {@code null}
     */
    public HookRunner(ConfigSet config, HookRuntime runtime, @Nullable HgHooks requestHooks) {
        this(config, runtime, requestHooks, null);
    }

    /**
     * Creates a runner.
     *
     * @param config effective configuration
     * @param runtime environment in which shell hooks run
     * @param requestHooks Java hooks registered for the request, or {@code null}
     * @param repo repository that {@code repository()} of a hook context reads; without it, such a context cannot show a repository
     */
    public HookRunner(ConfigSet config, HookRuntime runtime, @Nullable HgHooks requestHooks, @Nullable OpenRepo repo) {
        this.config = config;
        this.runtime = runtime;
        this.requestHooks = requestHooks;
        this.repo = repo;
        this.cancel = new ShellHooks.Cancel(null);
    }

    private HookRunner(HookRunner from, @Nullable BooleanSupplier cancelled) {
        this.config = from.config;
        this.runtime = from.runtime;
        this.requestHooks = from.requestHooks;
        this.repo = from.repo;
        this.cancel = new ShellHooks.Cancel(cancelled);
    }

    /**
     * Returns a runner that watches this cancellation (deadline included) while shell hooks run.
     *
     * <p>A rejectable hook is ended at once and the operation fails with {@code CANCELLED}. Other hooks (post-processing, post,
     * query hooks) are given until 5 seconds have passed since the cancellation was first seen (and at least 1 second of their own
     * run time) before they are ended, and only a warning results. With {@code null} only thread interrupts are watched.
     *
     * @param cancelled returns true when the operation was cancelled or its deadline has passed; may be {@code null}
     * @return a runner with the cancellation, or this runner if {@code cancelled} is {@code null}
     */
    public HookRunner withCancel(@Nullable BooleanSupplier cancelled) {
        return cancelled == null ? this : new HookRunner(this, cancelled);
    }

    /**
     * Returns the repository this runner belongs to; used to find where lock wait notices report events.
     *
     * @return the repository, or {@code null}
     */
    public @Nullable OpenRepo repository() {
        return repo;
    }

    /**
     * Returns the repository view for hook contexts. With {@code pending} true it shows the state before the transaction
     * closes, otherwise the state as committed. The caller calls {@code close()} after all hooks were called. For a runner
     * without a repository, {@code hg()} throws {@link IllegalStateException}.
     *
     * @param pending true for the state before the transaction closes
     * @return the view, to be closed by the caller
     */
    public RepositoryViews.View view(boolean pending) {
        OpenRepo r = repo;
        return r == null ? RepositoryViews.none() : RepositoryViews.view(r, pending);
    }

    /**
     * Runs all hooks of one type.
     *
     * @param type hook type
     * @param env {@code HG_*} variables for the hook; shell hooks and the default Java context add {@code HG_HOOKTYPE} and {@code HG_HOOKNAME}
     * @param javaContext context handed to Java hooks; if {@code null}, a default context without typed data is used
     * @param out where the combined standard output and standard error of the hooks go (the client); the hooks run to the end even if it cannot be written
     * @return the outcome, including rejection and warnings
     * @throws IOException if a hook cannot be run
     * @throws TxnException with kind {@code CANCELLED} if a rejectable shell hook ended because of cancellation
     */
    public HookResult run(String type, Map<String, String> env, @Nullable HookContext javaContext, OutputStream out)
            throws IOException {
        return run(type, env, javaContext, out, true);
    }

    /**
     * Same as above, but if {@code runJava} is false only shell hooks run (post shell hooks of a pushkey that was not applied).
     *
     * @param type hook type
     * @param env {@code HG_*} variables for the hook
     * @param javaContext context for Java hooks, or {@code null}
     * @param out receiver of the hook output
     * @param runJava false to skip Java hooks
     * @return the outcome, including rejection and warnings
     * @throws IOException if a hook cannot be run
     */
    public HookResult run(String type, Map<String, String> env, @Nullable HookContext javaContext, OutputStream out,
            boolean runJava) throws IOException {
        Outcome o = new Outcome(repo);
        if (!HookKinds.supported(type)) {
            return o.done();
        }
        boolean rejectable = HookKinds.rejectable(type);
        // a hook defined only in an untrusted file does not run: Mercurial 7.2 aborts for a pre hook and only warns for a post hook
        for (String name : config.untrustedHooks()) {
            if (HookDefinitions.typeOf(name).equals(type)) {
                String msg = "untrusted hook " + name + " not executed";
                if (rejectable) {
                    return o.reject(msg, null, null);
                }
                o.warnLogged("warning: " + msg, name, "untrusted-hook");
            }
        }
        List<HookDefinition> javaDefs = new ArrayList<>();
        for (HookDefinition d : HookDefinitions.forType(config, type)) {
            if (d.isPython()) {
                String msg = d.name() + " hook is invalid: python hooks are not supported";
                if (rejectable) {
                    return o.reject(msg, null, null);
                }
                o.warnLogged("warning: " + msg, d.name(), "python-hook");
            } else if (d.isJava()) {
                javaDefs.add(d);
            } else if (!runShell(d, env, out, rejectable, o)) {
                return o.done();
            }
        }
        if (!runJava) {
            return o.done();
        }
        RepositoryViews.View ownView = javaContext == null ? view(env.containsKey("HG_PENDING")) : null;
        try {
            HookResult jr = runJava(type, env, javaContext != null ? javaContext : defaultContext(HookKinds.javaPoint(type), type, env, ownView),
                    javaDefs, rejectable, o);
            if (jr.rejected() && jr.reason() != null) {
                // the reason of an HgHookAbortException goes first to the hook output as the line "error: <hook name> hook failed: <reason>"
                try {
                    out.write(("error: " + jr.message() + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException clientGone) {
                    // the client may have gone; the request goes on
                }
            }
            return jr;
        } finally {
            if (ownView != null) {
                ownView.close();
            }
        }
    }

    private HookResult runJava(String type, Map<String, String> env, HookContext ctx, List<HookDefinition> javaDefs, boolean rejectable,
            Outcome o) {
        for (HookDefinition d : javaDefs) {
            String name = d.value().substring("java:".length()).strip();
            if (!callNamed(d.name(), name, ctx, rejectable, o)) {
                return o.done();
            }
        }
        HookPoint point = HookKinds.javaPoint(type);
        if (point != null) {
            for (HgHooks source : sources()) {
                if (!callUnnamed(source, point, type, ctx, rejectable, o)) {
                    return o.done();
                }
            }
        }
        return o.done();
    }

    /**
     * Runs only the Java hooks of a hook point, without shell hooks ({@link HookPoint#PRE_TRANSACTION} and similar); only pre points are called.
     *
     * @param point the hook point
     * @param javaContext context handed to the hooks
     * @return the outcome
     */
    public HookResult runJavaPoint(HookPoint point, HookContext javaContext) {
        Outcome o = new Outcome(repo);
        String name = HookKinds.nameOf(point);
        for (HgHooks source : sources()) {
            if (!callUnnamed(source, point, name, javaContext, true, o)) {
                return o.done();
            }
        }
        return o.done();
    }

    /**
     * Runs only the post Java hooks of a hook point, without shell hooks (for example {@code postChangegroup} of a request whose secrets were lifted without a new changeset).
     *
     * @param point the hook point
     * @param javaContext context handed to the hooks
     * @return the outcome, with failures only as warnings
     */
    public HookResult runJavaPostPoint(HookPoint point, HookContext javaContext) {
        Outcome o = new Outcome(repo);
        String name = HookKinds.nameOf(point);
        for (HgHooks source : sources()) {
            callUnnamed(source, point, name, javaContext, false, o);
        }
        return o.done();
    }

    /** Hook sources in call order: the environment's unnamed hooks first, then the request's. */
    private List<HgHooks> sources() {
        List<HgHooks> l = new ArrayList<>(2);
        l.add(runtime.environmentHooks());
        if (requestHooks != null) {
            l.add(requestHooks);
        }
        return l;
    }

    /** Runs one shell hook; returns true if processing may continue. */
    private boolean runShell(HookDefinition d, Map<String, String> env, OutputStream out, boolean rejectable, Outcome o)
            throws TxnException {
        o.ran.add(d.name());
        String failure;
        try {
            int status = ShellHooks.run(d, env, runtime, out, cancel, rejectable);
            if (status == 0) {
                return true;
            }
            failure = d.name() + " hook exited with status " + status;
        } catch (ShellHooks.StartFailure e) {
            failure = d.name() + " hook could not be started";
            LOG.log(System.Logger.Level.WARNING, failure, e);
        } catch (ShellHooks.Stopped e) {
            if (rejectable) {
                throw new TxnException(HgErrorKind.CANCELLED, "cancelled while running the " + d.name() + " hook");
            }
            failure = d.name() + " hook was cancelled";
        }
        if (rejectable) {
            o.shell = true;
            o.reject(failure, null, null);
            return false;
        }
        String line = "warning: " + failure;
        o.warn(line);
        try {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException clientGone) {
            // the client may have gone; the remaining post hooks still run
        }
        return true;
    }

    private boolean callNamed(String hookName, String javaName, HookContext ctx, boolean rejectable, Outcome o) {
        if (rejectable) {
            HgHook<? super HookContext> h = findPre(javaName);
            if (h == null) {
                return o.rejectedFlag(hookName + " hook is invalid: no such java hook");
            }
            o.ran.add(hookName);
            return invokePre(h, hookName, ctx, o);
        }
        HgPostHook<? super HookContext> h = findPost(javaName);
        if (h == null) {
            o.warnLogged("warning: " + hookName + " hook is invalid: no such java hook", hookName, "unregistered-java-hook");
            return true;
        }
        o.ran.add(hookName);
        invokePost(h, hookName, ctx, o);
        return true;
    }

    private @Nullable HgHook<? super HookContext> findPre(String name) {
        HgHook<? super HookContext> h = requestHooks == null ? null : requestHooks.findNamed(name);
        return h != null ? h : runtime.environmentHooks().findNamed(name);
    }

    private @Nullable HgPostHook<? super HookContext> findPost(String name) {
        HgPostHook<? super HookContext> h = requestHooks == null ? null : requestHooks.findNamedPost(name);
        return h != null ? h : runtime.environmentHooks().findNamedPost(name);
    }

    private boolean callUnnamed(HgHooks source, HookPoint point, String name, HookContext ctx, boolean rejectable, Outcome o) {
        if (rejectable) {
            for (HgHook<? extends HookContext> h : source.unnamedFor(point)) {
                o.ran.add(name);
                if (!invokePre(h, name, ctx, o)) {
                    return false;
                }
            }
        } else {
            for (HgPostHook<? extends HookContext> h : source.unnamedPostFor(point)) {
                o.ran.add(name);
                invokePost(h, name, ctx, o);
            }
        }
        return true;
    }

    /** Calls a pre Java hook; returns true if it allows the operation. */
    @SuppressWarnings("unchecked")
    private static boolean invokePre(HgHook<? extends HookContext> hook, String name, HookContext ctx, Outcome o) {
        try {
            if (((HgHook<HookContext>) hook).run(ctx)) {
                return true;
            }
            o.reject(name + " hook failed", null, null);
        } catch (HgHookAbortException e) {
            o.reject(name + " hook failed: " + e.reason(), e.reason(), null);
        } catch (Exception | LinkageError e) {
            o.reject(name + " hook failed", null, e);
        }
        return false;
    }

    /** Calls a post Java hook; an exception only becomes a warning. */
    @SuppressWarnings("unchecked")
    private static void invokePost(HgPostHook<? extends HookContext> hook, String name, HookContext ctx, Outcome o) {
        try {
            ((HgPostHook<HookContext>) hook).run(ctx);
        } catch (Exception | LinkageError e) {
            o.warnLogged("warning: " + name + " hook failed", name, "post-hook-failed");
            LOG.log(System.Logger.Level.WARNING, name + " hook failed", e);
        }
    }

    /** Default context for hook points without a typed context. The repository is visible through {@code view} only until the hook ends. */
    private static HookContext defaultContext(@Nullable HookPoint point, String type, Map<String, String> env,
            RepositoryViews.View view) {
        Map<String, String> copy = HookKinds.contextEnv(env, type);
        return new HookContext() {
            @Override
            public @Nullable HookPoint point() {
                return point;
            }

            @Override
            public Hg repository() {
                return view.hg();
            }

            @Override
            public Map<String, String> env() {
                return copy;
            }
        };
    }

    /** Mutable holder that collects the result. */
    private static final class Outcome {
        boolean shell;
        private final @Nullable OpenRepo repo;
        final List<String> warnings = new ArrayList<>();
        final List<String> ran = new ArrayList<>();
        boolean rejected;
        @Nullable String message;
        @Nullable String reason;
        @Nullable Throwable cause;

        Outcome(@Nullable OpenRepo repo) {
            this.repo = repo;
        }

        HookResult reject(String msg, @Nullable String why, @Nullable Throwable c) {
            rejected = true;
            message = msg;
            reason = why;
            cause = c;
            return done();
        }

        /** Records a rejection and returns false (meaning: do not continue). */
        boolean rejectedFlag(String msg) {
            reject(msg, null, null);
            return false;
        }

        void warn(String line) {
            warnings.add(line);
        }

        /** Logs a hook warning and, if the runner knows its repository, reports it to the application as well; the exception text of a post hook is not included. */
        void warnLogged(String line, String hook, String reason) {
            warnings.add(line);
            LOG.log(System.Logger.Level.WARNING, line);
            if (repo != null) {
                repo.notifyEvent(io.github.search5.hg4j.spi.HgEvent.Kind.WARNING, null, line,
                        Map.of("source", "hooks", "hook", hook, "reason", reason));
            }
        }

        HookResult done() {
            return new HookResult(rejected, message, reason, cause, List.copyOf(warnings), List.copyOf(ran), shell);
        }
    }
}
