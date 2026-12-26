package tomato;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/**
 * Claude with tool calls. The tools take no arguments: the server fixes the order, so the model
 * cannot read anyone else's. Any failure or a doubtful answer falls back to the rule-based reply.
 */
final class Llm {
    private static final List<String> STATUSES = List.of("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED");

    static Map<String, Object> ask(Core core, Map<?, ?> body, String user, String role) {
        String orderId = Main.text(body, "order_id");
        String asked = body.get("question") instanceof String q0 ? q0 : "";
        var fallback = Support.ask(core, orderId, user, role, asked);     // also enforces ownership
        String key = System.getenv("ANTHROPIC_API_KEY");
        if (key == null || key.isBlank()) return fallback;
        try {
            String question = body.get("question") instanceof String q && q.length() <= 500 ? q : "Where is my order?";
            var messages = new ArrayList<Object>(List.of(Map.of("role", "user", "content", question)));
            var used = new ArrayList<Object>();
            var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            var schema = Map.of("type", "object", "properties", Map.of());
            var tools = List.of(
                    Map.of("name", "get_order", "description", "Current data for the customer's order", "input_schema", schema),
                    Map.of("name", "classify_delay", "description", "Delay reason code for the order", "input_schema", schema));
            for (int turn = 0; turn < 4; turn++) {
                var request = Map.of("model", "claude-haiku-5-5", "max_tokens", 500,
                        "system", "You are food delivery support. Use the tools and state only facts they return. "
                                + "Always include the exact order status code. Answer in at most 3 sentences.",
                        "tools", tools, "tool_choice", Map.of("type", turn == 0 ? "any" : "auto"), "messages", messages);
                var res = http.send(HttpRequest.newBuilder(URI.create(Main.env("ANTHROPIC_BASE_URL", "https://api.anthropic.com") + "/v1/messages"))
                        .timeout(Duration.ofSeconds(15)).header("x-api-key", key)
                        .header("anthropic-version", "2023-06-01").header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(request))).build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() != 200) return fallback;
                var content = (List<?>) ((Map<?, ?>) Json.parse(res.body())).get("content");
                var results = new ArrayList<Object>();
                var answer = new StringBuilder();
                for (Object item : content) {
                    var block = (Map<?, ?>) item;
                    if ("text".equals(block.get("type"))) answer.append(block.get("text"));
                    if (!"tool_use".equals(block.get("type"))) continue;
                    Object result = "get_order".equals(block.get("name")) ? core.get(orderId, user, role)
                            : Support.ask(core, orderId, user, role).get("delay_reason");
                    used.add(Map.of("name", block.get("name"), "result", result));
                    results.add(Map.of("type", "tool_result", "tool_use_id", block.get("id"), "content", Json.write(result)));
                }
                if (!results.isEmpty()) {
                    messages.add(Map.of("role", "assistant", "content", content));
                    messages.add(Map.of("role", "user", "content", results));
                    continue;
                }
                String status = (String) core.get(orderId, user, role).get("status"), text = answer.toString();
                boolean grounded = !used.isEmpty() && text.contains(status)
                        && STATUSES.stream().noneMatch(s -> !s.equals(status) && text.contains(s));
                return grounded ? Map.of("answer", text, "delay_reason", fallback.get("delay_reason"), "tool_calls", used) : fallback;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.err.println("LLM failed: " + e);
        }
        return fallback;
    }
}
