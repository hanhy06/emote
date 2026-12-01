package io.github.hanhy06.emote.api;

/**
 * Cancellable server-thread player play request, after policy checks and before replacement or session registration.
 * Listeners run in registration order; cancellation or a runtime exception rejects the request and ends dispatch.
 */
@FunctionalInterface
public interface EmotePlayListener {
    void onStarting(EmotePlayEvent event);
}
