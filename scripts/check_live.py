"""Checks a deployed server end to end. Usage: python3 scripts/check_live.py https://your-app.onrender.com
Needs EVAL_ENABLED=true and WEBHOOK_SECRET=whsec_aiopen_r2_test on the server. Leaves a few test orders behind."""
import sys, time, json, urllib.request
import test_lib as t
t.BASE = sys.argv[1].rstrip("/")
ok = lambda cond, msg: (print(("PASS " if cond else "FAIL ") + msg), cond)[1]
results = []
def get(path):
    with urllib.request.urlopen(t.BASE + path, timeout=60) as r: return r.status, r.read()
results.append(ok(get("/health")[0] == 200, "/health"))
results.append(ok(get("/openapi.json")[0] == 200, "/openapi.json"))
results.append(ok(json.loads(get("/api/public/stats")[1]).get("orders") is not None, "dashboard stats"))
a = t.actors(2, 1, 1)
results.append(ok("riders" in a and len(a["riders"]) == 2, "eval actors hook (needs EVAL_ENABLED=true)"))
if not results[-1]: sys.exit("Cannot continue without the eval hook")
for r in a["riders"]: t.call("POST", f"/api/riders/{r['id']}/location", {"lat": 28.6, "lng": 77.2}, r["token"])
oid = t.ready_order(a, 0, "live-" + str(time.time()))
results.append(ok(True, "order created, paid by signed webhook, accepted and READY"))
time.sleep(2)
found = None
for r in a["riders"]:
    for f in t.call("GET", f"/api/riders/{r['id']}/offers", token=r["token"])[1]["offers"]:
        if f["order_id"] == oid: found = (r, f)
results.append(ok(found is not None, "dispatch offered the order to a rider"))
if found:
    r, f = found
    results.append(ok(t.call("POST", f"/api/riders/{r['id']}/offers/{f['offer_id']}/accept", token=r["token"])[0] == 200, "rider accepted"))
    for s in ("PICKED_UP", "DELIVERED"):
        results.append(ok(t.call("POST", f"/api/orders/{oid}/status", {"status": s}, r["token"])[0] == 200, s))
    st, o = t.call("GET", f"/api/orders/{oid}", token=a["customers"][0]["token"])
    results.append(ok(o["status"] == "DELIVERED", "customer sees DELIVERED"))
results.append(ok(t.call("POST", "/api/payments/webhook", b"{}", headers={"X-Signature": "t=1,v1=" + "0" * 64})[0] == 401, "forged webhook rejected"))
print("ALL CHECKS PASSED" if all(results) else "SOME CHECKS FAILED")
