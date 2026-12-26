package tomato;

import java.util.*;
import java.util.concurrent.*;

/**
 * All domain state. Methods are synchronized, so each check and write is atomic:
 * that is what prevents double assignment. This holds for ONE running instance only.
 */
final class Core {
    static final long OFFER_MS = Long.getLong("offer.ms", 30_000), SILENT_MS = Long.getLong("silent.ms", 60_000);
    static final double ROAD = 1.3, BATCH_KM = 2, RADIUS_KM = 5, CELL = 0.01, KMPH = 20;

    static final class Rider { String id, cell; int capacity, load; double lat, lng; long lastPing; }
    static final class Restaurant { String id; double lat, lng; }
    static final class Offer { String id, orderId, riderId, status = "pending"; long expiresAt; }
    static final class Order {
        String id, customerId, restaurantId, riderId, status = "PLACED";
        double total, lat, lng; boolean paid; long createdAt = now(), changedAt = now();
        Offer offer; Set<String> tried = new HashSet<>(); List<String> log = new ArrayList<>();
    }

    final Map<String, Rider> riders = new HashMap<>();
    final Map<String, Restaurant> restaurants = new ConcurrentHashMap<>();
    final Map<String, Order> orders = new LinkedHashMap<>();
    final Map<String, Offer> offers = new HashMap<>();
    final Map<String, Set<Rider>> grid = new HashMap<>();
    final Map<String, String[]> idempotency = new HashMap<>();
    final Set<String> events = new HashSet<>();
    private final Map<String, List<BlockingQueue<String>>> subscribers = new HashMap<>();

    final Map<String, List<Order>> active = new HashMap<>();   // riderId -> orders being carried

    record Idem(String key, String bodyHash, String orderId) {}
    record Event(String id) {}
    /** READY orders not yet picked up: the only orders dispatch looks at. */
    final Set<Order> open = new LinkedHashSet<>();
    final java.util.concurrent.ArrayBlockingQueue<Boolean> wake = new java.util.concurrent.ArrayBlockingQueue<>(1);
    /** Surge: more waiting orders than free rider slots. Dispatch then searches wider and batches more. */
    volatile boolean surge;
    long offerMs = OFFER_MS;   // tests shorten or lengthen it per instance
    private double radius = RADIUS_KM, batchKm = BATCH_KM;
    Store store;                                          // null = memory only
    private final Set<Object> dirty = new LinkedHashSet<>();   // changed rows, in the order they changed
    private final Set<Rider> moved = new HashSet<>();
    private void touch(Object row) { if (store != null) dirty.add(row); }
    /** Commits changed rows before the request is answered. */
    private void flush() { if (store != null && !dirty.isEmpty()) { store.write(dirty); dirty.clear(); } }
    /** Locations arrive every 5 s from every rider, so they are written in batches, not per ping. */
    synchronized void flushLocations() { moved.forEach(this::touch); moved.clear(); flush(); }
    private static void note(Order o, String what) { if (o.log.size() < 50) o.log.add(java.time.Instant.now() + " " + what); }
    synchronized List<String> history(String orderId, String user, String role) {
        Order o = order(orderId);
        authorize(o, user, role);
        return List.copyOf(o.log);
    }

