// Renders docs/cover.png (exactly 1600x1200) and docs/hot-account-chart.png from bench/out/headline.json,
// which bench/report.mjs derives from the raw benchmark output. No number here is typed by hand.
// Usage: cd docs/media && npm install && node render.mjs
import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const h = JSON.parse(readFileSync(join(root, 'bench', 'out', 'headline.json'), 'utf8'));
const n = (v, d = 0) => Number(v).toLocaleString('en-US', { minimumFractionDigits: d, maximumFractionDigits: d });

const shardCounts = Object.keys(h.hot).map(Number).sort((a, b) => a - b);
const maxShards = shardCounts.at(-1);
const hot1 = h.hot[1];
const hotN = h.hot[maxShards];
const lo = h.locking;
const crashApp = h.crash.app;
const crashPg = h.crash.postgres;
const ds = h.asof.dataset;
const heavyWithout = h.asof['heavy-without'].p50.median;
const heavyWith = h.asof['heavy-with'].p50.median;

const tiles = [
  {
    kicker: `Hot account: one merchant, ${h.hotSetup.users} concurrent users`,
    big: `${n(hot1.tps.median, 1)} → ${n(hotN.tps.median, 1)}`,
    unit: 'transfers/s',
    detail: `1 balance row → ${maxShards} balance shards (${n(hotN.speedup, 1)}x); p99 ${n(hot1.p99.median)} ms → ${n(hotN.p99.median)} ms`,
  },
  {
    kicker: `Contention: ${h.lockingSetup.users} users, transfers among ${h.lockingSetup.accounts} accounts`,
    big: `${n(lo.PESSIMISTIC_ORDERED.deadlocks.median)} vs ${n(lo.PESSIMISTIC_UNORDERED.deadlocks.median)}`,
    unit: 'deadlocks',
    detail: `ordered row locks vs request order: ${n(lo.PESSIMISTIC_ORDERED.tps.median, 1)} vs ${n(lo.PESSIMISTIC_UNORDERED.tps.median, 1)} transfers/s, ${n(lo.PESSIMISTIC_ORDERED.committedPct.median)}% vs ${n(lo.PESSIMISTIC_UNORDERED.committedPct.median)}% of requests committed; optimistic + retry: ${n(lo.OPTIMISTIC.committedPct.median)}%`,
  },
  {
    kicker: `Balance as-of on ${n(ds.postings / 1e6, 0)}M postings`,
    big: `${n(heavyWithout, 2)} → ${n(heavyWith, 2)}`,
    unit: 'ms p50',
    detail: `account with ${n(ds.heavyAccountPostings)} postings: full sum vs daily snapshot + delta`,
  },
  {
    kicker: 'SIGKILL mid-load (app, then PostgreSQL)',
    big: `${n(crashApp.resolve.acknowledgedButMissing)} / ${n(crashPg.resolve.acknowledgedButMissing)}`,
    unit: 'acknowledged transfers lost',
    detail: `transfers committed = keys that ended in a transfer: app ${n(crashApp.transfersCommittedDuringTest)} = ${n(crashApp.resolve.keysEndingInATransfer)}, PostgreSQL ${n(crashPg.transfersCommittedDuringTest)} = ${n(crashPg.resolve.keysEndingInATransfer)}; reconciliation ${crashApp.checks.reconciliationStatus} / ${crashPg.checks.reconciliationStatus}`,
  },
];

