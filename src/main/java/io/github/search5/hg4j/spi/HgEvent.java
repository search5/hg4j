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
package io.github.search5.hg4j.spi;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.OperationKind;
import java.util.Map;

/**
 * One event notification. Immutable. Use it when the application wants structured notifications apart from logs.
 *
 * <p>Kinds:
 * <ul>
 *   <li>{@link Kind#WARNING}: a warning where processing continues. Configuration values are not put in the text or
 *       attributes, since a value may contain paths or secrets. Examples:
 *       <ul>
 *         <li>Seen when a repository is opened (once per open): a configuration key that was ignored unread
 *             (attributes {@code kind=ignored-config}, {@code key} is one of {@code ui.ssh},
 *             {@code clone-bundles.upload-command}, {@code clone-bundles.delete-command}, {@code server.view};
 *             {@code server.view} only when it is not {@code served}); an unknown character set setting
 *             ({@code kind=unknown-charset}, {@code key=ui.fallbackencoding}; processing continues with ISO-8859-1);
 *             an extension that could not be loaded ({@code kind=extension-failed}, {@code key=extensions.<name>};
 *             a name the server does not know, a Python extension or a file path value only warns and continues;
 *             when {@code extensions.<name>:required} is true, opening fails with {@code CONFIG} instead of
 *             warning).</li>
 *         <li>Hooks (attributes {@code source=hooks}, {@code hook} (the hook name in configuration), {@code reason}),
 *             all for hook types that cannot reject: {@code unregistered-java-hook} (an unregistered post
 *             {@code java:} hook), {@code post-hook-failed} (a post hook threw; the exception text is not included),
 *             {@code python-hook} (a {@code python:} hook, which is never run) and {@code untrusted-hook} (a hook defined
 *             only in an untrusted configuration file, which is not run). For a hook type that can reject, the same
 *             situations reject the request instead and emit no event. Emitted only where the repository is known.</li>
 *       </ul>
 *       Lock wait notices and acquisition ({@code ui.timeout.warn} seconds later, {@code got lock after N seconds};
 *       attributes {@code lock.kind} and the seconds waited only, never owner, host or pid; every command that
 *       takes a lock emits it: writes, fork, verify, stream bundle). Ignoring the whole {@code .hg/hgrc} of an
 *       untrusted owner (attributes {@code kind=untrusted-config} and {@code file}, the file name without a directory; not
 *       emitted if {@code ui.report_untrusted=false}). Skipped lines of the pull bundle manifest (attributes
 *       {@code source=pullbundles}, {@code line} (1-based), {@code reason} one of {@code malformed},
 *       {@code unknown-node}, {@code outside-hg}, {@code symlink-outside}, {@code missing}). Rejection, callback
 *       failure or skip of the asynchronous clone bundle check (attributes {@code source=clonebundles},
 *       {@code reason} one of {@code rejected}, {@code failed}, {@code publish-failed}, {@code already-running},
 *       and {@code format} when the format name is known). A signature public key dropped because it could not be
 *       parsed (attributes {@code source=signatures}, {@code index} (1-based in the given list)). A malformed line of the {@code bookmarks} file
 *       (attribute {@code source=bookmarks}).</li>
 *   <li>{@link Kind#WRITE_COMPLETED}: once after a transaction that changed the repository is closed (at the same
 *       point as hooks, after post hooks).</li>
 * </ul>
 *
 * @apiNote The message never contains server paths. When there is no listener, events are only logged with
 *     {@code System.Logger}.
 * @param kind the kind
 * @param repositoryDisplayName the repository display name, or {@code null} if none was given when opening
 * @param operation the operation kind for {@code WRITE_COMPLETED}, otherwise {@code null}
 * @param message human-readable text (for {@code WARNING}); it may be empty for {@code WRITE_COMPLETED}
 * @param attributes extra values (immutable; keys are lower case with dots)
 */
public record HgEvent(Kind kind, @Nullable String repositoryDisplayName, @Nullable OperationKind operation, String message,
                      Map<String, String> attributes) {

    /** Kind of event. New kinds are only appended. */
    public enum Kind {
        /** A warning where processing continues. */
        WARNING,
        /** A transaction that changed the repository was closed. */
        WRITE_COMPLETED
    }
}
