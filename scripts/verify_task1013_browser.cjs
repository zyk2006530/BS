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
    await wait(`Array.from(document.querySelectorAll('button')).some(e=>e.checkVisibility()&&!e.matches(':disabled')&&${exact ? 'e.textContent.trim()===' : 'e.textContent.includes('}${JSON.stringify(text)}${exact ? '' : ')'})`, 'Button ' + text);
    await evaluate(`(()=>{const e=Array.from(document.querySelectorAll('button')).find(e=>e.checkVisibility()&&!e.matches(':disabled')&&${exact ? 'e.textContent.trim()===' : 'e.textContent.includes('}${JSON.stringify(text)}${exact ? '' : ')'});e.scrollIntoView({block:'center'});e.click();return true})()`);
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
        message.error ? entry.reject(new Error('CDP protocol error: '+message.error.message)) : entry.resolve(message.result);
      } else if (message.method === 'Page.javascriptDialogOpening') call('Page.handleJavaScriptDialog', { accept: true }).catch(() => {});
      else if (message.method === 'Runtime.exceptionThrown') result.runtimeExceptionCount++;
      else if (message.method === 'Network.requestWillBeSent') {
        const r = message.params.request;
        if (r.url.startsWith(input.origin + '/api/')) {
          const entry={ method:r.method,path:new URL(r.url).pathname };
          if(!entry.path.includes('/auth/') && r.postData?.startsWith('{')) {try{entry.requestBody=JSON.parse(r.postData)}catch{}}
          if(!entry.path.includes('/auth/')) entry.idempotencyKey=r.headers['Idempotency-Key']||r.headers['idempotency-key'];
          requests.set(message.params.requestId,entry);
        }
      } else if (message.method === 'Network.responseReceived') {
        const request = requests.get(message.params.requestId);
        if (request) {
          request.status=message.params.response.status;
          request.requestId=message.params.response.headers['X-Request-Id']||message.params.response.headers['x-request-id'];
          result.api.push(request);
        }
      } else if(message.method==='Network.loadingFinished') {
        const request=requests.get(message.params.requestId);
        if(request && /\/(applications|tasks|admin\/templates)(\/|$)/.test(request.path)) {
          call('Network.getResponseBody',{requestId:message.params.requestId}).then(body=>{try{request.responseBody=JSON.parse(body.body)}catch{}}).catch(()=>{});
        }
      }
    };
    await call('Page.enable'); await call('Runtime.enable'); await call('Network.enable');
    await call('Emulation.setDeviceMetricsOverride', { ...result.viewport, deviceScaleFactor: 1, mobile: false });
    await call('Page.navigate', { url: input.origin });
    await wait(`!!document.querySelector('input[autocomplete="username"]')`, 'Login form');
    result.applications = {};
    async function setControl(expression, value) {
      await wait(`!!(${expression})&&!(${expression}).matches(':disabled')`, 'DOM control '+expression.slice(0,180));
      await evaluate(`(()=>{const e=(${expression});e.value=${JSON.stringify(value)};e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return true})()`);
    }
    function labelled(label,index=0, selector='input,textarea,select') {
      return `Array.from(document.querySelectorAll('label')).filter(e=>e.checkVisibility()&&e.textContent.trim().startsWith(${JSON.stringify(label)}))[${index}]?.querySelector(${JSON.stringify(selector)})`;
    }
    async function upload(expression) {
      await wait(`!!(${expression})&&!(${expression}).matches(':disabled')`, 'Enabled file input');
      const id='upload-'+Date.now();
      await evaluate(`(()=>{const e=(${expression});e.id=${JSON.stringify(id)};return true})()`);
      const doc=await call('DOM.getDocument');
      const node=await call('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'#'+id});
      const before=result.api.length;
      await call('DOM.setFileInputFiles',{nodeId:node.nodeId,files:[input.attachment]});
      await success('POST','/bindings$',before);
      await wait(`!document.body.innerText.includes('处理中，请勿重复操作')&&!document.body.innerText.includes('正在加载或处理')`, 'Upload completion');
    }
    async function submitAndRemember(kind) {
      const before=result.api.length;
      await click('保存并提交');
      const request=await success('POST','/applications/[0-9]+/submit$',before);
      result.applications[kind]=request.path.split('/')[4];
      await wait(`document.body.innerText.includes('IN_REVIEW')`,kind+' submitted');
      await screenshot(kind.toLowerCase()+'-submitted');
    }
    async function approveAll(kind,title) {
      for(const actor of ['head','finance']) {
        await logout(); await login(actor); await click('申请 / 待办 / 已办'); await click('待办');
        await click(title,false); await wait(`document.body.innerText.includes('冻结正文与审批进度')`);
        await fill('办理意见',actor+' real browser approval');
        const before=result.api.length;await click('APPROVE');await success('POST','/tasks/[0-9]+/approve$',before);
        await wait(`!document.body.innerText.includes('正在加载或处理')`);
      }
      await wait(`document.body.innerText.includes('APPROVED')`,kind+' approved');
      await screenshot(kind.toLowerCase()+'-approved');
    }
    await check('TASK10 real administrator UI creates and publishes six-field equipment loan and two ordered nodes',async()=>{
      await login('admin'); await click('模板管理（学生组件）'); await click('新建模板');
      await fill('模板编码','browser_device_loan');await fill('名称','设备借用真实浏览器');await fill('说明','六字段配置，部门审核后财务复核');
      await evaluate(`(()=>{const e=Array.from(document.querySelectorAll('label')).find(e=>e.checkVisibility()&&e.querySelector('input[type=checkbox]')&&e.querySelector('input').value==='1');e.querySelector('input').click();return true})()`);
      const fields=[['device_name','设备名称','SINGLE_LINE'],['loan_reason','借用原因','MULTI_LINE'],['quantity','借用数量','NUMBER'],['return_date','归还日期','DATE'],['category','设备类别','SELECT'],['evidence','借用凭证','ATTACHMENT']];
      for(let i=0;i<fields.length;i++) {
        await click('添加字段');await setControl(labelled('唯一标识',i),fields[i][0]);await setControl(labelled('名称',i+1),fields[i][1]);await setControl(labelled('类型',i),fields[i][2]);
        await evaluate(`(()=>{const e=(${labelled('必填',i)});if(!e.checked)e.click();return true})()`);
      }
      await setControl(labelled('选项（每行一个）'),'电脑\n投影仪');await setControl(labelled('用户ID'),input.financeId);
      await click('下移');await wait(`(${labelled('节点标识',0)}).value==='review'`,'Node reordered');
      await click('上移');await wait(`(${labelled('节点标识',0)}).value==='department'`,'Node restored');
      await setControl(labelled('唯一标识',0),'loan_reason');let invalidBefore=result.api.length;await click('保存模板草稿');
      await wait(`document.body.innerText.includes('字段标识非法或重复')`,'Duplicate field rejected');
      if(result.api.slice(invalidBefore).some(r=>r.method==='POST'&&r.path==='/api/v1/admin/templates'))throw new Error('Duplicate key reached template creation');
      await setControl(labelled('唯一标识',0),'device_name');
      const validRules=JSON.stringify([{fieldKey:'loan_reason',conditions:[{fieldKey:'category',operator:'EQ',value:'电脑'}]}]);
      await fill('条件数组 JSON',JSON.stringify([{fieldKey:'loan_reason',conditions:Array(9).fill({fieldKey:'category',operator:'EQ',value:'电脑'})}]));
      invalidBefore=result.api.length;await click('保存模板草稿');await wait(`document.body.innerText.includes('1—8项AND条件')`,'Ninth AND rejected');
      if(result.api.slice(invalidBefore).some(r=>r.method==='POST'&&r.path==='/api/v1/admin/templates'))throw new Error('Ninth AND reached template creation');
      await fill('条件数组 JSON',validRules);
      result.checks.push({name:'TASK10 management UI duplicate field and ninth AND rejected; sequential node reorder restored',status:'PASS'});
      await setControl(labelled('最少数量'),'1');await setControl(labelled('最多数量'),'2');
      await fill('条件数组 JSON',JSON.stringify([{fieldKey:'loan_reason',conditions:[{fieldKey:'category',operator:'EQ',value:'电脑'}]}]));
      await fill('变更原因','真实管理页六字段配置验证');await click('预览定义');await screenshot('01-template-ui-definition');
      let before=result.api.length;await click('保存模板草稿');await success('POST','/admin/templates$',before);
      await wait(`document.body.innerText.includes('模板草稿已保存')`);await fill('变更原因','发布真实管理页设备借用');before=result.api.length;await click('发布保存的草稿');await success('POST','/admin/templates/[0-9]+/publish$',before);await screenshot('02-template-published');
    });
    await check('TASK10 employee fills all six dynamic types, uploads real PNG and submits',async()=>{
      await logout();await login('owner');await click('设备借用真实浏览器',false);
      await fill('申请标题','Browser Equipment Loan');await fill('设备名称','Laptop A');await fill('借用原因','项目现场演示');await fill('借用数量','1');await fill('归还日期','2026-12-20');await setControl(labelled('设备类别'),'电脑');
      await click('保存草稿');await upload(labelled('借用凭证',0,'input[type=file]'));await submitAndRemember('CUSTOM');
    });
    await check('TASK10 sequential head and finance Web approval reaches APPROVED',()=>approveAll('CUSTOM','Browser Equipment Loan'));
    await check('TASK13 purchase two items two quotes, preview route and submit through real UI',async()=>{
      await logout();await login('owner');await click('申请 / 待办 / 已办');
      await setControl(`Array.from(document.querySelectorAll('select')).find(e=>e.checkVisibility()&&Array.from(e.options).some(o=>o.value==='PURCHASE'))`,'PURCHASE');await click('创建固定业务草稿');
      await fill('标题','Browser Purchase Loop');
      for(const [l,v] of [['申请原因','设备购置'],['到货日期','2026-12-20'],['部门或项目','真实浏览器'],['预算','100.00'],['选择说明','最低报价满足要求']]) await fill(l,v);
      const add=async n=>{const expr=`Array.from(document.querySelectorAll('button')).filter(e=>e.checkVisibility()&&e.textContent.trim()==='增加一行')[${n}]`;await wait(`!!(${expr})&&!(${expr}).matches(':disabled')`);await evaluate(`(()=>{(${expr}).click();return true})()`)};
      await add(0);await add(1);
      for(let i=0;i<2;i++)for(const [l,v]of [['名称','Device '+i],['规格','Standard'],['数量','1'],['单位','件'],['含税单价','25.00']])await setControl(labelled(l,i),v);
      for(let i=0;i<2;i++)for(const [l,v]of [['供应商','Supplier '+i],['报价日期','2026-12-01'],['整单含运费报价',i?'60.00':'50.00'],['报价依据','书面报价']])await setControl(labelled(l,i),v);
      const quoteKey=await evaluate(`Array.from(document.querySelectorAll('small')).filter(e=>e.checkVisibility()&&e.textContent.startsWith('稳定行键'))[2].textContent.replace('稳定行键','').trim()`);
      await fill('拟选报价行键',quoteKey);await click('保存并预览预计审批路径');await success('POST','/preview-route$');await screenshot('purchase-preview');await submitAndRemember('PURCHASE');
    });
    await check('TASK13 purchase two sequential browser approvals',()=>approveAll('PURCHASE','Browser Purchase Loop'));
    await check('TASK13 reimbursement three rows, real receipt upload and no-receipt exceptions',async()=>{
      await logout();await login('owner');await click('申请 / 待办 / 已办');
      await setControl(`Array.from(document.querySelectorAll('select')).find(e=>e.checkVisibility()&&Array.from(e.options).some(o=>o.value==='REIMBURSEMENT'))`,'REIMBURSEMENT');await click('创建固定业务草稿');
      await fill('标题','Browser Expense Loop');await fill('报销说明','项目费用');await fill('独立报销说明','独立现场费用');
      for(let i=0;i<2;i++)await click('增加一行');
      for(let i=0;i<3;i++){
        for(const [l,v]of [['类型 TRANSPORT','TRANSPORT'],['费用日期','2026-12-01'],['用途 / 出差目的','现场交通'],['金额','10.00']])await setControl(labelled(l,i),v);
        if(i>0){await evaluate(`(()=>{(${labelled('无票（与票据互斥）',i)}).click();return true})()`);await setControl(labelled('无票原因',i),'未开具票据，人工审核');}
      }
      await click('保存草稿');await setControl(labelled('本次所选每张票的票号',0),'BROWSER-001');await upload(labelled('添加该行附件',0,'input[type=file]'));
      await screenshot('expense-receipt-bound');
       let unbindBefore=result.api.length;await click('解绑本单附件');await success('DELETE','/bindings/[0-9]+$',unbindBefore);
       await wait(`!document.body.innerText.includes('正在加载或处理')`);await upload(labelled('添加该行附件',0,'input[type=file]'));
       result.checks.push({name:'TASK13 real receipt attachment unbound and re-uploaded in UI before submit',status:'PASS'});
       await submitAndRemember('REIMBURSEMENT');
    });
    await check('TASK13 reimbursement two sequential browser approvals',()=>approveAll('REIMBURSEMENT','Browser Expense Loop'));
    await check('TASK13 two independent real browser sessions stale draft409 and explicit per-field merge',async()=>{
      await logout();await login('owner');await click('申请 / 待办 / 已办');
      await setControl(`Array.from(document.querySelectorAll('select')).find(e=>e.checkVisibility()&&Array.from(e.options).some(o=>o.value==='TRAVEL'))`,'TRAVEL');await click('创建固定业务草稿');
      await fill('标题','Browser Conflict Draft');
      for(const [label,value]of [['出发地','Hangzhou'],['目的地','Shanghai'],['开始 UTC','2026-12-01T01:00:00Z'],['结束 UTC','2026-12-01T02:00:00Z'],['用途 / 出差目的','Independent conflict UI'],['预算','10.00']])await fill(label,value);
      let before=result.api.length;await click('保存草稿');await success('PUT','/draft$',before);await wait(`!document.body.innerText.includes('正在加载或处理')`);
      const primary=socket;let secondary,browser;
      try {
        const version=await(await fetch(`http://127.0.0.1:${input.debugPort}/json/version`)).json();
        browser=new WebSocket(version.webSocketDebuggerUrl);
        await new Promise((resolve,reject)=>{browser.onopen=resolve;browser.onerror=()=>reject(new Error('Browser CDP connection failed'))});
        browser.onmessage=primary.onmessage;socket=browser;
        const context=await call('Target.createBrowserContext');
        const target=await call('Target.createTarget',{url:'about:blank',browserContextId:context.browserContextId});
        const pages=await(await fetch(`http://127.0.0.1:${input.debugPort}/json/list`)).json();
        const page=pages.find(p=>p.id===target.targetId);if(!page)throw new Error('Independent browser context target absent');
        secondary=new WebSocket(page.webSocketDebuggerUrl);
        await new Promise((resolve,reject)=>{secondary.onopen=resolve;secondary.onerror=()=>reject(new Error('Secondary CDP connection failed'))});
        secondary.onmessage=primary.onmessage;socket=secondary;
        await call('Page.enable');await call('Runtime.enable');await call('Network.enable');await call('Page.navigate',{url:input.origin});
        await wait(`!!document.querySelector('input[autocomplete=username]')`);await login('owner');await click('申请 / 待办 / 已办');await click('我的申请');await click('Browser Conflict Draft',false);
        await fill('目的地','Beijing');before=result.api.length;await click('保存草稿');await success('PUT','/draft$',before);await wait(`!document.body.innerText.includes('正在加载或处理')`);
        socket=primary;await fill('目的地','Shenzhen');before=result.api.length;await click('保存草稿');
        await wait(`document.body.innerText.includes('409：保留输入和意见')`,'Stale UI conflict');
        if(!result.api.slice(before).some(r=>r.method==='PUT'&&r.status===409))throw new Error('Missing genuine stale HTTP409');
        if(await evaluate(`(${labelled('目的地')}).value`)!=='Shenzhen')throw new Error('Conflict discarded local input');
        await screenshot('conflict-local-retained');await click('读取服务器版本与附件（保留本地）');
        await wait(`document.body.innerText.includes('Beijing')&&document.body.innerText.includes('Shenzhen')`,'Per-field difference');
        await screenshot('conflict-per-field-difference','逐项合并');
        await evaluate(`(()=>{for(const e of document.querySelectorAll('select'))if(e.checkVisibility()&&Array.from(e.options).some(o=>o.value==='local')){e.value='local';e.dispatchEvent(new Event('change',{bubbles:true}))}return true})()`);
        await click('确认所有差异，采用服务器附件和版本（不保存）');before=result.api.length;await click('保存草稿');await success('PUT','/draft$',before);await screenshot('conflict-explicit-merge-saved');
        result.conflictDraftId=await evaluate(`JSON.parse(localStorage.getItem('approval.desktop.${input.ownerId}')).appId`);
      } finally {socket=primary;secondary?.close();browser?.close();}
    });
    if (result.runtimeExceptionCount !== 0) throw new Error('Unhandled browser runtime exception observed');
    result.verdict = 'PASS';
  } catch (error) {
    result.verdict = 'FAIL'; result.visibleErrors = await evaluate(`Array.from(document.querySelectorAll('[role=alert]')).filter(e=>e.checkVisibility()).map(e=>e.textContent.trim())`).catch(()=>[]);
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