const coverHtml = `<!doctype html><html><head><meta charset="utf-8"><style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body { width: 1600px; height: 1200px; font-family: "Segoe UI", Inter, Arial, sans-serif; background: #0d1520; color: #e9eef4; }
  .page { width: 1600px; height: 1200px; padding: 72px 84px 56px; display: flex; flex-direction: column; }
  h1 { font-size: 62px; line-height: 1.08; font-weight: 700; letter-spacing: -1px; }
  h1 span { color: #7cb7ff; }
  .sub { margin-top: 18px; font-size: 25px; color: #9fb0c2; }
  .grid { margin-top: 56px; display: grid; grid-template-columns: 1fr 1fr; gap: 22px; }
  .tile { background: #152231; border: 1px solid #253a50; border-radius: 16px; padding: 28px 32px; height: 262px; display: flex; flex-direction: column; }
  .kicker { font-size: 21px; color: #9fb0c2; font-weight: 600; }
  .big { margin-top: 14px; font-size: 64px; font-weight: 700; color: #ffffff; line-height: 1; white-space: nowrap; }
  .unit { font-size: 26px; font-weight: 600; color: #7cb7ff; margin-left: 10px; }
  .detail { margin-top: auto; font-size: 19px; color: #c3cfdb; line-height: 1.35; }
  .arch { margin-top: 56px; display: flex; align-items: center; gap: 14px; font-size: 19px; }
  .box { border: 1.5px solid #3b5878; border-radius: 10px; padding: 12px 16px; background: #111c29; color: #dbe5ef; line-height: 1.3; }
  .box b { color: #ffffff; }
  .mods { display: grid; grid-template-columns: repeat(5, auto); gap: 8px; }
  .mod { border: 1px solid #2f4f72; border-radius: 8px; padding: 6px 10px; background: #18324f; font-size: 17px; }
  .arrow { color: #6f86a0; font-size: 28px; }
  .foot { margin-top: auto; display: flex; justify-content: space-between; font-size: 19px; color: #8295a9; }
</style></head><body><div class="page">
  <h1>Double-entry ledger:<br><span>correctness under concurrency, measured</span></h1>
  <div class="sub">Java 21 · Spring Boot 3.5 · Spring Modulith · PostgreSQL 16 · invariants enforced by the database</div>
  <div class="grid">${tiles.map((t) => `<div class="tile"><div class="kicker">${t.kicker}</div>
    <div class="big">${t.big}<span class="unit">${t.unit}</span></div><div class="detail">${t.detail}</div></div>`).join('')}</div>
  <div class="arch">
    <div class="box"><b>REST API</b><br>Idempotency-Key · RFC 7807</div><div class="arrow">→</div>
    <div class="box"><b>Modular monolith</b><div class="mods"><span class="mod">accounts</span><span class="mod">ledger</span><span class="mod">transfers</span><span class="mod">idempotency</span><span class="mod">reconciliation</span></div></div><div class="arrow">→</div>
    <div class="box"><b>PostgreSQL 16</b><br>deferred balance trigger · append-only<br>ordered FOR UPDATE · monthly partitions</div>
  </div>
  <div class="foot"><span>All numbers: bench/results.md (median of ${h.uniform.tps.n} runs; crash test 1 run per target) · ${h.machine.date}</span><span>github.com/ZurabVanishvili/double-entry-ledger</span></div>
</div></body></html>`;

