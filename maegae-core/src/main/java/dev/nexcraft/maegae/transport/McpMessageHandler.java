package dev.nexcraft.maegae.transport;

/** Handles one MCP message body. A transport calls the handler and sends the outcome to the client. */
public interface McpMessageHandler {
    /**
     * Handles one JSON-RPC message.
     *
     * <p>This is a blocking call. The transport calls it from a virtual thread. The implementation must be
     * thread safe. The method does not throw for any input except {@code null}: it returns an outcome. It throws
     * only if an {@link Error} occurs; the implementation does not catch an {@code Error}.</p>
     *
     * @param requestBody the message body as JSON text
     * @return the outcome
     * @throws NullPointerException if {@code requestBody} is null
     */
    McpOutcome handle(String requestBody);
}
