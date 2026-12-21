package tomato;

import java.util.*;
import java.util.concurrent.*;

/** Run: java -Doffer.ms=200 -Dsilent.ms=1000 -cp out tomato.RaceTest */
public final class RaceTest {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); System.out.println("ok  " + what); }
    static int status(Runnable r) { try { r.run(); return 200; } catch (ApiException e) { return e.status; } }

    static String ready(Core c, String key) {
        String id = (String) c.create("cus", key, key, "res", 100, 28.61, 77.21).get("id");
        c.pay("evt" + key, id, 100);
        c.transition(id, "ACCEPTED", "res", "restaurant");
        c.transition(id, "READY", "res", "restaurant");
        return id;
    }
    @SuppressWarnings("unchecked")
    static String offer(Core c, String rider) {
        var list = c.pendingOffers(rider);
        return list.isEmpty() ? null : ((Map<String, String>) list.get(0)).get("offer_id");
    }

    public static void main(String[] args) throws Exception {
        var c = new Core();
        c.addRestaurant("res", 28.6, 77.2);
        c.addRider("a", 2); c.addRider("b", 2);
        c.ping("a", 28.6, 77.2); c.ping("b", 28.61, 77.2);
        String first = ready(c, "1");
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 100; i++) pool.submit(c::dispatch);
        }
        check(c.pendingOffers("a").size() == 1 && c.pendingOffers("b").isEmpty(), "parallel dispatch makes one offer, to the nearest");
        String old = offer(c, "a");
        Thread.sleep(250);
        check(status(() -> c.accept("a", old)) == 409, "late accept is rejected");
        c.dispatch();
        check(offer(c, "b") != null, "expired offer moves to the next rider");
        c.accept("b", offer(c, "b"));
        String second = ready(c, "2");
        c.dispatch();
        check(offer(c, "b") != null, "second order is batched with the same rider");
        c.accept("b", offer(c, "b"));
        check(first.equals(c.get(second, "cus", "customer").get("batched_with")), "batch is visible on the order");
        String third = ready(c, "3");
        c.dispatch();
        check(offer(c, "b") == null && offer(c, "a") != null, "full rider gets nothing more");
        c.transition(third, "CANCELLED", "res", "restaurant");
        check(offer(c, "a") == null, "cancel withdraws the offer");
        Thread.sleep(1100);
        ready(c, "4");
        c.dispatch();
        check(offer(c, "a") == null, "silent riders are offline");
        c.ping("a", 28.6, 77.2);
        c.dispatch();
        check(c.get(first, "cus", "customer").get("rider_id") == null, "order of a silent rider is taken back");
    }
}
