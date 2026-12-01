// Official WeChat simulator only. Never mocks wx/request or changes domain checks.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const root = path.resolve(__dirname, '..');
const automator = require(path.join(root, '.local/wechat-automation/node_modules/miniprogram-automator'));
const output = path.join(root, 'backend/evidence');
const prefix = process.env.WECHAT_EVIDENCE_PREFIX || 'task14-wechat-baseline';
assert.match(prefix, /^task14[a-zA-Z0-9-]*$/);
const dist = path.join(root, 'mobile/dist/build/mp-weixin');
const report = { checkedAt: new Date().toISOString(), scope: 'Official WeChat DevTools simulator; NOT physical device; UI and missing HTTPS configuration only', status: 'RUNNING', checks: [], exceptions: [], consoleErrors: [], notRun: ['Real HTTPS API integration', 'Configured six-field dynamic form business completion', 'Android/iOS physical devices', 'Camera/file permissions', 'Real mail reception', 'Five widths and 130% fonts'] };
let miniProgram;
function save() { fs.mkdirSync(output, { recursive: true }); fs.writeFileSync(path.join(output, `${prefix}.json`), JSON.stringify(report, null, 2) + '\n'); }
const deadline = setTimeout(() => { report.status = 'FAIL'; report.failure = 'Official simulator timed out after 90 seconds'; save(); if (miniProgram) miniProgram.disconnect(); process.exit(1); }, 90000);
async function main() {
  const config = JSON.parse(fs.readFileSync(path.join(dist, 'project.config.json'), 'utf8'));
  const privatePath = path.join(dist, 'project.private.config.json');
  const privateConfig = fs.existsSync(privatePath) ? JSON.parse(fs.readFileSync(privatePath, 'utf8')) : {};
  assert.equal(config.setting.urlCheck, true);
  assert.notEqual(privateConfig.setting?.urlCheck, false);
  assert.equal(config.appid, 'wxb911cea6b9583890');
  report.project = { path: dist, appid: config.appid, compileType: config.compileType, urlCheck: config.setting.urlCheck, privateUrlCheck: privateConfig.setting?.urlCheck };
  report.artifacts = Object.fromEntries(['app.js', 'app.json', 'pages/index/index.js', 'pages/index/index.wxml', 'pages/index/index.json'].map(p => [p, crypto.createHash('sha256').update(fs.readFileSync(path.join(dist, p))).digest('hex')]));
  const endpoint = process.env.WECHAT_AUTOMATION_ENDPOINT || 'ws://127.0.0.1:9420';
  const parsed = new URL(endpoint); assert.equal(parsed.protocol, 'ws:'); assert.ok(['127.0.0.1', 'localhost', '[::1]'].includes(parsed.hostname));
  miniProgram = await automator.connect({ wsEndpoint: endpoint });
  miniProgram.on('exception', e => report.exceptions.push(e));
  miniProgram.on('console', e => { if(e.level === 'error') report.consoleErrors.push(e); });
  const page = await miniProgram.reLaunch('/pages/index/index');
  await page.waitFor(1200);
  report.pagePath = page.path;
  assert.equal(page.path, 'pages/index/index');
  const texts = await page.$$('text');
  report.initialTexts = await Promise.all(texts.map(t => t.text()));
  const buttons = await page.$$('button');
  report.initialButtons = await Promise.all(buttons.map(b => b.text()));
  assert.ok(report.initialTexts.some(t => /自定义申请|企业审批|账户登录|账户/.test(t)));
  report.checks.push('Current compiled mp-weixin page rendered in official simulator');
  report.system = await miniProgram.callWxMethod('getSystemInfoSync');
  assert.equal(report.system.platform, 'devtools');
  report.layout = { scope: 'Visible entry UI at current simulator width only; not five widths, font scaling or physical-device keyboard verification', windowWidth: report.system.windowWidth, buttons: [], inputs: [], text: [] };
  for (const element of buttons) report.layout.buttons.push({ text: await element.text(), size: await element.size(), offset: await element.offset(), fontSize: await element.style('font-size') });
  for (const element of await page.$$('input')) report.layout.inputs.push({ placeholder: await element.attribute('placeholder'), size: await element.size(), offset: await element.offset(), fontSize: await element.style('font-size') });
  for (const element of texts) report.layout.text.push({ text: await element.text(), size: await element.size(), offset: await element.offset(), fontSize: await element.style('font-size') });
  report.layout.observations = report.layout.buttons.map(b => ({ text: b.text, touchTargetAtLeast44: Number.parseFloat(b.size.width) >= 44 && Number.parseFloat(b.size.height) >= 44 }));
  report.checks.push('Official element size/offset/computed font-size sampled for visible entry controls at current width');
  await miniProgram.screenshot({ path: path.join(output, `${prefix}-initial.png`) });
  const login = buttons.find((_, i) => report.initialButtons[i].trim() === '登录');
  if (login) {
    const inputs = await page.$$('input');
    if (inputs.length >= 2) { await inputs[0].input('task14-unconfigured-probe'); await inputs[1].input('not-a-real-credential'); }
    await login.tap(); await page.waitFor(500);
    const after = await page.$$('text'); report.afterLoginTexts = await Promise.all(after.map(t => t.text()));
    assert.ok(report.afterLoginTexts.some(t => /尚未配置 VITE_API_BASE_URL/.test(t)), 'Expected explicit missing HTTPS configuration rather than fake sign-in');
    report.checks.push('Actual login tap shows missing VITE_API_BASE_URL; no fabricated business success');
    await miniProgram.screenshot({ path: path.join(output, `${prefix}-missing-https.png`) });
  } else report.checks.push('Login tap NOT_RUN: no visible login button at top-level');
  assert.deepEqual(report.exceptions, []);
  assert.deepEqual(report.consoleErrors, []);
  report.checks.push('No runtime exception/error console observed during this bounded interaction');
  report.status = 'PASS_LIMITED_SIMULATOR_ONLY';
}
main().catch(e => { report.status = 'FAIL'; report.failure = e.stack || String(e); process.exitCode = 1; }).finally(() => { clearTimeout(deadline); save(); console.log(JSON.stringify(report, null, 2)); if (miniProgram) miniProgram.disconnect(); });
