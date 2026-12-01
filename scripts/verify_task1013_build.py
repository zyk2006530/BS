from pathlib import Path
p=Path(__file__).parent
s=(p/'verify_task13_browser.py').read_text(encoding='utf-8')
s=s.replace('verify_task13_browser.cjs','verify_task1013_browser.cjs').replace('task13-browser','task1013-browser').replace('TASK13 browser smoke','TASK1013 browser validation')
s=s.replace('TASK-13 desktop browser smoke','TASK-10/13 real desktop UI business loops and conflict')
s=s.replace('"screenshots": str(args.screenshots.resolve())}', '"screenshots": str(args.screenshots.resolve()), "financeId": fixture.state["finance_id"], "attachment": str((Path(temp) / "fixture.png").resolve())}')
s=s.replace('input_data = {', 'from verify_task060708_mysql import PNG\n            (Path(temp) / "fixture.png").write_bytes(PNG)\n            input_data = {')
a=s.index('            draft = str(ui.get('); b=s.index('            outcome = 0',a)
s=s[:a]+'''            ids = ui.get("applications", {})
            require(set(ids) == {"CUSTOM", "PURCHASE", "REIMBURSEMENT"}, "Missing browser-created application identities")
            reader_password = fixture.state['password']
            fixture.sql(f"CREATE USER 'browser_evidence'@'%' IDENTIFIED BY '{reader_password}'")
            fixture.sql("GRANT SELECT ON approval.* TO 'browser_evidence'@'%'")
            artifact['read_only_sql'] = []
            def read_scalar(sql):
                artifact['read_only_sql'].append(sql)
                return h.scalar(sql, user='browser_evidence', password=reader_password)
            artifact["database_reader"] = "browser_evidence; SELECT only on isolated approval.*"
            artifact["database_assertions"] = []
            artifact["database_snapshots"] = {}
            for kind, aid in ids.items():
                require(str(aid).isdecimal(), "Invalid browser application ID")
                require(read_scalar(f"SELECT CONCAT(type,':',status) FROM application WHERE id={aid}") == kind + ':APPROVED', "Browser application did not reconcile as approved")
                require(read_scalar(f"SELECT COUNT(*) FROM approval_record WHERE application_id={aid} AND action='APPROVE'") == '2', "Two browser approvals missing")
                snapshot = json.loads(read_scalar(f"SELECT form_snapshot FROM flow_instance WHERE application_id={aid}"))
                artifact["database_snapshots"][kind] = snapshot
                artifact["database_assertions"].append(kind + " browser-created, submitted and approved through two nodes")
            purchase_id, expense_id = ids['PURCHASE'], ids['REIMBURSEMENT']
            require(read_scalar(f"SELECT COUNT(*) FROM purchase_item WHERE application_id={purchase_id}") == '2', 'Purchase must have two formal items')
            require(read_scalar(f"SELECT COUNT(*) FROM supplier_quote WHERE application_id={purchase_id}") == '2', 'Purchase must have two formal quotes')
            require(read_scalar(f"SELECT COUNT(*) FROM expense_item WHERE application_id={expense_id}") == '3', 'Expense must have three formal items')
            require(read_scalar(f"SELECT CAST(amount AS CHAR) FROM application WHERE id={purchase_id}") == '50.00', 'Purchase total differs')
            require(read_scalar(f"SELECT CAST(amount AS CHAR) FROM application WHERE id={expense_id}") == '30.00', 'Expense total differs')
            require(read_scalar(f"SELECT COUNT(*) FROM file_binding WHERE application_id={expense_id} AND expense_item_id IS NOT NULL AND draft_target_key IS NULL") == '1', 'Receipt did not map to formal expense item')
            conflict_id = str(ui.get('conflictDraftId', ''))
            require(conflict_id.isdecimal(), 'Conflict draft ID missing')
            require(read_scalar(f"SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.destination')) FROM application_draft WHERE application_id={conflict_id}") == 'Shenzhen', 'Explicit local merge not persisted')
            from verify_task060708_mysql import binary_request
            artifact['attachment_checks'] = []
            for kind in ['CUSTOM', 'REIMBURSEMENT']:
                app_id = ids[kind]
                expected_purpose = 'CUSTOM_FIELD' if kind == 'CUSTOM' else 'EXPENSE_RECEIPT'
                require(read_scalar(f"SELECT COUNT(*) FROM file_binding WHERE application_id={app_id} AND purpose='{expected_purpose}'") == '1', 'Expected exactly one real uploaded binding')
                file_id = read_scalar(f"SELECT file_id FROM file_binding WHERE application_id={app_id}")
                require(file_id.isdecimal(), 'Invalid uploaded file ID')
                for operation in ['preview', 'download']:
                    response = expect(binary_request(app, 'GET', f'/files/{file_id}/{operation}?applicationId={app_id}', fixture.state['owner_token']), 200)
                    require(response.data == PNG, 'Stored attachment bytes differ from uploaded PNG')
                artifact['attachment_checks'].append(kind + ': one real UI upload bound; owner preview/download200 with exact PNG bytes')
            require(read_scalar(f"SELECT receipt_number FROM file_binding WHERE application_id={expense_id}") == 'BROWSER-001', 'Receipt number lost')
            artifact['database_assertions'].extend(['purchase 2 formal items and 2 formal quotes', 'reimbursement 3 formal items', 'two-session stale409 explicit local choice persisted Shenzhen'])
''' + s[b:]
s=s.replace('fixture.workflow_checks()', '''from verify_task03_mysql import expect
            policy = {'schemaVersion': 1, 'purchaseThreshold': '5000.00', 'travelThreshold': '20000.00',
                'reimbursementThreshold': '5000.00', 'timeoutHours': 24, 'maxFileBytes': '10485760',
                'maxFiles': 20, 'maxTotalBytes': '104857600',
                'finance': {'primaryUserId': fixture.state['finance_id'], 'backupUserId': fixture.state['finance2_id']},
                'enterprise': {'primaryUserId': fixture.state['manager_id'], 'backupUserId': fixture.state['manager2_id']},
                'departments': [{'departmentId': '1', 'backupUserId': fixture.state['head2_id']}]}
            candidate = expect(fixture.req('POST', '/admin/policy-versions', {'expectedConfigVersion': fixture.config(),
                'reason': 'Independent browser fixture', 'definition': policy}, actor='admin'),201).data
            pid = candidate.get('id',candidate.get('policyVersionId'))
            expect(fixture.req('POST',f'/admin/policy-versions/{pid}/publish',{'expectedConfigVersion': fixture.config(),
                'reason': 'Independent browser fixture'},actor='admin'),200)''')
