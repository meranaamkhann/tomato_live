"""N orders and 100 moving riders. Run: python3 scripts/simulate.py [base_url]"""
import random, sys, threading, time
import test_lib as t

if len(sys.argv) > 1: t.BASE = sys.argv[1]
a = t.actors(100, 10, 50)
pos = {r["id"]: [28.6 + random.uniform(-.02, .02), 77.2 + random.uniform(-.02, .02)] for r in a["riders"]}
stop, done = threading.Event(), set()

def drive(r):
    while not stop.is_set():
        p = pos[r["id"]]
        p[0] += random.uniform(-.0005, .0005); p[1] += random.uniform(-.0005, .0005)
        t.call("POST", f"/api/riders/{r['id']}/location", {"lat": p[0], "lng": p[1]}, r["token"])
        for f in t.call("GET", f"/api/riders/{r['id']}/offers", token=r["token"])[1]["offers"]:
            if t.call("POST", f"/api/riders/{r['id']}/offers/{f['offer_id']}/accept", token=r["token"])[0] == 200:
                for s in ("PICKED_UP", "DELIVERED"):
                    t.call("POST", f"/api/orders/{f['order_id']}/status", {"status": s}, r["token"])
                done.add(f["order_id"])
        stop.wait(5)

for r in a["riders"]: threading.Thread(target=drive, args=(r,), daemon=True).start()
start = time.time()
mine = set()
N = int(sys.argv[2]) if len(sys.argv) > 2 else 200
from concurrent.futures import ThreadPoolExecutor
with ThreadPoolExecutor(25) as pool:
    mine.update(pool.map(lambda i: t.ready_order(a, i, f"sim{start}-{i}"), range(N)))
print(f"{N} orders created and READY in {time.time() - start:.0f}s")
while not mine <= done and time.time() - start < 300: time.sleep(1)
stop.set()
print(f"delivered {len(mine & done)}/{N} in {time.time() - start:.0f}s")