    static long now() { return System.currentTimeMillis(); }
    static String id(String prefix) { return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16); }
    static ApiException conflict(String code, String msg) { return new ApiException(409, code, msg); }
    static ApiException forbidden() { return new ApiException(403, "forbidden", "Not allowed for this user"); }
    static boolean closed(Order o) { return o.status.equals("DELIVERED") || o.status.equals("CANCELLED"); }

    synchronized void addRider(String id, int capacity) {
        var r = new Rider(); r.id = id; r.capacity = capacity; riders.put(id, r); touch(r); flush();
    }
    synchronized void addRestaurant(String id, double lat, double lng) {
        var r = new Restaurant(); r.id = id; r.lat = lat; r.lng = lng; restaurants.put(id, r); touch(r); flush();
    }

    Order order(String id) {
        Order o = orders.get(id);
        if (o == null) throw new ApiException(404, "not_found", "Order not found");
        return o;
    }
    void authorize(Order o, String user, String role) {
        boolean ok = switch (role) {
            case "admin" -> true;
            case "customer" -> o.customerId.equals(user);
            case "restaurant" -> o.restaurantId.equals(user);
            case "rider" -> user.equals(o.riderId);
            default -> false;
        };
        if (!ok) throw forbidden();
    }

    synchronized Map<String, Object> create(String customer, String key, String bodyHash,
                                            String restaurant, double total, double lat, double lng) {
        String scoped = customer + ":" + key;
        String[] seen = idempotency.get(scoped);
        if (seen != null) {
            if (!seen[0].equals(bodyHash)) throw new ApiException(422, "idempotency_mismatch", "Key reused with a different body");
            return view(order(seen[1]));
        }
        if (!restaurants.containsKey(restaurant)) throw new ApiException(400, "validation_error", "Unknown restaurant_id");
        var o = new Order();
        o.id = id("ord"); o.customerId = customer; o.restaurantId = restaurant;
        o.total = total; o.lat = lat; o.lng = lng;
        orders.put(o.id, o);
        idempotency.put(scoped, new String[] {bodyHash, o.id});
        touch(o); touch(new Idem(scoped, bodyHash, o.id)); note(o, "placed"); flush();
        return view(o);
    }

    synchronized Map<String, Object> transition(String orderId, String to, String user, String role) {
        Order o = order(orderId);
        authorize(o, user, role);
        String from = o.status;
        boolean legal = switch (to) {
            case "ACCEPTED" -> from.equals("PLACED") || from.equals("ACCEPTED");
            case "READY" -> from.equals("ACCEPTED");
            case "PICKED_UP" -> from.equals("READY") && o.riderId != null;
            case "DELIVERED" -> from.equals("PICKED_UP");
            case "CANCELLED" -> from.equals("PLACED") || from.equals("ACCEPTED") || from.equals("READY");
            default -> false;
        };
        if (to.equals("ACCEPTED") && from.equals("ACCEPTED") && !o.paid) legal = false;
        if (!legal) throw conflict("illegal_transition", from + " -> " + to + " is not allowed");
        boolean allowed = role.equals("admin") || switch (to) {
            case "ACCEPTED", "READY" -> role.equals("restaurant");
            case "PICKED_UP", "DELIVERED" -> role.equals("rider");
            default -> role.equals("restaurant") || (role.equals("customer") && from.equals("PLACED"));
        };
        if (!allowed) throw forbidden();
        if (to.equals("ACCEPTED") && !o.paid) throw conflict("payment_required", "Payment has not succeeded");
        if (to.equals("ACCEPTED") && from.equals("ACCEPTED")) return view(o);
        o.status = to; o.changedAt = now();
        if (to.equals("READY")) { open.add(o); wake.offer(true); }
        if (to.equals("PICKED_UP") || to.equals("CANCELLED")) open.remove(o);
        if (to.equals("CANCELLED")) release(o, "cancelled");
        if (to.equals("DELIVERED")) riders.get(o.riderId).load--;
        if (closed(o) && o.riderId != null) active.get(o.riderId).remove(o);
        touch(o); note(o, from + " -> " + to); flush();
        publish(o);
        return view(o);
    }

    synchronized Map<String, Object> pay(String eventId, String orderId, double amount) {
        if (events.contains(eventId)) throw conflict("replayed_event", "Event already processed");
        Order o = order(orderId);
        if (Math.abs(o.total - amount) > 0.001) throw new ApiException(400, "amount_mismatch", "Amount differs from order total");
        if (o.status.equals("CANCELLED")) throw conflict("order_cancelled", "Order is cancelled");
        events.add(eventId);
        o.paid = true;
        if (o.status.equals("PLACED")) { o.status = "ACCEPTED"; o.changedAt = now(); note(o, "payment succeeded, accepted"); }
        else note(o, "payment succeeded");
        touch(new Event(eventId)); touch(o); flush();
        publish(o);
        return view(o);
    }

    synchronized void ping(String riderId, double lat, double lng) {
        Rider r = riders.get(riderId);
        if (r == null) throw new ApiException(404, "not_found", "Rider not found");
        String next = (int) Math.floor(lat / CELL) + ":" + (int) Math.floor(lng / CELL);
        if (!next.equals(r.cell)) {
            if (r.cell != null) grid.get(r.cell).remove(r);
            grid.computeIfAbsent(next, k -> new HashSet<>()).add(r);
            r.cell = next;
        }
        r.lat = lat; r.lng = lng; r.lastPing = now();
        if (store != null) moved.add(r);
        active.getOrDefault(riderId, List.of()).forEach(this::publish);
    }

    static double km(double lat1, double lng1, double lat2, double lng2) {
        double x = Math.toRadians(lng2 - lng1) * Math.cos(Math.toRadians((lat1 + lat2) / 2)), y = Math.toRadians(lat2 - lat1);
        return Math.sqrt(x * x + y * y) * 6371;
    }

    /** Nearest online rider with spare capacity, reading only grid cells inside the radius. */
    private Rider nearest(Order o) {
        Restaurant at = restaurants.get(o.restaurantId);
        boolean bestBatches = false;
        int latSpan = (int) Math.ceil(radius / 111 / CELL);
        int lngSpan = (int) Math.ceil(radius / (111 * Math.max(0.2, Math.cos(Math.toRadians(at.lat)))) / CELL);
        int y = (int) Math.floor(at.lat / CELL), x = (int) Math.floor(at.lng / CELL);
        Rider best = null; double bestKm = radius;
        for (int dy = -latSpan; dy <= latSpan; dy++)
            for (int dx = -lngSpan; dx <= lngSpan; dx++)
                for (Rider r : grid.getOrDefault((y + dy) + ":" + (x + dx), Set.of())) {
                    if (r.load >= r.capacity || now() - r.lastPing > SILENT_MS || o.tried.contains(r.id)) continue;
                    double d = km(at.lat, at.lng, r.lat, r.lng);
                    if (d > radius) continue;
                    boolean batches = partner(r.id, o) != null;     // same pickup, nearby drop: preferred
                    if (best == null || (batches && !bestBatches) || (batches == bestBatches && d < bestKm)) {
                        best = r; bestKm = d; bestBatches = batches;
                    }
                }
        return best;
    }

    /** Another order this rider has not picked up, from the same restaurant, dropping close to this one. */
    private Order partner(String riderId, Order o) {
        for (Order p : active.getOrDefault(riderId, List.of()))
            if (p != o && p.status.equals("READY") && p.restaurantId.equals(o.restaurantId)
                    && km(p.lat, p.lng, o.lat, o.lng) <= batchKm) return p;
        return null;
    }

    /** One dispatch pass; called only by the background worker. */
    synchronized void dispatch() {
        long waiting = open.stream().filter(o -> o.riderId == null && o.offer == null).count();
        long free = riders.values().stream().filter(r -> now() - r.lastPing <= SILENT_MS).mapToLong(r -> Math.max(0, r.capacity - r.load)).sum();
        surge = waiting > free;
        radius = surge ? RADIUS_KM * 1.6 : RADIUS_KM;
        batchKm = surge ? BATCH_KM * 1.5 : BATCH_KM;
        for (Order o : List.copyOf(open)) {
            if (!o.status.equals("READY")) continue;
            if (o.riderId != null) {
                Rider holder = riders.get(o.riderId);
                if (now() - holder.lastPing <= SILENT_MS) continue;
                for (Offer f : offers.values())            // accepted, then went silent before pickup
                    if (f.orderId.equals(o.id) && f.status.equals("accepted")) { f.status = "lost"; touch(f); }
                holder.load--; active.get(holder.id).remove(o); o.riderId = null;
                touch(o); note(o, "rider " + holder.id + " went offline, reassigning");
                publish(o);
            }
            if (o.offer != null) {
                if (now() < o.offer.expiresAt) continue;
                release(o, "expired");
            }
            Rider r = nearest(o);
            if (r == null) { o.tried.clear(); continue; }   // start a new round on the next pass
            var f = new Offer();
            f.id = id("off"); f.orderId = o.id; f.riderId = r.id; f.expiresAt = now() + offerMs;
            r.load++;                                       // capacity is reserved when the offer is made
            offers.put(f.id, f);
            o.offer = f; o.tried.add(r.id);
            touch(f);
            Restaurant at = restaurants.get(o.restaurantId);
            note(o, String.format("offered to %s, %.2f km away%s", r.id, km(at.lat, at.lng, r.lat, r.lng),
                    partner(r.id, o) != null ? ", batched" : ""));
        }
        flush();
    }

    private void release(Order o, String why) {
        if (o.offer != null) { o.offer.status = why; touch(o.offer); note(o, "offer " + why); riders.get(o.offer.riderId).load--; o.offer = null; }
        else if (o.riderId != null) riders.get(o.riderId).load--;
    }

    synchronized Map<String, Object> accept(String riderId, String offerId) {
        Offer f = offers.get(offerId);
        if (f == null || !f.riderId.equals(riderId)) throw new ApiException(404, "not_found", "Offer not found");
        Order o = order(f.orderId);
        if (f.status.equals("accepted")) return view(o);    // safe retry
        if (!f.status.equals("pending") || now() >= f.expiresAt) throw conflict("offer_expired", "Offer is no longer available");
        f.status = "accepted"; o.riderId = riderId; o.offer = null; o.changedAt = now();
        active.computeIfAbsent(riderId, k -> new ArrayList<>()).add(o);
        touch(f); touch(o); note(o, "accepted by " + riderId); flush();
        publish(o);
        return view(o);
    }

    synchronized List<Object> pendingOffers(String riderId) {
        var out = new ArrayList<>();
        for (Offer f : offers.values())
            if (f.riderId.equals(riderId) && f.status.equals("pending") && now() < f.expiresAt)
                out.add(Map.of("offer_id", f.id, "order_id", f.orderId));
        return out;
    }

    synchronized Map<String, Object> get(String orderId, String user, String role) {
        Order o = order(orderId);
        authorize(o, user, role);
        return view(o);
    }

    Map<String, Object> view(Order o) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", o.id); m.put("status", o.status); m.put("total", o.total); m.put("paid", o.paid);
        m.put("customer_id", o.customerId); m.put("restaurant_id", o.restaurantId); m.put("rider_id", o.riderId);
        Rider r = o.riderId == null || closed(o) ? null : riders.get(o.riderId);
        boolean seen = r != null && r.lastPing > 0;
        Long eta = null;
        if (seen) {
            Restaurant s = restaurants.get(o.restaurantId);
            double d = o.status.equals("PICKED_UP") ? km(r.lat, r.lng, o.lat, o.lng)
                    : km(r.lat, r.lng, s.lat, s.lng) + km(s.lat, s.lng, o.lat, o.lng);
            eta = Math.round(d * ROAD / KMPH * 3600);
        }
        Order other = o.riderId == null ? null : partner(o.riderId, o);
        if (eta != null && other != null && other.createdAt <= o.createdAt)   // the older order is dropped first
            eta += Math.round(km(other.lat, other.lng, o.lat, o.lng) * ROAD / KMPH * 3600);
        m.put("batched_with", other == null ? null : other.id);
        m.put("eta_seconds", eta);
        m.put("rider_location", seen ? Map.of("lat", r.lat, "lng", r.lng) : null);
        return m;
    }

    /** For ops: every open order that has a delay reason. */
    synchronized List<Object> delays() {
        var out = new ArrayList<>();
        for (Order o : orders.values()) {
            String reason = Support.delayReason(this, o);
            if (!reason.equals("NONE")) out.add(Map.of("order_id", o.id, "status", o.status, "reason", reason));
        }
        return out;
    }

    /** Counts only, no personal data: safe to show on a public page. */
    synchronized Map<String, Object> stats() {
        var byStatus = new TreeMap<String, Integer>();
        orders.values().forEach(o -> byStatus.merge(o.status, 1, Integer::sum));
        long online = riders.values().stream().filter(r -> now() - r.lastPing <= SILENT_MS).count();
        long busy = riders.values().stream().filter(r -> r.load > 0).count();
        var reasons = new TreeMap<String, Integer>();
        orders.values().forEach(o -> { String why = Support.delayReason(this, o); if (!why.equals("NONE")) reasons.merge(why, 1, Integer::sum); });
        var recent = new ArrayList<>();
        var all = new ArrayList<>(orders.values());
        for (int i = all.size() - 1; i >= 0 && recent.size() < 8; i--) {
            Order o = all.get(i);
            recent.add(Map.of("ref", o.id.substring(o.id.length() - 4), "status", o.status, "paid", o.paid,
                    "age_s", (now() - o.createdAt) / 1000, "rider", o.riderId != null, "restaurant", o.restaurantId.substring(Math.max(0, o.restaurantId.length() - 4))));
        }
        return Map.of("recent", recent, "surge", surge, "orders", orders.size(), "by_status", byStatus, "riders", riders.size(),
                "riders_online", online, "riders_busy", busy, "delay_reasons", reasons);
    }

    /** Anonymous positions for the demo map: no ids, no customer data. */
    synchronized Map<String, Object> mapData() {
        var riderDots = new ArrayList<>();
        for (Rider r : riders.values())
            if (now() - r.lastPing <= SILENT_MS && riderDots.size() < 500)
                riderDots.add(List.of(r.lat, r.lng, r.load > 0 ? 1 : 0));
        var shops = new ArrayList<>();
        restaurants.values().stream().limit(200).forEach(s -> shops.add(List.of(s.lat, s.lng)));
        var drops = new ArrayList<>();
        for (Order o : open) if (drops.size() < 500) drops.add(List.of(o.lat, o.lng));
        return Map.of("riders", riderDots, "restaurants", shops, "orders", drops);
    }

    private final Map<String, long[]> hits = new HashMap<>();
    synchronized void limit(String key, int perMinute) {
        long minute = now() / 60_000;
        long[] h = hits.computeIfAbsent(key, k -> new long[2]);
        if (h[0] != minute) { h[0] = minute; h[1] = 0; }
        if (++h[1] > perMinute) throw new ApiException(429, "rate_limited", "Too many requests, try again in a minute");
    }

    synchronized BlockingQueue<String> subscribe(String orderId, String user, String role) {
        Order o = order(orderId);
        authorize(o, user, role);
        var q = new LinkedBlockingQueue<String>(100);
        subscribers.computeIfAbsent(orderId, k -> new ArrayList<>()).add(q);
        q.offer(Json.write(view(o)));
        return q;
    }
    synchronized void unsubscribe(String orderId, BlockingQueue<String> q) {
        var list = subscribers.get(orderId);
        if (list != null) list.remove(q);
    }
    private void publish(Order o) {
        var list = subscribers.get(o.id);
        if (list == null || list.isEmpty()) return;
        String data = Json.write(view(o));
        list.forEach(q -> q.offer(data));   // never blocks; a slow client just misses updates
    }
}
