// Runs the pen web page's inline script headlessly against the live /api/config
// and prints what each settings field would show. Catches the "all fields empty"
// class of bug (a parse error or a load() exception) that a browser hides.
import fs from 'fs';
import vm from 'vm';

const base = process.env.BASE || 'http://127.0.0.1:18080';
const auth = 'Basic ' + Buffer.from(process.env.BASIC || 'veyra:@leioukupo3026187875').toString('base64');

const els = new Map();
function el(id) {
  if (!els.has(id)) {
    els.set(id, { id, value: '', checked: false, textContent: '', innerHTML: '',
      dataset: {}, classList: { add() {}, remove() {}, contains: () => false },
      addEventListener() {}, focus() {}, blur() {}, click() {},
      appendChild() {}, remove() {}, querySelectorAll: () => [] });
  }
  return els.get(id);
}

const ctx = vm.createContext({
  console,
  setTimeout,
  setInterval: () => 0,
  clearInterval: () => {},
  document: { getElementById: el },
  fetch: (path, opts) => fetch(base + path, {
    ...opts,
    headers: { ...(opts && opts.headers), Authorization: auth },
  }),
});

const page = process.argv[2] === '--live'
  ? await (await fetch(base + '/', { headers: { Authorization: auth } })).text()
  : fs.readFileSync('web/index.html', 'utf8');
console.log('page: ' + (page.length) + ' bytes, source=' + (process.argv[2] === '--live' ? 'device' : 'repo'));
const code = page.match(/<script[^>]*>([\s\S]*?)<\/script>/)[1];
vm.runInContext(code, ctx, { filename: 'web/index.html' });

await vm.runInContext('load()', ctx);
const fields = Object.keys(vm.runInContext('FIELDS', ctx));
let empty = 0;
for (const k of fields) {
  const e = el(k);
  const v = typeof e.checked === 'boolean' && (e.value === '' && e.checked) ? String(e.checked) : String(e.value);
  if (v === '') empty++;
  console.log((v === '' ? 'EMPTY ' : '      ') + k + ' = ' + v.slice(0, 60));
}
const mcps = vm.runInContext('MCPS', ctx);
console.log('mcp_servers = ' + mcps.length + ' row(s), rows html len ' + el('mcpservers').innerHTML.length);
console.log(empty === 0 ? 'SMOKE OK: all ' + fields.length + ' fields populated' : 'SMOKE: ' + empty + ' empty field(s)');
