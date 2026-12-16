#!/usr/bin/env node
/* Functional smoke test for the bundled settings page (web/index.html).

   Why this exists: a re-layout that drops one attribute - `<input style="max-width:90px">`
   with no id - still passes the syntax check, still *looks* fine in a screenshot, but the
   page then dies inside load() and every field below the broken one renders empty, which
   reads exactly like "the config was wiped". So: run the real page script against a real
   DOM and assert the wiring survived.

   Runs twice: /api/config answers booleans for the switches (ConfigStore.getBoolean), while
   a POST body carries "1"/"0" strings - the page must agree with both shapes.
   Needs jsdom; skipped (exit 0) when it is not installed. */
const fs = require('fs');
let JSDOM, VirtualConsole;
try { ({ JSDOM, VirtualConsole } = require('jsdom')); }
catch (e) { console.log('page-check: jsdom not installed, skipping'); process.exit(0); }

const file = process.argv[2] || 'web/index.html';
const html = fs.readFileSync(file, 'utf8');

const CFG = { asr_base:'http://a/v1', tts_base:'http://b/v1', ai_base:'http://c/v1', ai_model:'m',
  ai_key:'********', ai_key_masked:true, dns_override:'', tts_voice:'alloy', tts_speed:'1.1', auto_tts:true,
  web_port:'8080', web_pass:'********', web_pass_masked:true, web_pass_set:true, ai_api:'chat', ai_stream:true,
  ai_reasoning:'high', ai_system:'', aec_mode:'sw', asr_source:'mic', asr_agc:'auto', asr_preroll_ms:'120',
  asr_vad_ms:'1100', asr_mode:'http', tts_mode:'http', asr_model:'w', tts_model:'t', call_mode:false,
  call_vad_ms:'700', call_barge_ms:'0', mcp_enabled:false, mcp_max_calls:'2', ai_route_tools:true,
  mic_warm:false, mic_path:false, asr_capture:'android',
  mem_prefetch:true, ai_fillers:false,
  mcp_servers:[{ name:'hub', url:'http://h/mcp', token:'********', headers:'', enabled:true, disabled:['x-y'] }] };
const SKIP = ['_masked', '_set', 'mcp_servers'];
const FIELD_KEYS = Object.keys(CFG).filter(k => !SKIP.some(x => k.endsWith(x)));
const METRICS = { st_asr:'up', st_tts:'idle', st_ai:'up', st_mcp:'up', st_call:'on',
  aec:{mode:'sw',locked:true,delay_ms:96,cancel_db:7.4}, cpu:[1,2,3,4], cpu_total:9, gpu_mhz:0,
  mem_total_kb:1048576, mem_avail_kb:400000, swap_total_kb:1000, swap_free_kb:500,
  data_bytes:[1e9,1e9,1e9], data_free:[9e8,9e8,9e8], temp_type:['soc','cpu','gpu'],
  temp_milli:[48000,47000,46000], batt_pct:49, batt_plugged:'usb', net_rx_kb:10, net_tx_kb:20,
  mcp_tools:36, ai_activity:'thinking', call_level:220, call_floor:140, call_threshold:400,
  lat_asr_ms:900, lat_tts_ms:500, lat_ai_ms:3000 };

const truthy = v => v === true || v === '1' || (typeof v === 'string' && v.toLowerCase() === 'true');

