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

import io.github.search5.hg4j.hooks.HookPoint;
import org.jspecify.annotations.Nullable;
import java.util.Map;
import java.util.Set;

/**
 * Properties of hook types: whether a type is supported, whether a non-zero status cancels the operation (the type can
 * reject), and whether a typed Java hook point exists.
 *
 * <p>Command hooks ({@code pre-<command>}, {@code post-<command>}, {@code fail-<command>}) and {@code preupdate} and
 * {@code update} are not supported: they never run, even if configured.
 */
public final class HookKinds {
    private static final Set<String> REJECTABLE = Set.of("prelock", "prewlock", "pretxnopen", "prechangegroup",
            "pretxnchangegroup", "prepushkey", "pretxnclose", "pretxnclose-bookmark", "pretxnclose-phase", "preoutgoing",
            "prelistkeys", "pretransmit-inline-clone-bundle", "precommit", "pretxncommit", "pretag");
    private static final Set<String> POST = Set.of("pushkey", "txnclose", "txnclose-bookmark", "txnclose-phase",
            "changegroup", "incoming", "outgoing", "listkeys", "txnabort", "commit", "tag");
    private static final Map<String, HookPoint> JAVA = Map.of(
            "prepushkey", HookPoint.PRE_PUSHKEY,
            "pushkey", HookPoint.POST_PUSHKEY,
            "prechangegroup", HookPoint.PRE_CHANGEGROUP,
            "changegroup", HookPoint.POST_CHANGEGROUP,
            "pretxncommit", HookPoint.PRE_COMMIT_CHANGESET);

    private HookKinds() {}

    /**
     * Tells whether the hook type is supported.
     *
     * @param type hook type
     * @return {@code true} if hooks of this type run
     */
    public static boolean supported(String type) {
        return REJECTABLE.contains(type) || POST.contains(type);
    }

    /**
     * Tells whether a non-zero status of this type cancels the operation. Every other supported type is a post type.
     *
     * @param type hook type
     * @return {@code true} if the type can reject
     */
    public static boolean rejectable(String type) {
        return REJECTABLE.contains(type);
    }

    /**
     * Returns the name of a Java hook point, used in rejection texts; {@link HookPoint#PRE_TRANSACTION} is not a Mercurial hook and is called {@code pretransaction}.
     *
     * @param point the hook point
     * @return its name
     */
    public static String nameOf(HookPoint point) {
        return switch (point) {
            case PRE_TRANSACTION -> "pretransaction";
            case PRE_CHANGEGROUP -> "prechangegroup";
            case PRE_PUSHKEY -> "prepushkey";
            case POST_PUSHKEY -> "pushkey";
            case POST_CHANGEGROUP -> "changegroup";
            case PRE_COMMIT_CHANGESET -> "pretxncommit";
        };
    }

    /**
     * Returns the immutable map for {@code env()} of a Java hook context: the given environment plus {@code HG_HOOKTYPE}, as shell hooks get it.
     *
     * @param env the {@code HG_*} variables of the hook
     * @param type hook type
     * @return the immutable map
     */
    public static Map<String, String> contextEnv(Map<String, String> env, String type) {
        Map<String, String> m = new java.util.HashMap<>(env);
        m.put("HG_HOOKTYPE", type);
        return Map.copyOf(m);
    }

    /**
     * Returns the typed Java hook point of a hook type.
     *
     * @param type hook type
     * @return the hook point, or {@code null} if the type has none
     */
    public static @Nullable HookPoint javaPoint(String type) {
        return JAVA.get(type);
    }
}
