"""Contract details: auto-accept after payment, alternate field names, docs, ETA. Fresh server, EVAL_ENABLED=true."""
import json
import urllib.request
from test_lib import *

a = actors(1, 1, 1); c, s, r = a["customers"][0], a["restaurants"][0], a["riders"][0]
alt = {"restaurantId": s["id"], "items": [{"name": "x", "quantity": 2, "unit_price": 50}], "delivery_location": {"latitude": 28.61, "longitude": 77.21}}
st, o = call("POST", "/api/orders", alt, c["token"], {"Idempotency-Key": "alt1"})
assert st == 201 and o["total"] == 100 and o["status"] == "PLACED", o
assert call("POST", f"/api/orders/{o['id']}/status", {"status": "accepted"}, s["token"])[0] == 409   # unpaid: refused
assert pay(o, "ev-alt")[0] == 200
st, o2 = call("GET", f"/api/orders/{o['id']}", token=c["token"])
assert o2["status"] == "ACCEPTED" and o2["paid"], o2
assert call("POST", f"/api/orders/{o['id']}/status", {"status": "ACCEPTED"}, s["token"])[0] == 200   # restaurant confirm is harmless
assert call("POST", f"/api/orders/{o['id']}/status", {"status": "READY"}, s["token"])[0] == 200
assert call("POST", f"/api/riders/{r['id']}/location", {"latitude": 28.6, "longitude": 77.2}, r["token"])[0] == 200
import time; time.sleep(1)
offers = call("GET", f"/api/riders/{r['id']}/offers", token=r["token"])[1]["offers"]
assert len(offers) == 1 and offers[0]["order_id"] == o["id"], offers   # worker woke up for the READY order
assert call("POST", f"/api/riders/{r['id']}/offers/{offers[0]['offer_id']}/accept", token=r["token"])[0] == 200
eta = call("GET", f"/api/orders/{o['id']}", token=c["token"])[1]["eta_seconds"]
assert 0 < eta < 3600, eta
ask = lambda q: call("POST", "/api/support/ask", {"order_id": o["id"], "question": q}, c["token"])[1]
a1, a2 = ask("Where is my order?")["answer"], ask("Why is it late?")["answer"]
assert "READY" in a1 and "Estimated arrival" in a1, a1
assert "No delay is detected" in a2 or "running late because" in a2, a2
assert a1 != a2
html = urllib.request.urlopen(urllib.request.Request(BASE + "/docs", headers={"Accept": "text/html"})).read()
assert b"swagger" in html.lower()
assert json.load(urllib.request.urlopen(BASE + "/docs"))["openapi"].startswith("3")
print("CONTRACT TESTS PASSED")
