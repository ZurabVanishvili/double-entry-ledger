// Counts the characters of the plain-text description in docs/upwork-entry.md
// (the text between <!-- description:start --> and <!-- description:end -->, trimmed) and the title length.
// Usage: node count-chars.mjs
import { readFileSync } from 'node:fs';

const md = readFileSync(new URL('../upwork-entry.md', import.meta.url), 'utf8');
const block = (name) => {
  const m = md.match(new RegExp(`<!-- ${name}:start -->\\n([\\s\\S]*?)\\n<!-- ${name}:end -->`));
  if (!m) throw new Error(`no ${name} block`);
  return m[1].replace(/^```text\n|\n```$/g, '').trim();
};
const title = block('title');
const description = block('description');
const chars = (s) => [...s].length;
console.log(`title: ${chars(title)} chars (limit 70)`);
console.log(`description: ${chars(description)} chars including newlines (limit 600)`);
if (chars(title) > 70 || chars(description) > 600) process.exit(1);
