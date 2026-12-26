package tomato;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

public final class Main {
    static final Core core = new Core();
    static final Map<String, String[]> users = new ConcurrentHashMap<>();   // email -> {id, role, salt, hash}
    static final String WEBHOOK = env("WEBHOOK_SECRET", null);
    static final boolean EVAL = env("EVAL_ENABLED", "false").equals("true");
    static final Auth auth = new Auth(env("JWT_SECRET", null));

    static String env(String name, String fallback) {
        String v = System.getenv(name);
        if (v != null && !v.isBlank()) return v;
        if (fallback == null) throw new IllegalStateException("Set environment variable " + name);
        return fallback;
    }

    public static void main(String[] args) throws IOException {
        Store.start(core, users);
        String admin = System.getenv("ADMIN_PASSWORD");
        if (admin != null && !admin.isBlank()) setUser("admin@tomato.local", admin, "admin", "adm_1");
        String demo = System.getenv("DEMO_PASSWORD");   // test logins; the password follows the setting on every start
        if (demo != null && !demo.isBlank()) {
            setUser("customer@demo.local", demo, "customer", "cus_de");
            setUser("restaurant@demo.local", demo, "restaurant", "res_de");
            setUser("rider@demo.local", demo, "rider", "rid_de");
            if (!core.restaurants.containsKey("res_de")) core.addRestaurant("res_de", 28.6139, 77.2090);
            if (!core.riders.containsKey("rid_de")) core.addRider("rid_de", 2);
        }
        Thread.ofPlatform().name("dispatch-worker").daemon().start(() -> {   // wakes at once for a new READY order, else every 300 ms for expiries
            while (true) {
                try { core.wake.poll(300, TimeUnit.MILLISECONDS); core.dispatch(); }
                catch (InterruptedException e) { return; }
                catch (Exception e) { e.printStackTrace(); }
            }
        });
        var server = HttpServer.create(new InetSocketAddress(Integer.parseInt(env("PORT", "8080"))), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", Main::handle);
        server.start();
        System.out.println("Listening on " + server.getAddress().getPort());
    }

    static void handle(HttpExchange x) throws IOException {
        try {
            route(x);
        } catch (ApiException e) {
            error(x, e.status, e.code, e.getMessage());
        } catch (IllegalArgumentException | ClassCastException | NullPointerException | IndexOutOfBoundsException e) {
            error(x, 400, "validation_error", "Invalid request");
        } catch (Exception e) {
            e.printStackTrace();
            error(x, 500, "internal_error", "Something went wrong");
        }
    }

    static void error(HttpExchange x, int status, String code, String message) throws IOException {
        send(x, status, Map.of("error", Map.of("code", code, "message", message)));
    }
    static void send(HttpExchange x, int status, Object body) throws IOException {
        byte[] out = Json.write(body).getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(status, out.length);
        try (var os = x.getResponseBody()) { os.write(out); }
    }

    static String text(Map<?, ?> m, String key) {
        if (m.get(key) instanceof String s && !s.isBlank() && s.length() <= 200) return s;
        throw new ApiException(400, "validation_error", key + " is required");
    }
    static double num(Map<?, ?> m, String key, double min, double max) {
        if (m.get(key) instanceof Number n && n.doubleValue() >= min && n.doubleValue() <= max) return n.doubleValue();
        throw new ApiException(400, "validation_error", key + " must be a number from " + min + " to " + max);
    }
    static Object any(Map<?, ?> m, String... keys) { for (String k : keys) if (m.get(k) != null) return m.get(k); return null; }
    static Map<?, ?> place(Map<?, ?> m, String... keys) {
        for (String k : keys) if (m.get(k) instanceof Map<?, ?> p) return p;
        return null;
    }
    /** lat/lng under any common name. */
    static double lat(Map<?, ?> m) { return num(Map.of("v", Objects.requireNonNull(any(m, "lat", "latitude"))), "v", -90, 90); }
    static double lng(Map<?, ?> m) { return num(Map.of("v", Objects.requireNonNull(any(m, "lng", "lon", "long", "longitude"))), "v", -180, 180); }
    static Map<?, ?> object(String raw) { return (Map<?, ?>) Json.parse(raw.isBlank() ? "{}" : raw); }

    static String[] user(HttpExchange x, String... roles) {
        String h = x.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Bearer ")) throw new ApiException(401, "unauthorized", "Bearer token required");
        String[] u = auth.verify(h.substring(7));
        if (roles.length > 0 && !u[1].equals("admin") && !Arrays.asList(roles).contains(u[1])) throw Core.forbidden();
        return u;
    }
    static void self(HttpExchange x, String riderId) {
        var u = user(x, "rider");
        if (!u[1].equals("admin") && !u[0].equals(riderId)) throw Core.forbidden();
    }

    /** Creates the user, or resets the password of a fixed account (admin, demo). */
    static void setUser(String email, String password, String role, String id) {
        users.remove(email);
        createUser(email, password, role, id);
    }

    /** Waits for queued database writes, outside any lock. */
    static void committed() { if (core.store != null) core.store.awaitCommitted(); }

    static void createUser(String email, String password, String role, String id) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        String[] row = {id, role, Base64.getEncoder().encodeToString(salt), Auth.hashPassword(password, salt)};
        if (users.putIfAbsent(email, row) != null) throw Core.conflict("email_taken", "Email already registered");
        if (core.store != null) core.store.user(email, row);
    }

