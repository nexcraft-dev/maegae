package dev.nexcraft.maegae.protocol;

import dev.nexcraft.maegae.internal.json.JacksonJsonCodec;
import dev.nexcraft.maegae.internal.json.JsonCodec;
import dev.nexcraft.maegae.internal.json.JsonParseException;
import dev.nexcraft.maegae.transport.McpMessageHandler;
import dev.nexcraft.maegae.transport.McpOutcome;

import java.util.Map;
import java.util.Objects;

/**
 * Handles JSON-RPC framing for MCP messages and routes requests by method name.
 *
 * <p>For internal use by Maegae. There is no stability guarantee. The dispatcher is stateless and thread safe.
 * It does not support JSON-RPC batching. Replies never contain text from the request or from an exception.
 * Today the dispatcher has no methods: every valid request gets "Method not found".</p>
 */
public final class McpDispatcher implements McpMessageHandler {
    private static final McpOutcome NO_REPLY = new McpOutcome.NoReply();
    private static final String INTERNAL_ERROR_BODY =
            "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":\"Internal error\"}}";

    private final Map<String, RequestHandler> routes;
    private final JsonRpcMessageParser parser;
    private final JsonRpcMessageSerializer serializer;

    /** Handles one valid request. A handler returns a success or an error response and does not throw. */
    interface RequestHandler {
        JsonRpcResponse handle(JsonRpcRequest request);
    }

    McpDispatcher(final Map<String, RequestHandler> routes) {
        this(routes, new JacksonJsonCodec());
    }

    McpDispatcher(final Map<String, RequestHandler> routes, final JsonCodec codec) {
        this.routes = Map.copyOf(routes);
        this.parser = new JsonRpcMessageParser(codec);
        this.serializer = new JsonRpcMessageSerializer(codec);
    }

    /**
     * Creates a dispatcher with no methods.
     *
     * @return the dispatcher
     */
    public static McpDispatcher create() {
        return new McpDispatcher(Map.of());
    }

    @Override
    public McpOutcome handle(final String requestBody) {
        Objects.requireNonNull(requestBody, "requestBody");
        final JsonRpcMessage message;
        try {
            message = parser.parse(requestBody);
        } catch (JsonParseException failure) {
            return reply(failure.isResourceLimit()
                    ? JsonRpcErrorResponses.invalidRequest()
                    : JsonRpcErrorResponses.fromParsingFailure(failure));
        } catch (JsonRpcValidationException failure) {
            return reply(JsonRpcErrorResponses.fromValidationFailure(failure));
        } catch (RuntimeException failure) {
            return reply(JsonRpcErrorResponses.internalError());
        }
        return switch (message) {
            case JsonRpcNotification notification -> NO_REPLY;
            case JsonRpcResponse response -> NO_REPLY;
            case JsonRpcRequest request -> reply(dispatch(request));
        };
    }

    private JsonRpcResponse dispatch(final JsonRpcRequest request) {
        final RequestHandler handler = routes.get(request.method());
        if (handler == null) {
            return JsonRpcErrorResponses.methodNotFound(request.id());
        }
        try {
            return Objects.requireNonNull(handler.handle(request), "response");
        } catch (RuntimeException failure) {
            return JsonRpcErrorResponses.internalError(request.id());
        }
    }

    private McpOutcome reply(final JsonRpcResponse response) {
        try {
            return new McpOutcome.Reply(serializer.serialize(response));
        } catch (RuntimeException failure) {
            return new McpOutcome.Reply(INTERNAL_ERROR_BODY);
        }
    }
}
