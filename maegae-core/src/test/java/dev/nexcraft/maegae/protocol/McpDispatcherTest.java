package dev.nexcraft.maegae.protocol;

import dev.nexcraft.maegae.internal.json.JacksonJsonCodec;
import dev.nexcraft.maegae.internal.json.JsonCodec;
import dev.nexcraft.maegae.internal.json.JsonNull;
import dev.nexcraft.maegae.internal.json.JsonNumber;
import dev.nexcraft.maegae.internal.json.JsonObject;
import dev.nexcraft.maegae.internal.json.JsonString;
import dev.nexcraft.maegae.internal.json.JsonValue;
import dev.nexcraft.maegae.transport.McpMessageHandler;
import dev.nexcraft.maegae.transport.McpOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class McpDispatcherTest {
    private static final JsonCodec CODEC = new JacksonJsonCodec();
    private static final String PARSE_ERROR = "Parse error";
    private static final String INVALID_REQUEST = "Invalid Request";
    private static final String NOT_FOUND = "Method not found";
    private static final String INTERNAL = "Internal error";

    private final McpDispatcher empty = McpDispatcher.create();

    /** The parts of an error reply. */
    private record ErrorReply(JsonValue id, int code, String message, boolean hasData) {
    }

    private static String body(McpOutcome outcome) {
        return assertInstanceOf(McpOutcome.Reply.class, outcome).body();
    }

    private static JsonObject object(McpOutcome outcome) {
        String text = body(outcome);
        assertFalse(text.endsWith("\n"), "no trailing newline");
        return assertInstanceOf(JsonObject.class, CODEC.parse(text));
    }

    private static ErrorReply error(McpOutcome outcome) {
        JsonObject reply = object(outcome);
        assertEquals(JsonString.of("2.0"), reply.values().get("jsonrpc"));
        assertNull(reply.values().get("result"));
        JsonObject error = assertInstanceOf(JsonObject.class, reply.values().get("error"));
        return new ErrorReply(reply.values().get("id"),
                assertInstanceOf(JsonNumber.class, error.values().get("code")).value().intValueExact(),
                assertInstanceOf(JsonString.class, error.values().get("message")).value(),
                error.values().containsKey("data"));
    }

    private static void assertError(McpOutcome outcome, int code, String message, JsonValue id) {
        assertEquals(new ErrorReply(id, code, message, false), error(outcome));
    }

    private static String request(String id, String method) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\"}";
    }

    // 1. Parse and shape errors

    static Stream<Arguments> malformedBodies() {
        return Stream.of(
                Arguments.of("not json", -32700, PARSE_ERROR),
                Arguments.of("", -32700, PARSE_ERROR),
                Arguments.of("   \n", -32700, PARSE_ERROR),
                Arguments.of("{", -32700, PARSE_ERROR),
                Arguments.of("{\"jsonrpc\":\"2.0\",\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"x\"}", -32700, PARSE_ERROR),
                Arguments.of("5", -32600, INVALID_REQUEST),
                Arguments.of("\"text\"", -32600, INVALID_REQUEST),
                Arguments.of("null", -32600, INVALID_REQUEST),
                Arguments.of("[]", -32600, INVALID_REQUEST),
                Arguments.of("[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"x\"}]", -32600, INVALID_REQUEST),
                Arguments.of("{}", -32600, INVALID_REQUEST),
                Arguments.of("{\"id\":1,\"method\":\"x\"}", -32600, INVALID_REQUEST),
                Arguments.of("{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"x\"}", -32600, INVALID_REQUEST),
                Arguments.of("{\"jsonrpc\":\"2.0\",\"id\":1}", -32600, INVALID_REQUEST),
                Arguments.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":1}", -32600, INVALID_REQUEST),
                Arguments.of("{\"jsonrpc\":\"2.0\",\"method\":1}", -32600, INVALID_REQUEST),
                Arguments.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"x\",\"params\":5}", -32600, INVALID_REQUEST),
                Arguments.of("{\"jsonrpc\":\"2.0\",\"method\":\"x\",\"params\":5}", -32600, INVALID_REQUEST),
                Arguments.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"x\",\"params\":\"s\"}", -32600, INVALID_REQUEST),
                Arguments.of("{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"x\"}", -32600, INVALID_REQUEST));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedBodies")
    void malformedMessagesGetAnErrorReplyWithNullIdAndNoData(String body, int code, String message) {
        assertError(empty.handle(body), code, message, JsonNull.INSTANCE);
    }

    @Test
    void pinsTheExactTextOfAParseErrorAndABatchRejection() {
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"Parse error\"}}",
                body(empty.handle("{")));
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32600,\"message\":\"Invalid Request\"}}",
                body(empty.handle("[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"x\"}]")));
    }

    // 2. Limits

    @Test
    void bodyOverTheSizeLimitGetsInvalidRequestWithoutAnException() {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + "a".repeat(1_048_576) + "\"}";
        assertError(empty.handle(body), -32600, INVALID_REQUEST, JsonNull.INSTANCE);
    }

    @Test
    void bodyNestedOverTheDepthLimitGetsInvalidRequestWithoutAnException() {
        String body = "[".repeat(65) + "]".repeat(65);
        assertError(empty.handle(body), -32600, INVALID_REQUEST, JsonNull.INSTANCE);
    }

    // 3. Unknown method

    @ParameterizedTest(name = "id {0}")
    @ValueSource(strings = {"\"abc\"", "0", "-1", "1.5", "1.0", "12345678901234567890123456789",
            "\"q\\\"b\\\\n\\nd\\u00e9\\u6f22\"", "\"\""})
    void unknownMethodEchoesTheIdInItsExactForm(String idText) {
        String marker = "UNIQUE-MARKER-4711";
        McpOutcome outcome = empty.handle(request(idText, marker));
        assertError(outcome, -32601, NOT_FOUND, CODEC.parse(idText));
        assertFalse(body(outcome).contains(marker));
        assertTrue(body(outcome).contains("\"id\":" + CODEC.serialize(CODEC.parse(idText)) + ","), body(outcome));
    }

    @Test
    void pinsTheExactTextOfAnUnknownMethodReplyWithANumericId() {
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}",
                body(empty.handle(request("1", "x"))));
    }

    // 4 and 5. Notifications and client responses

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/unknown\"}",
            "{\"jsonrpc\":\"2.0\",\"method\":\"x\",\"params\":{\"a\":1}}",
            "{\"jsonrpc\":\"2.0\",\"method\":\"x\",\"params\":[1,2]}",
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}",
            "{\"jsonrpc\":\"2.0\",\"id\":\"a\",\"result\":null}",
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32000,\"message\":\"m\"}}"})
    void validNotificationsAndClientResponsesGetNoReply(String body) {
        assertInstanceOf(McpOutcome.NoReply.class, empty.handle(body));
    }

    @Test
    void aNotificationIsNotRoutedEvenWhenARouteExists() {
        List<String> called = new ArrayList<>();
        var dispatcher = new McpDispatcher(Map.of("x", request -> {
            called.add(request.method());
            return JsonRpcResponse.success(request.id(), JsonValue.of("r"));
        }));
        assertInstanceOf(McpOutcome.NoReply.class, dispatcher.handle("{\"jsonrpc\":\"2.0\",\"method\":\"x\"}"));
        assertEquals(List.of(), called);
    }

    // 6. Routes

    @Test
    void routesARequestToItsHandlerAndEchoesTheResponse() {
        List<JsonRpcRequest> received = new ArrayList<>();
        var dispatcher = new McpDispatcher(Map.of("x", request -> {
            received.add(request);
            return JsonRpcResponse.success(request.id(), JsonValue.of("done"));
        }));
        McpOutcome outcome = dispatcher.handle("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"x\",\"params\":{\"k\":true}}");
        assertEquals(1, received.size());
        assertEquals("x", received.get(0).method());
        assertEquals(JsonRpcId.of(7), received.get(0).id());
        assertEquals(Optional.of(CODEC.parse("{\"k\":true}")), received.get(0).params());
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":\"done\"}", body(outcome));
    }

    @Test
    void requestWithoutParamsReachesTheHandlerWithEmptyParams() {
        List<Optional<JsonValue>> params = new ArrayList<>();
        var dispatcher = new McpDispatcher(Map.of("x", request -> {
            params.add(request.params());
            return JsonRpcResponse.success(request.id(), JsonValue.of(1));
        }));
        dispatcher.handle(request("7", "x"));
        assertEquals(List.of(Optional.empty()), params);
    }

    @Test
    void anErrorResponseFromAHandlerIsSerializedAsIs() {
        var dispatcher = new McpDispatcher(Map.of("x", request ->
                JsonRpcResponse.failure(request.id(), new JsonRpcError(-32000, "custom"))));
        assertError(dispatcher.handle(request("\"a\"", "x")), -32000, "custom", JsonString.of("a"));
    }

    @Test
    void aHandlerExceptionBecomesAnInternalErrorWithoutItsText() {
        var dispatcher = new McpDispatcher(Map.of(
                "boom", request -> { throw new IllegalStateException("SECRET-MARKER"); },
                "none", request -> null));
        McpOutcome outcome = dispatcher.handle(request("5", "boom"));
        assertError(outcome, -32603, INTERNAL, JsonNumber.of(5));
        assertFalse(body(outcome).contains("SECRET-MARKER"));
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":5,\"error\":{\"code\":-32603,\"message\":\"Internal error\"}}",
                body(outcome));
        assertError(dispatcher.handle(request("6", "none")), -32603, INTERNAL, JsonNumber.of(6));
    }

    @Test
    void anErrorFromAHandlerPropagatesUnchanged() {
        var failure = new AssertionError("fatal");
        var dispatcher = new McpDispatcher(Map.of("x", request -> { throw failure; }));
        assertSame(failure, assertThrows(AssertionError.class, () -> dispatcher.handle(request("1", "x"))));
    }

    @Test
    void routesTwoMethodsToTheRightHandlersAndMatchesCaseExactly() {
        var dispatcher = new McpDispatcher(Map.of(
                "a", request -> JsonRpcResponse.success(request.id(), JsonValue.of("from-a")),
                "b", request -> JsonRpcResponse.success(request.id(), JsonValue.of("from-b"))));
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"from-a\"}", body(dispatcher.handle(request("1", "a"))));
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":\"from-b\"}", body(dispatcher.handle(request("2", "b"))));
        assertError(dispatcher.handle(request("3", "A")), -32601, NOT_FOUND, JsonNumber.of(3));
    }

    // Failures inside the codec

    private record FaultyCodec(boolean failParse, boolean failSerialize) implements JsonCodec {
        @Override
        public JsonValue parse(String json) {
            if (failParse) {
                throw new IllegalStateException("SECRET-MARKER");
            }
            return CODEC.parse(json);
        }

        @Override
        public String serialize(JsonValue value) {
            if (failSerialize) {
                throw new IllegalStateException("SECRET-MARKER");
            }
            return CODEC.serialize(value);
        }
    }

    @Test
    void anUnexpectedParserFailureGetsInternalErrorWithNullId() {
        var dispatcher = new McpDispatcher(Map.of(), new FaultyCodec(true, false));
        McpOutcome outcome = dispatcher.handle(request("1", "x"));
        assertError(outcome, -32603, INTERNAL, JsonNull.INSTANCE);
        assertFalse(body(outcome).contains("SECRET-MARKER"));
    }

    @Test
    void aSerializationFailureGetsTheFixedInternalErrorWithNullId() {
        var dispatcher = new McpDispatcher(Map.of(), new FaultyCodec(false, true));
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":\"Internal error\"}}",
                body(dispatcher.handle(request("1", "x"))));
    }

    // 7 and 8. Copy and null

    @Test
    void changingTheRoutesMapAfterConstructionChangesNothing() {
        Map<String, McpDispatcher.RequestHandler> routes = new HashMap<>();
        routes.put("a", request -> JsonRpcResponse.success(request.id(), JsonValue.of("a")));
        var dispatcher = new McpDispatcher(routes);
        routes.put("late", request -> JsonRpcResponse.success(request.id(), JsonValue.of("late")));
        routes.remove("a");
        assertError(dispatcher.handle(request("1", "late")), -32601, NOT_FOUND, JsonNumber.of(1));
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":\"a\"}", body(dispatcher.handle(request("2", "a"))));
    }

    @Test
    void nullBodyIsRejectedAndNullReplyBodyIsRejected() {
        assertEquals("requestBody", assertThrows(NullPointerException.class, () -> empty.handle(null)).getMessage());
        assertThrows(NullPointerException.class, () -> new McpOutcome.Reply(null));
    }

    @Test
    void theDispatcherIsAMessageHandler() {
        McpMessageHandler handler = McpDispatcher.create();
        assertInstanceOf(McpOutcome.Reply.class, handler.handle("{"));
    }

    // 9. Concurrency

    @Test
    void manyVirtualThreadsGetTheirOwnReplies() throws Exception {
        var dispatcher = new McpDispatcher(Map.of("echo", request -> JsonRpcResponse.success(request.id(),
                ((JsonObject) request.params().orElseThrow()).values().get("v"))));
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> futures = new ArrayList<>();
            for (int thread = 0; thread < 64; thread++) {
                int t = thread;
                futures.add(executor.submit(() -> {
                    for (int n = 0; n < 200; n++) {
                        String id = "t" + t + "-" + n;
                        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                                + "\",\"method\":\"echo\",\"params\":{\"v\":\"" + id + "\"}}";
                        String expected = "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":\"" + id + "\"}";
                        String actual = ((McpOutcome.Reply) dispatcher.handle(body)).body();
                        if (!expected.equals(actual)) {
                            return "expected " + expected + " but was " + actual;
                        }
                    }
                    return "";
                }));
            }
            for (Future<String> future : futures) {
                assertEquals("", future.get());
            }
        }
    }
}