s=s.replace('timeout=240','timeout=540')
(p/'verify_task1013_browser.py').write_text(s,encoding='utf-8')
s=(p/'verify_task13_browser.cjs').read_text(encoding='utf-8')
a=s.index("    await check('real Web login"); b=s.index('    if (result.runtimeExceptionCount',a)
s=s[:a]+(p/'verify_task1013_steps.txt').read_text(encoding='utf-8')+(p/'verify_task1013_conflict.txt').read_text(encoding='utf-8')+s[b:]
s=s.replace("if (r.url.startsWith(input.origin + '/api/')) requests.set(message.params.requestId, { method: r.method, path: new URL(r.url).pathname });", """if (r.url.startsWith(input.origin + '/api/')) {
          const entry={ method:r.method,path:new URL(r.url).pathname };
          if(!entry.path.includes('/auth/') && r.postData?.startsWith('{')) {try{entry.requestBody=JSON.parse(r.postData)}catch{}}
          if(!entry.path.includes('/auth/')) entry.idempotencyKey=r.headers['Idempotency-Key']||r.headers['idempotency-key'];
          requests.set(message.params.requestId,entry);
        }""")
s=s.replace("if (request) result.api.push({ ...request, status: message.params.response.status });", """if (request) {
          request.status=message.params.response.status;
          request.requestId=message.params.response.headers['X-Request-Id']||message.params.response.headers['x-request-id'];
          result.api.push(request);
        }
      } else if(message.method==='Network.loadingFinished') {
        const request=requests.get(message.params.requestId);
        if(request && /\\/(applications|tasks|admin\\/templates)(\\/|$)/.test(request.path)) {
          call('Network.getResponseBody',{requestId:message.params.requestId}).then(body=>{try{request.responseBody=JSON.parse(body.body)}catch{}}).catch(()=>{});
        }""")
s=s.replace("new Error('CDP protocol error')", "new Error('CDP protocol error: '+message.error.message)")
s=s.replace('!e.disabled','!e.matches(\':disabled\')')
s=s.replace("result.verdict = 'FAIL';", "result.verdict = 'FAIL'; result.visibleErrors = await evaluate(`Array.from(document.querySelectorAll('[role=alert]')).filter(e=>e.checkVisibility()).map(e=>e.textContent.trim())`).catch(()=>[]);")
(p/'verify_task1013_browser.cjs').write_text(s,encoding='utf-8')