function boot(cfg, label) {
  return new Promise(resolve => {
    const api = { '/api/config':cfg, '/api/metrics':METRICS,
      '/api/history':{ ok:true, log:[{ role:'user', text:'q1', ts:1, tag:'voice' },
                                     { role:'assistant', text:'a1', ts:2, tag:'' }] },
      '/api/frpc':{ ok:true, content:'x = 1\n',
        status:{ version:'0.61.1', proxies:'1', ports:'8080', at:1, applied_at:1, bak:'yes', err:'' } } };
    const errors = [], posted = {}, fail = [];
    const vc = new VirtualConsole();
    vc.on('jsdomError', e => errors.push(e.message.split('\n')[0]));
    const dom = new JSDOM(html, { runScripts:'dangerously', pretendToBeVisual:true,
      url:'http://pen.local/', virtualConsole:vc, beforeParse(w) {
        w.fetch = (path, opt) => Promise.resolve({ status:200, json:() => {
          if (opt && opt.body) posted[path] = JSON.parse(opt.body);
          return Promise.resolve(api[path] || { ok:true, detail:'' }); } });
        w.confirm = () => true; w.scrollTo = () => {};
      } });
    const w = dom.window, d = w.document, $ = id => d.getElementById(id);
    const need = (c, what) => { if (!c) fail.push(what); };
    setTimeout(() => {
      need(errors.length === 0, 'page script threw: ' + errors.join(' | '));
      // every configured field must exist and show the value the API sent
      for (const k of Object.keys(cfg)) {
        if (SKIP.some(x => k.endsWith(x))) continue;
        const el = $(k);
        if (!need(!!el, '#' + k + ' is missing from the page')) continue;
        const want = cfg[k];
        if (typeof want === 'boolean' || /^(0|1|true|false)$/.test(String(want))) {
          const exp = truthy(want);
          const got = el.type === 'checkbox' ? el.checked : el.value === '1';
          need(got === exp, '#' + k + ' shows ' + got + ', config says ' + JSON.stringify(want));
        } else {
          need(el.value === want, '#' + k + ' shows ' + JSON.stringify(el.value) + ', expected ' + JSON.stringify(want));
        }
      }
      // layout: sticky header + tabs, and switching works
      need(d.querySelectorAll('#tabs button').length >= 6, label + ': tab buttons missing');
      need(d.querySelector('.panel[data-tab="chat"]').classList.contains('on'), label + ': default panel not shown');
      w.showTab('mcp');
      need(d.querySelector('.panel[data-tab="mcp"]').classList.contains('on'), label + ': showTab did not switch');
      need(!d.querySelector('.panel[data-tab="chat"]').classList.contains('on'), label + ': old panel stayed visible');
      // dynamic areas
      need(/hub/.test($('mcpservers').innerHTML), label + ': MCP server list not rendered');
      need(d.querySelectorAll('#mon .cell').length > 8, label + ': metrics grid has ' + d.querySelectorAll('#mon .cell').length + ' cells');
      need(d.querySelectorAll('#hist_out .e').length === 2, label + ': history not rendered');
      need($('frpc_text').value.indexOf('x = 1') >= 0, label + ': frpc config not loaded');
      need($('k_batt').textContent.indexOf('49') >= 0, label + ': header battery not updated');
      need(!$('pill_call').classList.contains('hide'), label + ': call pill hidden while call mode is on');
      // saving must send every field, with real values
      w.save();
      setTimeout(() => {
        const body = posted['/api/config'] || {};
        need(Object.keys(body).length > 25, label + ': save() posted only ' + Object.keys(body).length + ' keys');
        for (const k of FIELD_KEYS) {
          need(Object.prototype.hasOwnProperty.call(body, k), label + ': save() dropped ' + k);
          need(!/null|undefined/.test(String(body[k])), label + ': save() sent ' + k + '=' + body[k]);
        }
        w.refresh();
        setTimeout(() => { try { w.close(); } catch (e) {}
          resolve(fail); }, 80);
      }, 60);
    }, 220);
    // a page that never finishes booting must fail fast, not hang the build
    setTimeout(() => { try { w.close(); } catch (e) {}
      resolve([label + ': page never finished booting']); }, 6000);
  });
}

(async () => {
  const strs = {};
  for (const [k, v] of Object.entries(CFG)) strs[k] = typeof v === 'boolean' ? (v ? '1' : '0') : v;
  const fails = [...await boot(CFG, 'bool'), ...await boot(strs, 'str')];
  if (!/location\.reload/.test(html)) { /* good */ } else fails.push('page still calls location.reload()');
  if (fails.length) { console.error('page-check FAILED:\n  - ' + fails.join('\n  - ')); process.exit(1); }
  console.log('page-check: OK - %d fields bound twice (true/false and "1"/"0"), %d tabs',
    Object.keys(CFG).length - 3, 8);
  process.exit(0);
})();
