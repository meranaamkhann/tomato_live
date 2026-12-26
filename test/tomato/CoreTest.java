package tomato;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;

/** Run with -Doffer.ms=200 -Dsilent.ms=1000 (see scripts/run_junit.sh). */
class CoreTest {
    Core c;

    @BeforeEach void setUp() {
        c = new Core();
        c.addRestaurant("res", 28.6, 77.2);
    }

    String ready(String key, double lat) {
        String id = (String) c.create("cus", key, key, "res", 100, lat, 77.21).get("id");
        c.pay("evt" + key, id, 100);
        c.transition(id, "READY", "res", "restaurant");
        return id;
    }
    @SuppressWarnings("unchecked")
    String offerFor(String rider) {
        var list = c.pendingOffers(rider);
        return list.isEmpty() ? null : ((Map<String, String>) list.get(0)).get("offer_id");
    }
    static int code(Runnable r) { try { r.run(); return 200; } catch (ApiException e) { return e.status; } }

    @Test void creationIsIdempotentPerCustomerAndKey() {
        var a = c.create("cus", "k", "h1", "res", 50, 1, 1);
        assertEquals(a.get("id"), c.create("cus", "k", "h1", "res", 50, 1, 1).get("id"));
        assertEquals(422, code(() -> c.create("cus", "k", "other", "res", 50, 1, 1)));
        assertNotEquals(a.get("id"), c.create("cus2", "k", "h1", "res", 50, 1, 1).get("id"));
    }

    @Test void illegalTransitionsAreRejected() {
        String id = (String) c.create("cus", "k", "h", "res", 100, 1, 1).get("id");
        assertEquals(409, code(() -> c.transition(id, "READY", "res", "restaurant")));
        assertEquals(409, code(() -> c.transition(id, "ACCEPTED", "res", "restaurant")), "unpaid");
        assertEquals(409, code(() -> c.transition(id, "DELIVERED", "res", "restaurant")));
        assertEquals(403, code(() -> c.transition(id, "CANCELLED", "other", "restaurant")));
        c.transition(id, "CANCELLED", "cus", "customer");
        assertEquals(409, code(() -> c.transition(id, "ACCEPTED", "res", "restaurant")));
    }

    @Test void paymentIsAcceptedOnceAndOnlyForTheRightAmount() {
        String id = (String) c.create("cus", "k", "h", "res", 100, 1, 1).get("id");
        assertEquals(400, code(() -> c.pay("e1", id, 99)));
        assertEquals("ACCEPTED", c.pay("e1", id, 100).get("status"));
        assertEquals(409, code(() -> c.pay("e1", id, 100)), "replay");
    }

    @Test void nearestRiderGetsTheOffer() {
        c.offerMs = 60_000;
        c.addRider("near", 2); c.addRider("far", 2);
        c.ping("near", 28.601, 77.2); c.ping("far", 28.63, 77.2);
        ready("1", 28.61);
        c.dispatch();
        assertNotNull(offerFor("near"));
        assertNull(offerFor("far"));
    }

    @Test void parallelDispatchNeverDoubleAssignsOrExceedsCapacity() throws Exception {
        c.offerMs = 60_000;
        for (int i = 0; i < 20; i++) { c.addRider("r" + i, 2); c.ping("r" + i, 28.6 + i * 0.0001, 77.2); }
        for (int i = 0; i < 60; i++) ready("o" + i, 28.61 + i * 0.0001);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var tasks = new ArrayList<Future<?>>();
            for (int i = 0; i < 200; i++) tasks.add(pool.submit(c::dispatch));
            for (var t : tasks) t.get();
        }
        var seen = new HashSet<String>();
        for (int i = 0; i < 20; i++) {
            var offers = c.pendingOffers("r" + i);
            assertTrue(offers.size() <= 2, "capacity");
            for (Object o : offers) assertTrue(seen.add(((Map<?, ?>) o).get("order_id").toString()), "order offered twice");
        }
        assertEquals(40, seen.size());   // 20 riders x capacity 2
    }

    @Test void lateAcceptIsRejectedAndOrderMovesOn() throws Exception {
        c.offerMs = 200;
        c.addRider("a", 1); c.addRider("b", 1);
        c.ping("a", 28.6, 77.2); c.ping("b", 28.61, 77.2);
        ready("1", 28.61);
        c.dispatch();
        String old = offerFor("a");
        Thread.sleep(300);
        assertEquals(409, code(() -> c.accept("a", old)));
        c.dispatch();
        assertNotNull(offerFor("b"));
        assertNull(offerFor("a"));
    }

    @Test void silentRiderIsOfflineAndLosesUnpickedOrder() throws Exception {
        c.offerMs = 60_000;
        c.addRider("a", 1);
        c.ping("a", 28.6, 77.2);
        String id = ready("1", 28.61);
        c.dispatch();
        c.accept("a", offerFor("a"));
        Thread.sleep(1100);
        c.dispatch();
        assertNull(c.get(id, "cus", "customer").get("rider_id"));
    }

    @Test void surgeWidensTheSearchRadius() {
        c.offerMs = 60_000;
        c.addRider("far", 1);
        c.ping("far", 28.654, 77.2);          // about 6 km from the restaurant
        ready("1", 28.61);
        c.dispatch();
        assertNull(offerFor("far"), "outside the normal 5 km radius");
        ready("2", 28.61);                    // two waiting orders for one free slot: surge
        c.dispatch();
        assertTrue(c.surge);
        assertNotNull(offerFor("far"));
    }

    @Test void eventsReachSubscribers() throws Exception {
        String id = (String) c.create("cus", "k", "h", "res", 100, 1, 1).get("id");
        var q = c.subscribe(id, "cus", "customer");
        assertTrue(q.poll(1, TimeUnit.SECONDS).contains("PLACED"));
        c.pay("e1", id, 100);
        assertTrue(q.poll(1, TimeUnit.SECONDS).contains("ACCEPTED"));
        assertEquals(403, code(() -> c.subscribe(id, "stranger", "customer")));
    }
}
