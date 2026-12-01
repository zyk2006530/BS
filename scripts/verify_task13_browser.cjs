/* Dependency-free Edge CDP driver. Only sanitized results go to stdout. */
'use strict';
const fs = require('node:fs');
const path = require('node:path');
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

(async () => {
  const input = JSON.parse(fs.readFileSync(0, 'utf8'));
  const result = { checks: [], screenshots: [], api: [], viewport: { width: 1440, height: 1100 }, runtimeExceptionCount: 0 };
  let socket, activeStep = 'connect Edge CDP', nextId = 0;
  const pending = new Map(), requests = new Map();
  function call(method, params = {}) {
    return new Promise((resolve, reject) => {
      const id = ++nextId;
      const timeout = setTimeout(() => { pending.delete(id); reject(new Error('CDP operation timeout')); }, 20000);
      pending.set(id, { resolve, reject, timeout });
      socket.send(JSON.stringify({ id, method, params }));
    });
  }
  async function evaluate(expression) {
    const response = await call('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
    if (response.exceptionDetails) throw new Error('Browser expression failed (details withheld)');
    return response.result.value;
  }
  async function wait(expression, label = 'UI readiness', timeout = 20000) {
    const end = Date.now() + timeout;
    while (Date.now() < end) {
      if (await evaluate(expression)) return;
      await delay(80);
    }
    throw new Error(label + ' timed out');
  }
  async function click(text, exact = true) {
    await wait(`Array.from(document.querySelectorAll('button')).some(e=>e.checkVisibility()&&!e.disabled&&${exact ? 'e.textContent.trim()===' : 'e.textContent.includes('}${JSON.stringify(text)}${exact ? '' : ')'})`, 'Button ' + text);
    await evaluate(`(()=>{const e=Array.from(document.querySelectorAll('button')).find(e=>e.checkVisibility()&&!e.disabled&&${exact ? 'e.textContent.trim()===' : 'e.textContent.includes('}${JSON.stringify(text)}${exact ? '' : ')'});e.scrollIntoView({block:'center'});e.click();return true})()`);
  }
  async function fill(label, value) {
    const code = `Array.from(document.querySelectorAll('label')).find(e=>e.checkVisibility()&&e.textContent.trim().startsWith(${JSON.stringify(label)}))`;
    await wait(`!!(${code})?.querySelector('input,textarea')`, 'Field ' + label);
    await evaluate(`(()=>{const e=(${code}).querySelector('input,textarea');const setter=Object.getOwnPropertyDescriptor(e.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype,'value').set;setter.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return true})()`);
  }
  async function screenshot(name, anchor) {
    if (anchor) await evaluate(`(()=>{const e=Array.from(document.querySelectorAll('h2,h3,label')).find(e=>e.checkVisibility()&&e.textContent.includes(${JSON.stringify(anchor)}));e?.scrollIntoView({block:'start'});return true})()`);
    await evaluate('document.fonts.ready.then(()=>true)');
    const shot = await call('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
    const file = path.join(input.screenshots, name + '.png');
    fs.writeFileSync(file, Buffer.from(shot.data, 'base64'));
    result.screenshots.push(file);
  }
  async function success(method, pattern, after = 0) {
    const end = Date.now() + 20000;
    while (Date.now() < end) {
      const item = result.api.slice(after).find(r => r.method === method && new RegExp(pattern).test(r.path) && r.status >= 200 && r.status < 300);
      if (item) return item;
      await delay(80);
    }
    throw new Error('Expected successful browser HTTP operation missing: ' + method + ' ' + pattern);
  }
  async function check(name, work) {
    activeStep = name;
    await work();
    result.checks.push({ name, status: 'PASS' });
  }
  async function login(actor) {
    await fill('用户名', 'fixture_' + actor);
    await fill('密码', input.password);
    const before = result.api.length;
    await click('登录');
    await success('POST', '^/api/v1/auth/login$', before);
    await wait(`Array.from(document.querySelectorAll('button')).some(e=>e.checkVisibility()&&e.textContent.trim()==='退出')`, 'Signed-in navigation');
    await wait(`!Array.from(document.querySelectorAll('[role="alert"]')).some(e=>e.checkVisibility()&&e.textContent.trim())`, 'No visible login errors');
  }
  async function logout() {
    const before = result.api.length;
    await click('退出');
    await success('POST', '^/api/v1/auth/logout$', before);
    await wait(`!!document.querySelector('input[autocomplete="username"]')`, 'Signed-out page');
    if (await evaluate(`Object.keys(localStorage).some(k=>k.startsWith('approval.desktop.'))`)) throw new Error('Previous account draft storage survived logout');
  }
  try {
    const pages = await (await fetch(`http://127.0.0.1:${input.debugPort}/json/list`)).json();
    const page = pages.find(p => p.type === 'page');
    if (!page) throw new Error('Edge page target missing');
    socket = new WebSocket(page.webSocketDebuggerUrl);
    await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = () => reject(new Error('CDP connection failed')); });
    socket.onmessage = event => {
      const message = JSON.parse(event.data);
      if (message.id) {
        const entry = pending.get(message.id);
        if (!entry) return;
        clearTimeout(entry.timeout); pending.delete(message.id);
        message.error ? entry.reject(new Error('CDP protocol error')) : entry.resolve(message.result);
      } else if (message.method === 'Page.javascriptDialogOpening') call('Page.handleJavaScriptDialog', { accept: true }).catch(() => {});
      else if (message.method === 'Runtime.exceptionThrown') result.runtimeExceptionCount++;
      else if (message.method === 'Network.requestWillBeSent') {
        const r = message.params.request;
        if (r.url.startsWith(input.origin + '/api/')) requests.set(message.params.requestId, { method: r.method, path: new URL(r.url).pathname });
      } else if (message.method === 'Network.responseReceived') {
        const request = requests.get(message.params.requestId);
        if (request) result.api.push({ ...request, status: message.params.response.status });
      }
    };
    await call('Page.enable'); await call('Runtime.enable'); await call('Network.enable');
    await call('Emulation.setDeviceMetricsOverride', { ...result.viewport, deviceScaleFactor: 1, mobile: false });
    await call('Page.navigate', { url: input.origin });
    await wait(`!!document.querySelector('input[autocomplete="username"]')`, 'Login form');
    await check('real Web login, HttpOnly cookie session, CSRF and my applications', async () => {
      await login('owner');
      const cookies = (await call('Network.getCookies', { urls: [input.origin] })).cookies;
      if (!cookies.some(c => c.name === 'sid' && c.httpOnly) || !cookies.some(c => c.name === 'csrf_ctx')) throw new Error('Missing real Web session/CSRF cookies');
      if (await evaluate(`document.cookie.split(';').some(c=>c.trim().startsWith('sid='))`)) throw new Error('Session cookie is script-readable');
      await click('申请 / 待办 / 已办');
      await click('我的申请');
      await success('GET', '^/api/v1/applications$');
      await screenshot('01-my-applications', '申请与办理');
    });
    await check('fixed TRAVEL draft created and saved through UI', async () => {
      await evaluate(`(()=>{const e=Array.from(document.querySelectorAll('select')).find(e=>e.checkVisibility()&&Array.from(e.options).some(o=>o.value==='TRAVEL'));e.value='TRAVEL';e.dispatchEvent(new Event('change',{bubbles:true}));return true})()`);
      const before = result.api.length;
      await click('创建固定业务草稿');
      await success('POST', '^/api/v1/applications$', before);
      await fill('标题', 'Browser smoke travel');
      for (const [label,value] of [['出发地','Hangzhou'],['目的地','Shanghai'],['开始 UTC','2026-12-01T01:00:00Z'],['结束 UTC','2026-12-01T02:00:00Z'],['用途 / 出差目的','Browser fixture meeting'],['预算','123.45']]) await fill(label,value);
      const saveBefore = result.api.length;
      await click('保存草稿');
      await success('PUT', '^/api/v1/applications/[0-9]+/draft$', saveBefore);
      await wait(`JSON.parse(localStorage.getItem('approval.desktop.${input.ownerId}')||'{}').pending===null`, 'Draft queue completion');
      result.draftApplicationId = await evaluate(`JSON.parse(localStorage.getItem('approval.desktop.${input.ownerId}')).appId`);
      await screenshot('02-travel-draft', '草稿（无正式编号）');
    });
    await check('notification list and signed read-all through UI', async () => {
      const before = result.api.length;
      await click('通知');
      await click('刷新（管理冲突时输入保留）');
      await success('GET', '^/api/v1/notifications$', before);
      await wait(`Array.from(document.querySelectorAll('h3')).some(e=>e.checkVisibility()&&e.textContent.includes('申请状态更新'))`, 'Persisted notification');
      const readBefore = result.api.length;
      await click('按签名边界全部已读');
      await success('POST', '^/api/v1/notifications/read-all$', readBefore);
      await wait(`document.body.innerText.includes('已读状态已更新')`, 'Read acknowledgement');
      await screenshot('03-notifications-read', '通知收件箱');
    });
    await check('personal statistics render independent amount columns and current stock', async () => {
      const before = result.api.length;
      await click('统计');
      await success('GET', '^/api/v1/statistics$', before);
      await wait(`document.body.innerText.includes('已提交数量')&&document.body.innerText.includes('purchaseExpected')&&document.body.innerText.includes('reimbursement')`, 'Statistics columns');
      await screenshot('04-statistics', '授权统计');
    });
    await check('safe profile loads and saves by current row version', async () => {
      const before = result.api.length;
      await click('安全资料');
      await success('GET', '^/api/v1/profile$', before);
      await fill('姓名', 'Browser Owner');
      const saveBefore = result.api.length;
      await click('保存资料');
      await success('PATCH', '^/api/v1/profile$', saveBefore);
      await wait(`document.body.innerText.includes('资料已保存')`, 'Profile save acknowledgement');
      await screenshot('05-safe-profile', '安全资料');
    });
    await check('logout clears account storage and head opens assigned task workflow', async () => {
      await logout();
      await login('head');
      await click('申请 / 待办 / 已办');
      const before = result.api.length;
      await click('待办');
      await success('GET', '^/api/v1/tasks$', before);
      await click(input.taskApplicationNo, false);
      await success('GET', '^/api/v1/applications/' + input.taskApplicationId + '/workflow$', before);
      await wait(`document.body.innerText.includes('IN_REVIEW')&&document.body.innerText.includes('PENDING')`, 'Frozen task workflow');
      await screenshot('06-assigned-workflow', input.taskApplicationNo);
    });
    await check('admin object selection preserves exact user ID and version', async () => {
      await logout();
      await login('admin');
      const before = result.api.length;
      await click('组织授权管理');
      await success('GET', '^/api/v1/admin/users$', before);
      await click('选择该对象（保留对象版本）');
      const selected = await evaluate(`(()=>{const value=prefix=>Array.from(document.querySelectorAll('label')).find(e=>e.checkVisibility()&&e.textContent.trim().startsWith(prefix))?.querySelector('input')?.value;return {target:value('目标 ID'),version:value('对象 expectedVersion')}})()`);
      if (!/^[1-9][0-9]*$/.test(selected.target) || !/^[1-9][0-9]*$/.test(selected.version)) throw new Error('Admin selection lost ID or expectedVersion');
      const selectedObject = await evaluate(`(()=>{const button=Array.from(document.querySelectorAll('button')).find(e=>e.checkVisibility()&&e.textContent.trim()==='选择该对象（保留对象版本）');return JSON.parse(button.closest('article').querySelector('pre').textContent)})()`);
      if (selected.target !== String(selectedObject.userId ?? selectedObject.id) || selected.version !== String(selectedObject.rowVersion)) throw new Error('Admin selected target differs from displayed object');
      result.selectedAdminObject = selected;
      await screenshot('07-admin-id-selection', '管理写入');
    });
    if (result.runtimeExceptionCount !== 0) throw new Error('Unhandled browser runtime exception observed');
    result.verdict = 'PASS';
  } catch (error) {
    result.verdict = 'FAIL';
    result.checks.push({ name: activeStep, status: 'FAIL', detail: error.message });
    try { await screenshot('failure'); } catch {}
    process.exitCode = 1;
  } finally {
    try { if (socket?.readyState === WebSocket.OPEN) await call('Browser.close'); } catch {}
    for (const entry of pending.values()) clearTimeout(entry.timeout);
    socket?.close();
    console.log(JSON.stringify(result));
  }
})().catch(() => { console.log(JSON.stringify({ verdict: 'FAIL', checks: [{ name: 'CDP initialization', status: 'FAIL' }] })); process.exitCode = 1; });
