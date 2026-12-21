"""Bad input, forged requests and illegal actions. Run against a fresh server with EVAL_ENABLED=true."""
import json, time, hmac, hashlib, urllib.request
from test_lib import *

def expect(code, got, what):
    assert got[0] == code, (what, code, got)
    if code >= 400: assert set(got[1]["error"]) == {"code", "message"}, got
    print("ok ", code, what)

a, b = actors(2, 2, 2), actors(1, 1, 1)
c, c2 = a["customers"]; s, s2 = a["restaurants"]; r, r2 = a["riders"]
body = {"restaurant_id": s["id"], "items": [{"name": "x", "qty": 1, "price": 90}]}
K = {"Idempotency-Key": "sec1"}
expect(401, call("POST", "/api/orders", body), "no token")
expect(401, call("POST", "/api/orders", body, c["token"][:-3] + "abc", K), "tampered token")
expect(403, call("POST", "/api/orders", body, r["token"], K), "rider cannot order")
expect(400, call("POST", "/api/orders", body, c["token"]), "missing Idempotency-Key")
expect(400, call("POST", "/api/orders", b"{bad", c["token"], K), "broken JSON")
expect(400, call("POST", "/api/orders", b"[1]", c["token"], K), "wrong JSON type")
expect(400, call("POST", "/api/orders", {**body, "items": [{"qty": 1, "price": 0}]}, c["token"], K), "zero total")
expect(400, call("POST", "/api/orders", {**body, "restaurant_id": "res_bad"}, c["token"], K), "unknown restaurant")
st, o = call("POST", "/api/orders", body, c["token"], K); assert st == 201
expect(422, call("POST", "/api/orders", {**body, "items": [{"qty": 2, "price": 90}]}, c["token"], K), "key reused, new body")
p = f"/api/orders/{o['id']}"
expect(403, call("GET", p, token=c2["token"]), "other customer cannot read")
expect(403, call("POST", p + "/status", {"status": "CANCELLED"}, s2["token"]), "other restaurant cannot cancel")
expect(409, call("POST", p + "/status", {"status": "DELIVERED"}, s["token"]), "illegal jump")
expect(403, call("POST", f"/api/riders/{r['id']}/location", {"lat": 1, "lng": 1}, r2["token"]), "rider spoofing")
expect(400, call("POST", f"/api/riders/{r['id']}/location", {"lat": 999, "lng": 1}, r["token"]), "bad latitude")
expect(403, call("POST", "/api/support/ask", {"order_id": o["id"]}, c2["token"]), "support leaks nothing")
expect(403, call("GET", "/api/ops/delays", token=c["token"]), "ops is admin only")

def hook(event, secret=SECRET, age=0, amount=None):
    raw = json.dumps({"id": event, "type": "payment.succeeded", "data": {"order_id": o["id"], "amount": amount or o["total"]}}).encode()
    t = str(int(time.time()) - age)
    sig = hmac.new(secret.encode(), t.encode() + b"." + raw, hashlib.sha256).hexdigest()
    return call("POST", "/api/payments/webhook", raw, headers={"X-Signature": f"t={t},v1={sig}"})

expect(401, hook("e1", secret="wrong"), "forged signature")
expect(401, hook("e1", age=3600), "stale timestamp")
expect(400, hook("e1", amount=1), "wrong amount")
expect(200, hook("e1"), "real payment")
expect(409, hook("e1"), "replayed event")

call("POST", f"/api/riders/{r['id']}/location", {"lat": 28.6, "lng": 77.2}, r["token"])
for status in ("ACCEPTED", "READY"): call("POST", p + "/status", {"status": status}, s["token"])
time.sleep(1)
offers = call("GET", f"/api/riders/{r['id']}/offers", token=r["token"])[1]["offers"]
assert offers, "no offer"
stream = urllib.request.urlopen(urllib.request.Request(BASE + p + "/track", headers={"Authorization": "Bearer " + c["token"]}), timeout=10)
def event():
    while True:
        line = stream.readline()
        if line.startswith(b"data: "): return json.loads(line[6:])
assert event()["status"] == "READY"
expect(200, call("POST", f"/api/riders/{r['id']}/offers/{offers[0]['offer_id']}/accept", token=r["token"]), "accept")
assert event()["rider_id"] == r["id"]
call("POST", f"/api/riders/{r['id']}/location", {"lat": 28.601, "lng": 77.2}, r["token"])
e = event(); assert e["rider_location"]["lat"] == 28.601 and e["eta_seconds"] > 0
print("ok  tracking streams assignment, location and ETA")
for status in ("PICKED_UP", "DELIVERED"): expect(200, call("POST", p + "/status", {"status": status}, r["token"]), status)
expect(409, call("POST", p + "/status", {"status": "CANCELLED"}, s["token"]), "cancel after delivery")
expect(200, call("GET", p + "/dispatch", token=s["token"]), "dispatch history")
print("SECURITY AND TRACKING PASSED")
