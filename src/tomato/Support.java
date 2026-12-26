package tomato;

import java.util.*;

/** Rule-based support: answers are built only from tool results. An LLM layer can call the same tools. */
final class Support {
    static String delayReason(Core c, Core.Order o) {
        long age = Core.now() - o.createdAt, inState = Core.now() - o.changedAt;
        if (Core.closed(o)) return "NONE";
        if (!o.paid) return "PAYMENT_PENDING";
        if ((o.status.equals("PLACED") || o.status.equals("ACCEPTED")) && age > 20 * 60_000) return "RESTAURANT_SLOW";
        if (o.status.equals("READY") && o.riderId == null && inState > 60_000) return "NO_RIDER_AVAILABLE";
        if (o.riderId != null && Core.now() - c.riders.get(o.riderId).lastPing > Core.SILENT_MS) return "RIDER_OFFLINE";
        if (age > 45 * 60_000) return "TRANSIT_DELAY";
        return "NONE";
    }

    private static final Map<String, String> WHY = Map.of(
            "PAYMENT_PENDING", "payment has not been confirmed yet",
            "RESTAURANT_SLOW", "the restaurant is taking longer than usual to prepare it",
            "NO_RIDER_AVAILABLE", "no rider has been available nearby yet",
            "RIDER_OFFLINE", "the assigned rider has stopped sending their location",
            "TRANSIT_DELAY", "the delivery is taking longer than usual");

    static Map<String, Object> ask(Core c, String orderId, String user, String role) { return ask(c, orderId, user, role, ""); }

    static Map<String, Object> ask(Core c, String orderId, String user, String role, String question) {
        synchronized (c) {
            var data = c.get(orderId, user, role);
            Core.Order o = c.order(orderId);
            String reason = delayReason(c, o);
            Object eta = data.get("eta_seconds");
            String where = "Your order " + o.id + " is " + o.status + "."
                    + (o.riderId == null ? " No rider is assigned." : " A rider is assigned.")
                    + (eta == null ? "" : " Estimated arrival in about " + Math.max(1, (Long) eta / 60) + " min.");
            String why = reason.equals("NONE")
                    ? "No delay is detected: the order is " + o.status + " and on its usual schedule."
                    : "It is running late because " + WHY.get(reason) + ". Current status: " + o.status + ".";
            boolean asksWhy = question.toLowerCase().matches(".*\\b(late|delay|delayed|why|slow|long|stuck)\\b.*");
            String answer = asksWhy ? why + (eta == null ? "" : " Estimated arrival in about " + Math.max(1, (Long) eta / 60) + " min.")
                    : where + (reason.equals("NONE") ? "" : " " + why);
            return Map.of("answer", answer, "delay_reason", reason,
                    "tool_calls", List.of(Map.of("name", "get_order", "result", data),
                            Map.of("name", "classify_delay", "result", reason)));
        }
    }
}
