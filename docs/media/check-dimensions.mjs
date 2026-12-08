// Prints the pixel size of PNG files from the IHDR chunk; fails unless docs/cover.png is exactly 1600x1200.
import { readFileSync } from 'node:fs';

let ok = true;
for (const file of process.argv.slice(2)) {
  const buf = readFileSync(file);
  if (buf.toString('ascii', 1, 4) !== 'PNG' || buf.toString('ascii', 12, 16) !== 'IHDR') throw new Error(`${file} is not a PNG`);
  const width = buf.readUInt32BE(16);
  const height = buf.readUInt32BE(20);
  console.log(`${file}: ${width}x${height}`);
  if (file.endsWith('cover.png') && (width !== 1600 || height !== 1200)) ok = false;
}
if (!ok) {
  console.error('cover.png must be exactly 1600x1200');
  process.exit(1);
}