    static void route(HttpExchange x) throws Exception {
        String method = x.getRequestMethod(), path = x.getRequestURI().getPath();
        String[] p = path.substring(1).split("/");
        byte[] bytes = x.getRequestBody().readNBytes(65_537);
        if (bytes.length > 65_536) throw new ApiException(413, "too_large", "Body too large");
        String raw = new String(bytes, StandardCharsets.UTF_8);
        String r = method + " " + path.replaceAll("/(ord|rid|off)_[0-9a-f]+", "/:id");

        switch (r) {
            case "GET /api/ops/delays" -> { user(x, "admin"); send(x, 200, Map.of("delays", core.delays())); }
            case "GET /api/public/map" -> send(x, 200, core.mapData());
            case "GET /api/public/stats" -> send(x, 200, core.stats());
            case "GET /" -> page(x);
            case "GET /health" -> send(x, 200, Map.of("ok", true));
            case "GET /openapi.json" -> docs(x);
            case "GET /docs" -> {
                if (String.valueOf(x.getRequestHeaders().getFirst("Accept")).contains("text/html")) page(x, SWAGGER); else docs(x);
            }
            case "POST /api/auth/register" -> register(x, object(raw));
            case "POST /api/auth/login" -> {
                var b = object(raw);
                core.limit("login:" + text(b, "email"), 10);
                String[] row = users.get(text(b, "email"));
                String password = text(b, "password");
                if (row == null || !MessageDigest.isEqual(row[3].getBytes(),
                        Auth.hashPassword(password, Base64.getDecoder().decode(row[2])).getBytes()))
                    throw new ApiException(401, "unauthorized", "Wrong email or password");
                send(x, 200, Map.of("id", row[0], "token", auth.token(row[0], row[1])));
            }
            case "POST /api/eval/actors" -> actors(x, object(raw));
            case "POST /api/orders" -> createOrder(x, raw);
            case "GET /api/orders/:id" -> {
                var u = user(x);
                send(x, 200, core.get(p[2], u[0], u[1]));
            }
            case "POST /api/orders/:id/status" -> {
                var u = user(x);
                send(x, 200, core.transition(p[2], text(object(raw), "status").toUpperCase(), u[0], u[1]));
            }
            case "GET /api/orders/:id/dispatch" -> {
                var u = user(x, "restaurant");
                send(x, 200, Map.of("events", core.history(p[2], u[0], u[1])));
            }
            case "GET /api/orders/:id/track" -> track(x, p[2]);
            case "POST /api/riders/:id/location" -> {
                self(x, p[2]);
                var b = object(raw);
                core.ping(p[2], lat(b), lng(b));
                send(x, 200, Map.of("ok", true));
            }
            case "GET /api/riders/:id/offers" -> { self(x, p[2]); send(x, 200, Map.of("offers", core.pendingOffers(p[2]))); }
            case "POST /api/riders/:id/offers/:id/accept" -> { self(x, p[2]); send(x, 200, core.accept(p[2], p[4])); }
            case "POST /api/payments/webhook" -> webhook(x, raw);
            case "POST /api/support/ask" -> {
                var u = user(x, "customer");
                core.limit("support:" + u[0], 60);
                send(x, 200, Llm.ask(core, object(raw), u[0], u[1]));
            }
            default -> throw new ApiException(404, "not_found", "No such route");
        }
    }

