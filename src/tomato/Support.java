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

    static Map<String, Object> ask(Core c, String orderId, String user, String role) {
        synchronized (c) {
            var data = c.get(orderId, user, role);
            Core.Order o = c.order(orderId);
            String reason = delayReason(c, o);
            Object eta = data.get("eta_seconds");
            String answer = "Your order " + o.id + " is " + o.status + "."
                    + (o.riderId == null ? " No rider is assigned." : " A rider is assigned.")
                    + (eta == null ? "" : " Estimated arrival in about " + Math.max(1, (Long) eta / 60) + " min.")
                    + (reason.equals("NONE") ? " No delay is detected." : " Likely delay reason: " + reason + ".");
            return Map.of("answer", answer, "delay_reason", reason,
                    "tool_calls", List.of(Map.of("name", "get_order", "result", data),
                            Map.of("name", "classify_delay", "result", reason)));
        }
    }
}
