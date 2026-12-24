package dev.nexcraft.maegae.transport;

import java.util.Objects;

/**
 * The result of handling one message. The transport decides what each outcome means in its protocol, for
 * example the HTTP status and the headers.
 */
public sealed interface McpOutcome permits McpOutcome.Reply, McpOutcome.NoReply {
    /**
     * A complete JSON-RPC response body in JSON text.
     *
     * @param body the response body; not null
     */
    record Reply(String body) implements McpOutcome {
        /** Requires a body. */
        public Reply {
            Objects.requireNonNull(body, "body");
        }
    }

    /** The input needs no response: it is a notification or a client response. */
    record NoReply() implements McpOutcome {
    }
}