    static void register(HttpExchange x, Map<?, ?> b) throws IOException {
        String role = text(b, "role"), password = text(b, "password");
        if (!Set.of("customer", "restaurant", "rider").contains(role) || password.length() < 8)
            throw new ApiException(400, "validation_error", "Bad role, or password under 8 characters");
        boolean shop = role.equals("restaurant");
        double lat = shop ? num(b, "lat", -90, 90) : 0, lng = shop ? num(b, "lng", -180, 180) : 0;
        String id = Core.id(role.equals("rider") ? "rid" : shop ? "res" : "cus");
        createUser(text(b, "email"), password, role, id);
        if (role.equals("rider")) core.addRider(id, 2);
        if (shop) core.addRestaurant(id, lat, lng);
        committed();
        send(x, 201, Map.of("id", id, "token", auth.token(id, role)));
    }

    static void createOrder(HttpExchange x, String raw) throws IOException {
        var u = user(x, "customer");
        String key = x.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null || key.isBlank()) throw new ApiException(400, "validation_error", "Idempotency-Key header required");
        var b = object(raw);
        String restaurantId = text(Map.of("restaurant_id", String.valueOf(any(b, "restaurant_id", "restaurantId"))), "restaurant_id");
        double total = 0;
        var items = (List<?>) b.get("items");
        boolean priced = items != null && !items.isEmpty() && items.stream().allMatch(i -> any((Map<?, ?>) i, "price", "unit_price", "unitPrice") != null);
        if (!priced) total = num(Map.of("t", Objects.requireNonNull(any(b, "total", "amount"))), "t", 0.01, 1e6);
        else for (Object i : items) {
            var item = (Map<?, ?>) i;
            Object price = any(item, "price", "unit_price", "unitPrice"), qty = any(item, "qty", "quantity");
            total += num(Map.of("p", price), "p", 0, 1e5) * (qty == null ? 1 : num(Map.of("q", qty), "q", 1, 100));
        }
        if (total < 0.01) throw new ApiException(400, "validation_error", "total must be above 0");
        var drop = place(b, "drop", "delivery_location", "dropoff", "delivery", "location", "customer_location", "destination");
        var at = core.restaurants.get(restaurantId);
        double lat = drop != null ? lat(drop) : at == null ? 0 : at.lat;
        double lng = drop != null ? lng(drop) : at == null ? 0 : at.lng;
        var created = core.create(u[0], key, Base64.getEncoder().encodeToString(Auth.hmac("body", raw)),
                restaurantId, Math.round(total * 100) / 100.0, lat, lng);
        committed();
        send(x, 201, created);
    }

    static void actors(HttpExchange x, Map<?, ?> b) throws IOException {
        if (!EVAL) throw new ApiException(404, "not_found", "No such route");
        var near = (Map<?, ?>) b.get("near");
        double lat = num(near, "lat", -90, 90), lng = num(near, "lng", -180, 180);
        int cap = b.containsKey("rider_capacity") ? (int) num(b, "rider_capacity", 1, 10) : 2;
        var out = new LinkedHashMap<String, Object>();
        for (String role : new String[] {"rider", "restaurant", "customer"}) {
            var list = new ArrayList<>();
            for (int i = (int) num(b, role + "s", 0, 1000); i > 0; i--) {
                String id = Core.id(role.equals("rider") ? "rid" : role.equals("restaurant") ? "res" : "cus");
                var m = new LinkedHashMap<String, Object>(Map.of("id", id, "token", auth.token(id, role)));
                if (role.equals("rider")) { core.addRider(id, cap); m.put("capacity", cap); }
                if (role.equals("restaurant")) core.addRestaurant(id, lat, lng);
                list.add(m);
            }
            out.put(role + "s", list);
        }
        send(x, 201, out);
    }

    static void webhook(HttpExchange x, String raw) throws IOException {
        var bad = new ApiException(401, "bad_signature", "Invalid or stale signature");
        var match = java.util.regex.Pattern.compile("t=(\\d{1,12}),v1=([0-9a-f]{64})")
                .matcher(String.valueOf(x.getRequestHeaders().getFirst("X-Signature")));
        if (!match.matches() || Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(match.group(1))) > 300) throw bad;
        byte[] expected = Auth.hmac(WEBHOOK, match.group(1) + "." + raw);
        if (!MessageDigest.isEqual(expected, HexFormat.of().parseHex(match.group(2)))) throw bad;
        var b = object(raw);
        if (!"payment.succeeded".equals(b.get("type"))) throw new ApiException(400, "validation_error", "Unsupported event type");
        var d = (Map<?, ?>) b.get("data");
        var paid = core.pay(text(b, "id"), text(d, "order_id"), num(d, "amount", 0, 1e9));
        committed();
        send(x, 200, paid);
    }

    static void track(HttpExchange x, String orderId) throws Exception {
        var u = user(x);
        var queue = core.subscribe(orderId, u[0], u[1]);
        try {
            x.getResponseHeaders().set("Content-Type", "text/event-stream");
            x.getResponseHeaders().set("Cache-Control", "no-cache");
            x.sendResponseHeaders(200, 0);
            var os = x.getResponseBody();
            while (true) {
                String data = queue.poll(15, TimeUnit.SECONDS);
                os.write((data == null ? ": ping\n\n" : "event: update\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (IOException disconnected) {
            x.close();
        } finally {
            core.unsubscribe(orderId, queue);
        }
    }

    static void docs(HttpExchange x) throws IOException {
        var paths = new LinkedHashMap<String, Map<String, Object>>();
        String[][] routes = {   // method, path, body example, needs token
            {"post", "/api/auth/register", "{\"email\":\"a@b.co\",\"password\":\"secret123\",\"role\":\"customer\"}", ""},
            {"post", "/api/auth/login", "{\"email\":\"a@b.co\",\"password\":\"secret123\"}", ""},
            {"post", "/api/orders", "{\"restaurant_id\":\"res_de\",\"items\":[{\"name\":\"dosa\",\"qty\":1,\"price\":90}]}", "y"},
            {"get", "/api/orders/{id}", "", "y"}, {"get", "/api/orders/{id}/track", "", "y"},
            {"post", "/api/orders/{id}/status", "{\"status\":\"ACCEPTED\"}", "y"},
            {"post", "/api/riders/{id}/location", "{\"lat\":28.61,\"lng\":77.2}", "y"},
            {"get", "/api/riders/{id}/offers", "", "y"}, {"post", "/api/riders/{id}/offers/{offerId}/accept", "", "y"},
            {"post", "/api/payments/webhook", "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"ord_x\",\"amount\":90}}", ""},
            {"post", "/api/support/ask", "{\"order_id\":\"ord_x\",\"question\":\"Where is my order?\"}", "y"},
            {"get", "/api/ops/delays", "", "y"}, {"get", "/api/orders/{id}/dispatch", "", "y"},
            {"post", "/api/eval/actors", "{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":28.61,\"lng\":77.2},\"rider_capacity\":2}", ""}};
        for (String[] r : routes) {
            var op = new LinkedHashMap<String, Object>();
            var params = new ArrayList<>();
            for (var m = java.util.regex.Pattern.compile("\\{(\\w+)}").matcher(r[1]); m.find(); )
                params.add(Map.of("name", m.group(1), "in", "path", "required", true, "schema", Map.of("type", "string")));
            if (r[1].equals("/api/orders") || r[1].endsWith("webhook"))
                params.add(Map.of("name", r[1].endsWith("webhook") ? "X-Signature" : "Idempotency-Key", "in", "header", "required", true, "schema", Map.of("type", "string")));
            op.put("parameters", params);
            if (!r[2].isEmpty()) op.put("requestBody", Map.of("content", Map.of("application/json", Map.of("example", Json.parse(r[2])))));
            if (!r[3].isEmpty()) op.put("security", List.of(Map.of("bearer", List.of())));
            op.put("responses", Map.of("2XX", Map.of("description", "Success"), "4XX", Map.of("description", "{error:{code,message}}")));
            paths.computeIfAbsent(r[1], k -> new LinkedHashMap<>()).put(r[0], op);
        }
        send(x, 200, Map.of("openapi", "3.0.3", "info", Map.of("title", "Tomato Live", "version", "0.2"), "paths", paths,
                "components", Map.of("securitySchemes", Map.of("bearer", Map.of("type", "http", "scheme", "bearer")))));
    }

    static void page(HttpExchange x) throws IOException { page(x, PAGE); }
    static void page(HttpExchange x, String html) throws IOException {
        byte[] out = html.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        x.sendResponseHeaders(200, out.length);
        try (var os = x.getResponseBody()) { os.write(out); }
    }

    static final String PAGE = """
<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>Tomato Live - dispatch and tracking</title>
<style>
:root{color-scheme:light dark;--bg:#fafafa;--fg:#1a1a1a;--card:#fff;--line:#e5e5e5;--muted:#6b6b6b;--red:#d63a2f;--ok:#2a9d4a;--warn:#e8a100;--blue:#4a7fd6}
@media(prefers-color-scheme:dark){:root{--bg:#121212;--fg:#eee;--card:#1e1e1e;--line:#333;--muted:#aaa}}
*{box-sizing:border-box}body{font:16px/1.5 system-ui,sans-serif;background:var(--bg);color:var(--fg);margin:0}
main{max-width:900px;margin:0 auto;padding:1.2rem 1rem 3rem}
header{display:flex;align-items:center;gap:.8rem;flex-wrap:wrap;margin-bottom:.4rem}
h1{color:var(--red);margin:0;font-size:1.6rem}h2{font-size:1.05rem;margin:1.6rem 0 .6rem}
.live{display:flex;align-items:center;gap:.4rem;color:var(--muted);font-size:.85rem}.dot{width:.6rem;height:.6rem;border-radius:50%;background:var(--muted)}.dot.on{background:var(--ok)}
.links a{margin-right:.8rem}a{color:var(--red);text-decoration:none}a:hover{text-decoration:underline}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(140px,1fr));gap:.7rem}
.card{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:.9rem 1rem}.n{font-size:1.9rem;font-weight:700;line-height:1.1}.l{color:var(--muted);font-size:.82rem}
.surge{border-color:var(--warn);background:rgba(232,161,0,.12)}
canvas{width:100%;height:auto;background:var(--card);border:1px solid var(--line);border-radius:12px}
.legend{display:flex;gap:1rem;flex-wrap:wrap;color:var(--muted);font-size:.82rem;margin-top:.4rem}.legend i{display:inline-block;width:.7rem;height:.7rem;border-radius:50%;margin-right:.3rem}
table{width:100%;border-collapse:collapse;background:var(--card);border:1px solid var(--line);border-radius:12px;overflow:hidden;font-size:.92rem}
th,td{text-align:left;padding:.5rem .8rem;border-bottom:1px solid var(--line)}th{color:var(--muted);font-weight:600;font-size:.8rem}tr:last-child td{border-bottom:0}
.chip{display:inline-block;padding:.1rem .6rem;border-radius:99px;font-size:.78rem;background:var(--line)}.chip.DELIVERED{background:var(--ok);color:#fff}.chip.READY,.chip.PICKED_UP{background:var(--blue);color:#fff}.chip.CANCELLED{background:var(--red);color:#fff}
.steps{display:grid;grid-template-columns:repeat(auto-fit,minmax(190px,1fr));gap:.7rem}.steps b{color:var(--red)}
.empty{color:var(--muted);padding:.8rem}
</style>
<main>
<header><h1>Tomato Live</h1><span class=live><span class=dot id=dot></span><span id=upd>connecting</span></span></header>
<div class=links><a href=/docs>API docs</a><a href=/openapi.json>OpenAPI JSON</a><a href=/health>Health</a></div>
<p class=l>Backend for order dispatch and live tracking: payments, nearest-rider offers, tracking and ETA. This page shows live counts only, with no personal data.</p>
<div class=grid id=g></div>
<h2>Live map</h2>
<canvas id=m width=860 height=340></canvas>
<div class=legend><span><i style=background:#d63a2f></i>restaurant</span><span><i style=background:#e8a100></i>order waiting for a rider</span><span><i style=background:#4a7fd6></i>free rider</span><span><i style=background:#2a9d4a></i>rider carrying an order</span></div>
<h2>Recent orders</h2>
<table><thead><tr><th>Order</th><th>Status</th><th>Payment</th><th>Rider</th><th>Age</th></tr></thead><tbody id=t></tbody></table>
<div id=te class=empty hidden>No orders yet. They appear here as soon as one is placed.</div>
<h2>Why orders are late</h2>
<div class=grid id=d></div>
<h2>How an order moves</h2>
<div class=steps>
<div class=card><b>1. Place and pay.</b><div class=l>The order is created once per Idempotency-Key. A signed payment webhook accepts it.</div></div>
<div class=card><b>2. Dispatch.</b><div class=l>When the food is READY, the nearest free rider gets an offer and has 30 seconds to accept.</div></div>
<div class=card><b>3. Safe by design.</b><div class=l>One live offer per order and rider capacity are enforced under one lock and by a database index.</div></div>
<div class=card><b>4. Track.</b><div class=l>Customers stream rider location, status and ETA over SSE.</div></div>
</div>
</main>
<script>
const $=id=>document.getElementById(id);
const card=(n,l,cls)=>'<div class="card '+(cls||'')+'"><div class=n>'+n+'</div><div class=l>'+l+'</div></div>';
const age=s=>s<90?s+' s':s<5400?Math.round(s/60)+' min':Math.round(s/3600)+' h';
const WHY={PAYMENT_PENDING:'payment pending',RESTAURANT_SLOW:'restaurant slow',NO_RIDER_AVAILABLE:'no rider available',RIDER_OFFLINE:'rider offline',TRANSIT_DELAY:'slow delivery'};
async function stats(){
  const r=await (await fetch('/api/public/stats')).json();
  $('g').innerHTML=(r.surge?card('SURGE','more waiting orders than free riders','surge'):'')+card(r.orders,'orders')+card(r.riders_online+' / '+r.riders,'riders online')+card(r.riders_busy,'riders carrying')+card(r.by_status.DELIVERED||0,'delivered');
  $('t').innerHTML=r.recent.map(o=>'<tr><td>#'+o.ref+'</td><td><span class="chip '+o.status+'">'+o.status.replace('_',' ')+'</span></td><td>'+(o.paid?'paid':'unpaid')+'</td><td>'+(o.rider?'assigned':'-')+'</td><td>'+age(o.age_s)+'</td></tr>').join('');
  $('te').hidden=r.recent.length>0;
  const why=Object.entries(r.delay_reasons);
  $('d').innerHTML=why.length?why.map(([k,v])=>card(v,WHY[k]||k)).join(''):'<div class=empty>No delayed orders right now.</div>';
}
async function map(){
  const r=await (await fetch('/api/public/map')).json();
  const c=$('m').getContext('2d');c.clearRect(0,0,860,340);
  const pts=[...r.riders,...r.restaurants,...r.orders];
  if(!pts.length){c.fillStyle='#888';c.font='16px system-ui';c.fillText('No riders online yet',30,40);return}
  const la=pts.map(p=>p[0]),lo=pts.map(p=>p[1]),a0=Math.min(...la),a1=Math.max(...la),o0=Math.min(...lo),o1=Math.max(...lo);
  const X=v=>30+(o1==o0?.5:(v-o0)/(o1-o0))*800,Y=v=>310-(a1==a0?.5:(v-a0)/(a1-a0))*280;
  const dot=(p,col,sz)=>{c.fillStyle=col;c.beginPath();c.arc(X(p[1]),Y(p[0]),sz,0,7);c.fill()};
  r.orders.forEach(p=>dot(p,'#e8a100',5));r.restaurants.forEach(p=>dot(p,'#d63a2f',8));r.riders.forEach(p=>dot(p,p[2]?'#2a9d4a':'#4a7fd6',5));
}
async function tick(){
  try{await Promise.all([stats(),map()]);$('dot').className='dot on';$('upd').textContent='live, updated '+new Date().toLocaleTimeString()}
  catch(e){$('dot').className='dot';$('upd').textContent='cannot reach the server, retrying'}
}
tick();setInterval(tick,2000);
</script>
""";

    static final String SWAGGER = """
<!doctype html><meta charset=utf-8><title>Tomato Live API</title>
<link rel=stylesheet href="https://cdn.jsdelivr.net/npm/swagger-ui-dist@5.17.14/swagger-ui.css">
<div id=ui></div>
<script src="https://cdn.jsdelivr.net/npm/swagger-ui-dist@5.17.14/swagger-ui-bundle.js"></script>
<script>SwaggerUIBundle({url:'/openapi.json',dom_id:'#ui'})</script>
""";
}
