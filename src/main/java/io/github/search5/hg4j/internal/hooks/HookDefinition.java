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

/**
 * One hook of the {@code [hooks]} configuration section.
 *
 * @param name name including the suffix (used in messages)
 * @param type hook type, the part before the {@code .}
 * @param value configured value; never blank
 * @param priority value of {@code priority.<name>}; 0 if unset
 * @param order position of the last definition in the configuration, which orders hooks of equal priority
 * @param plain value of {@code <name>:run-with-plain}
 */
public record HookDefinition(String name, String type, String value, int priority, long order, RunWithPlain plain) {
    /**
     * Tells whether the value is a Python hook ({@code python:} prefix). Python hooks are not run: a hook type that can reject the operation rejects it, any other type only logs a warning.
     *
     * @return {@code true} for a Python hook
     */
    public boolean isPython() {
        return value.startsWith("python:");
    }

    /**
     * Tells whether the value names a registered Java hook ({@code java:} prefix).
     *
     * @return {@code true} for a Java hook
     */
    public boolean isJava() {
        return value.startsWith("java:");
    }
}
