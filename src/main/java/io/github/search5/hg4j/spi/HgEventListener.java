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

/**
 * Receiver of event notifications. It is set on the environment ({@code HgEnvironment.Builder.eventListener}).
 *
 * @apiNote Called on the thread that handles the request, without holding a repository lock; it must return quickly.
 * @apiNote It must be thread safe, because several requests may call it at the same time.
 * @apiNote An exception is ignored and does not affect the request (the same policy as for the
 *     exception of a post hook, which does not cancel what was applied).
 */
@FunctionalInterface
public interface HgEventListener {

    /**
     * Receives one event.
     *
     * @param event the event
     */
    void onEvent(HgEvent event);
}
