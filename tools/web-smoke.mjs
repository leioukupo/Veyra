// Runs the pen web page's inline script headlessly against the live /api/config
// and prints what each settings field would show. Catches the "all fields empty"
// class of bug (a parse error or a load() exception) that a browser hides.
import fs from 'fs';
import vm from 'vm';

const base = process.env.BASE || 'http://127.0.0.1:18080';
// the pen's web password must not live in a tracked file: BASIC wins, else key/web-basic (gitignored)
const basic = process.env.BASIC ||
  (fs.existsSync('key/web-basic') ? fs.readFileSync('key/web-basic', 'utf8').trim() : '');
if (!basic) {
  console.error('no credentials: set BASIC=user:password, or put it in key/web-basic (key/ is gitignored)');
  process.exit(1);
}
const auth = 'Basic ' + Buffer.from(basic).toString('base64');

const els = new Map();
function el(id) {
  if (!els.has(id)) {
    els.set(id, { id, value: '', checked: false, textContent: '', innerHTML: '',
      dataset: {}, classList: { add() {}, remove() {}, toggle() {}, contains: () => false },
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
  // the page also touches these since the layout rework (tabs + sticky status bar)
  document: { getElementById: el, addEventListener() {}, hidden: false,
    querySelectorAll: () => [], createElement: () => el('__created'),
    body: { appendChild() {} } },
  window: { scrollTo() {}, addEventListener() {}, localStorage: { getItem: () => null, setItem() {} } },
  localStorage: { getItem: () => null, setItem() {} },
  history: { replaceState() {} },
  location: { hash: '', reload() { throw new Error('page called location.reload()'); } },
  navigator: { clipboard: {} },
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
// checkboxes only ever carry .checked - report that, or an off switch looks like a lost field
const CHECKED = ['auto_tts', 'call_mode', 'mcp_enabled', 'ai_route_tools'];
let empty = 0;
for (const k of fields) {
  const e = el(k);
  const v = CHECKED.includes(k) ? String(e.checked) : String(e.value);
  if (v === '') empty++;
  // never print a secret: this tool is run over a forwarded port in a terminal full of logs
  const secret = /(_key|_pass|token)$/i.test(k) && v !== '';
  console.log((v === '' ? 'EMPTY ' : '      ') + k + ' = ' +
    (secret ? '(redacted, ' + v.length + ' chars)' : v.slice(0, 60)));
}
const mcps = vm.runInContext('MCPS', ctx);
console.log('mcp_servers = ' + mcps.length + ' row(s), rows html len ' + el('mcpservers').innerHTML.length);
console.log(empty === 0 ? 'SMOKE OK: all ' + fields.length + ' fields populated' : 'SMOKE: ' + empty + ' empty field(s)');
