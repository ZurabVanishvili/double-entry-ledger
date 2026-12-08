// Screenshots the provisioned Grafana dashboard (anonymous viewer) while or right after a load run.
// Usage: node grafana.mjs [grafanaUrl] [out] [from]   defaults: http://localhost:3001, ../grafana-dashboard.png, now-10m
import { chromium } from 'playwright';

const url = process.argv[2] ?? 'http://localhost:3001';
const out = process.argv[3] ?? '../grafana-dashboard.png';
const from = process.argv[4] ?? 'now-10m';
const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 1600, height: 1000 }, deviceScaleFactor: 1 });
await page.goto(`${url}/d/ledger/double-entry-ledger?orgId=1&from=${from}&to=now&kiosk&theme=light`, { waitUntil: 'networkidle' });
await page.waitForTimeout(6000); // let every panel query and draw
await page.screenshot({ path: out });
await browser.close();
console.log(`wrote ${out}`);
