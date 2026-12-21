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
 * Hook output sink with a size limit.
 *
 * <p>If output was cut off because of the limit, {@link #exceeded()} is true, and after a hook point that can reject, the whole
 * request is rejected.
 */
public interface LimitedOutput {
    /**
     * Tells whether part of the output was discarded because the limit was exceeded.
     *
     * @return {@code true} if output was cut off
     */
    boolean exceeded();
}