// Hot-account chart: two panels sharing the x categories (no dual axis): throughput and p99.
const W = 1600;
const H = 900;
const bars = shardCounts.map((s) => ({ s, tps: h.hot[s].tps.median, p99: h.hot[s].p99.median, uniform: false }));
const panel = (x0, title, key, unit, digits) => {
  const pw = 680;
  const ph = 450;
  const top = 150;
  const raw = (Math.max(...bars.map((b) => b[key])) * 1.12) / 4;
  const mag = 10 ** Math.floor(Math.log10(raw));
  const step = [1, 1.5, 2, 2.5, 3, 4, 5, 6, 8, 10].map((m) => m * mag).find((v) => v >= raw);
  const max = step * 4;
  const bw = 96;
  const gap = (pw - bars.length * bw) / (bars.length + 1);
  const ticks = 4;
  let svg = `<text x="${x0}" y="${top - 40}" class="ptitle">${title}</text>`;
  for (let i = 0; i <= ticks; i++) {
    const v = (max / ticks) * i;
    const y = top + ph - (v / max) * ph;
    svg += `<line x1="${x0}" x2="${x0 + pw}" y1="${y}" y2="${y}" class="grid"/>`;
    svg += `<text x="${x0 - 12}" y="${y + 6}" class="tick" text-anchor="end">${n(v, 0)}</text>`;
  }
  bars.forEach((b, i) => {
    const x = x0 + gap + i * (bw + gap);
    const bh = (b[key] / max) * ph;
    const y = top + ph - bh;
    svg += `<path d="M${x},${top + ph} V${y + 4} Q${x},${y} ${x + 4},${y} H${x + bw - 4} Q${x + bw},${y} ${x + bw},${y + 4} V${top + ph} Z" class="bar"/>`;
    svg += `<text x="${x + bw / 2}" y="${y - 12}" class="val" text-anchor="middle">${n(b[key], digits)}${unit}</text>`;
    svg += `<text x="${x + bw / 2}" y="${top + ph + 34}" class="tick" text-anchor="middle">${b.s === 1 ? '1 (unsharded)' : b.s}</text>`;
  });
  svg += `<line x1="${x0}" x2="${x0 + pw}" y1="${top + ph}" y2="${top + ph}" class="axis"/>`;
  svg += `<text x="${x0 + pw / 2}" y="${top + ph + 72}" class="xlabel" text-anchor="middle">balance shards of the merchant account</text>`;
  return svg;
};
const chartHtml = `<!doctype html><html><head><meta charset="utf-8"><style>
  body { margin: 0; background: #ffffff; font-family: "Segoe UI", Inter, Arial, sans-serif; }
  .viz-root { --surface-1: #ffffff; --text-primary: #191919; --text-secondary: #666666; --series-1: #257de0; }
  h1 { font-size: 34px; color: #191919; margin: 44px 70px 6px; }
  p { font-size: 20px; color: #666666; margin: 0 70px; }
  .ptitle { font-size: 24px; font-weight: 600; fill: #191919; }
  .tick, .xlabel { font-size: 18px; fill: #666666; }
  .val { font-size: 20px; font-weight: 600; fill: #191919; }
  .grid { stroke: #e6e6e6; stroke-width: 1; }
  .axis { stroke: #9c9c9c; stroke-width: 1.5; }
  .bar { fill: #257de0; }
  .foot { position: absolute; left: 70px; bottom: 80px; font-size: 17px; color: #666666; }
</style></head><body class="viz-root"><div style="position:relative;width:${W}px;height:${H}px">
  <h1>Hot account: ${h.hot[1] ? `${n(hotN.speedup, 1)}x throughput with ${maxShards} balance shards` : ''}</h1>
  <p>${h.hotSetup.users} concurrent users, every transfer credits the same merchant account from one of ${n(h.hotSetup.accounts)} payers. Median of ${h.hot[1].tps.n} Gatling runs (bench/results.md).</p>
  <svg width="${W}" height="${H - 120}" style="position:absolute;top:60px;left:0">
    ${panel(150, 'Committed transfers per second (higher is better)', 'tps', '', 1)}
    ${panel(900, 'p99 latency, ms (lower is better)', 'p99', ' ms', 0)}
  </svg>
  <div class="foot">Uniform transfers across ${n(h.uniform.accounts)} accounts, same setup: ${n(h.uniform.tps.median, 1)} transfers/s, p99 ${n(h.uniform.p99.median)} ms. Machine: ${h.machine.cpu}, ${h.machine.date}.</div>
</div></body></html>`;

const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 1600, height: 1200 }, deviceScaleFactor: 1 });
await page.setContent(coverHtml);
await page.screenshot({ path: join(root, 'docs', 'cover.png'), clip: { x: 0, y: 0, width: 1600, height: 1200 } });
await page.setViewportSize({ width: W, height: H });
await page.setContent(chartHtml);
await page.screenshot({ path: join(root, 'docs', 'hot-account-chart.png'), clip: { x: 0, y: 0, width: W, height: H } });
await browser.close();
console.log('wrote docs/cover.png and docs/hot-account-chart.png');
