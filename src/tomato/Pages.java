package tomato;

/** HTML for the demo console at /demo. */
final class Pages {
    static final String DEMO = """
<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>Tomato Live - demo console</title>
<style>
:root{color-scheme:light dark;--bg:#fff;--fg:#1a1a1a;--card:#f4f4f4;--muted:#666;--red:#d63a2f;--ok:#2a9d4a}
@media(prefers-color-scheme:dark){:root{--bg:#161616;--fg:#eee;--card:#252525;--muted:#aaa}}
body{font:16px system-ui;background:var(--bg);color:var(--fg);max-width:760px;margin:1.5rem auto;padding:0 1rem}
h1{color:var(--red);margin:.2rem 0}a{color:var(--red)}.muted{color:var(--muted);font-size:.9rem}
button{background:var(--red);color:#fff;border:0;border-radius:8px;padding:.7rem 1.2rem;font-size:1rem;cursor:pointer}
button:disabled{opacity:.5;cursor:default}
.steps{display:flex;gap:.4rem;margin:1rem 0;flex-wrap:wrap}.s{flex:1;min-width:90px;text-align:center;padding:.5rem .2rem;border-radius:8px;background:var(--card);color:var(--muted);font-size:.8rem}
.s.on{background:var(--red);color:#fff}.s.done{background:var(--ok);color:#fff}
.row{display:flex;gap:.75rem;margin:.5rem 0}.card{flex:1;background:var(--card);border-radius:10px;padding:.8rem}.n{font-size:1.6rem;font-weight:700}
canvas{width:100%;background:var(--card);border-radius:10px}
pre{background:var(--card);border-radius:10px;padding:.8rem;max-height:220px;overflow:auto;font-size:.8rem;white-space:pre-wrap}
</style>
<h1>Tomato Live</h1>
<p class=muted>Watch one order go through the real backend: payment, dispatch, rider offer, live tracking and ETA. <a href=/docs>API docs</a> - <a href=/>Dashboard</a></p>
<button id=go>Run live demo</button> <span id=err class=muted></span>
<div class=steps id=steps></div>
<div class=row><div class=card><div class=n id=eta>-</div><div class=muted>ETA</div></div><div class=card><div class=n id=st>-</div><div class=muted>status</div></div><div class=card><div class=n id=pay>-</div><div class=muted>payment</div></div></div>
<canvas id=map width=720 height=300></canvas>
<p class=muted>Red: restaurant. Amber: drop-off. Green: rider.</p>
<pre id=log></pre>
<script>
/*DEMO*/
const NL = String.fromCharCode(10);
const STEPS = ['PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED'];
function makeApi(base) {
  return async (method, path, body, token, headers) => {
    const h = Object.assign({'Content-Type': 'application/json'}, headers || {});
    if (token) h.Authorization = 'Bearer ' + token;
    const res = await fetch(base + path, {method, headers: h, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: res.status, body: await res.json().catch(() => ({}))};
  };
}
async function follow(base, orderId, token, onEvent, signal) {
  const res = await fetch(base + '/api/orders/' + orderId + '/track', {headers: {Authorization: 'Bearer ' + token}, signal});
  const reader = res.body.getReader(), dec = new TextDecoder();
  let buf = '';
  for (;;) {
    const {done, value} = await reader.read();
    if (done) return;
    buf += dec.decode(value, {stream: true});
    let i;
    while ((i = buf.indexOf((NL + NL))) >= 0) {
      const block = buf.slice(0, i); buf = buf.slice(i + 2);
      const line = block.split(NL).find(l => l.startsWith('data: '));
      if (line) onEvent(JSON.parse(line.slice(6)));
    }
  }
}
async function runDemo(api, ui, trackFn) {
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  const lerp = (a, b, t) => ({lat: a.lat + (b.lat - a.lat) * t, lng: a.lng + (b.lng - a.lng) * t});
  ui.log('Creating a customer, a restaurant and 3 riders');
  const made = await api('POST', '/api/eval/actors', {riders: 3, restaurants: 1, customers: 1, near: {lat: 28.6139, lng: 77.209}, rider_capacity: 2});
  if (made.status !== 200 && made.status !== 201) throw new Error('The demo needs EVAL_ENABLED=true on the server');
  const riders = made.body.riders, shop = made.body.restaurants[0], cust = made.body.customers[0];
  const shopPos = {lat: 28.6139, lng: 77.209}, drop = {lat: 28.6339, lng: 77.229};
  ui.points(shopPos, drop);
  const where = {};
  for (const [i, r] of riders.entries()) {
    where[r.id] = {lat: 28.6139 + 0.004 * (i + 1), lng: 77.209 - 0.003 * i};
    await api('POST', '/api/riders/' + r.id + '/location', where[r.id], r.token);
  }
  ui.log('Riders are online, pinging their location');
  const key = 'demo-' + Date.now() + '-' + Math.random();
  const order = (await api('POST', '/api/orders', {restaurant_id: shop.id, items: [{name: 'Masala dosa', qty: 2, price: 90}], drop}, cust.token, {'Idempotency-Key': key})).body;
  ui.log('Order placed: ' + order.id + ', total ' + order.total);
  trackFn(order.id, cust.token);
  await sleep(600);
  ui.log('Payment provider confirms payment');
  await api('POST', '/api/eval/pay', {order_id: order.id});
  await sleep(800);
  await api('POST', '/api/orders/' + order.id + '/status', {status: 'READY'}, shop.token);
  ui.log('Restaurant marks the food READY: dispatch looks for the nearest free rider');
  let mine = null;
  for (let t = 0; t < 40 && !mine; t++) {
    await sleep(300);
    for (const r of riders) {
      const offers = (await api('GET', '/api/riders/' + r.id + '/offers', undefined, r.token)).body.offers || [];
      const offer = offers.find(o => o.order_id === order.id);
      if (offer) { mine = {r, offer}; break; }
    }
  }
  if (!mine) throw new Error('No rider was offered the order');
  ui.log('Offer sent to the nearest rider, who accepts within 30 seconds');
  await api('POST', '/api/riders/' + mine.r.id + '/offers/' + mine.offer.offer_id + '/accept', undefined, mine.r.token);
  const ride = async (from, to, steps) => {
    for (let s = 1; s <= steps; s++) {
      const p = lerp(from, to, s / steps);
      await api('POST', '/api/riders/' + mine.r.id + '/location', p, mine.r.token);
      ui.rider(p);
      await sleep(500);
    }
  };
  await ride(where[mine.r.id], shopPos, 4);
  await api('POST', '/api/orders/' + order.id + '/status', {status: 'PICKED_UP'}, mine.r.token);
  ui.log('Rider picked up the food and heads to the customer');
  await ride(shopPos, drop, 8);
  await api('POST', '/api/orders/' + order.id + '/status', {status: 'DELIVERED'}, mine.r.token);
  ui.log('Delivered');
  await sleep(400);
  return order.id;
}
/*END*/
const $ = id => document.getElementById(id);
$('steps').innerHTML = STEPS.map(s => '<div class=s id=s-' + s + '>' + s.replace('_', ' ') + '</div>').join('');
let pts = null, riderPos = null;
function draw() {
  const c = $('map').getContext('2d'); c.clearRect(0, 0, 720, 300);
  if (!pts) return;
  const all = [pts.shop, pts.drop].concat(riderPos ? [riderPos] : []);
  const la = all.map(p => p.lat), lo = all.map(p => p.lng);
  const a0 = Math.min(...la) - 0.003, a1 = Math.max(...la) + 0.003, o0 = Math.min(...lo) - 0.003, o1 = Math.max(...lo) + 0.003;
  const X = v => 30 + (v - o0) / (o1 - o0) * 660, Y = v => 270 - (v - a0) / (a1 - a0) * 240;
  const dot = (p, col, r) => { c.fillStyle = col; c.beginPath(); c.arc(X(p.lng), Y(p.lat), r, 0, 7); c.fill(); };
  c.strokeStyle = '#999'; c.setLineDash([6, 6]); c.beginPath(); c.moveTo(X(pts.shop.lng), Y(pts.shop.lat)); c.lineTo(X(pts.drop.lng), Y(pts.drop.lat)); c.stroke(); c.setLineDash([]);
  dot(pts.shop, '#d63a2f', 9); dot(pts.drop, '#e8a100', 9);
  if (riderPos) dot(riderPos, '#2a9d4a', 7);
}
const ui = {
  log: m => { $('log').textContent += new Date().toLocaleTimeString() + '  ' + m + NL; $('log').scrollTop = 1e9; },
  points: (shop, drop) => { pts = {shop, drop}; draw(); },
  rider: p => { riderPos = p; draw(); },
  order: o => {
    $('st').textContent = o.status; $('pay').textContent = o.paid ? 'paid' : 'unpaid';
    $('eta').textContent = o.eta_seconds == null ? '-' : Math.max(1, Math.round(o.eta_seconds / 60)) + ' min';
    const at = STEPS.indexOf(o.status);
    STEPS.forEach((s, i) => { $('s-' + s).className = 's' + (i < at || o.status === 'DELIVERED' ? ' done' : i === at ? ' on' : ''); });
    if (o.rider_location) ui.rider(o.rider_location);
  }
};
$('go').onclick = async () => {
  $('go').disabled = true; $('err').textContent = ''; $('log').textContent = ''; riderPos = null;
  const api = makeApi('');
  try {
    await runDemo(api, ui, (id, token) => follow('', id, token, ui.order).catch(() => {}));
  } catch (e) { $('err').textContent = e.message; }
  $('go').disabled = false;
};
</script>
""";
}
