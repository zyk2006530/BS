import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { randomBytes } from 'k6/crypto';
const fixture=JSON.parse(open(__ENV.TASK15_FIXTURE));
const png=open(__ENV.TASK15_PNG,'b');
const warmup=Number(__ENV.TASK15_WARMUP), duration=Number(__ENV.TASK15_DURATION);
const interval=Number(__ENV.TASK15_INTERVAL);
export const options={scenarios:{load:{executor:'constant-vus',vus:20,duration:`${warmup+duration}s`,gracefulStop:'45s'}},summaryTrendStats:['avg','med','p(95)','max']};
function key(){const b=new Uint8Array(randomBytes(16));b[6]=(b[6]&15)|64;b[8]=(b[8]&63)|128;const x=Array.from(b,n=>n.toString(16).padStart(2,'0')).join('');return `${x.slice(0,8)}-${x.slice(8,12)}-${x.slice(12,16)}-${x.slice(16,20)}-${x.slice(20)}`;}
function active(){return Date.now()<exec.scenario.startTime+(warmup+duration)*1000;}
function call(category,method,path,body,expected=200,multipart=false){
 const started=Date.now(),phase=started-exec.scenario.startTime<warmup*1000?'warmup':'measurement';
 const requestKey=multipart?null:key();
 const headers={Authorization:`Bearer ${fixture.tokens.owner}`};
 if(!multipart){headers['Content-Type']='application/json';headers['Idempotency-Key']=requestKey;}
 const response=http.request(method,fixture.origin+'/api/v1'+path,multipart?body:JSON.stringify(body),{headers,timeout:'40s',redirects:0,tags:{name:category,phase}});
 let value=null,code=null;try{const parsed=response.json();value=parsed.data;code=parsed.code||null;}catch(_){}
 const integrity=category==='attachment.upload'?!!(value&&value.sha256===fixture.sha256&&Number(value.byteSize)===fixture.byte_size):null;
 const ok=response.status===expected&&(integrity!==false);
 console.log('TASK15_REQUEST '+JSON.stringify({phase,category,method,path,status:response.status,ok,ms:Date.now()-started,
   requestId:response.headers['X-Request-Id']||null,error_code:code,transport_error:response.error_code||null,
   request_key:requestKey,sha256_match:integrity,started_utc:new Date(started).toISOString()}));
 return ok?value:null;
}
export default function(){
 const began=Date.now();
 const created=call('setup.create','POST','/applications',{type:'TRAVEL'},201);
 if(created&&active()){
   const saved=call('setup.save','PUT',`/applications/${created.id}/draft`,{expectedVersion:created.rowVersion,title:'Attachment upload bind performance',remark:'',payload:fixture.travel});
   if(saved&&active()){
     const uploaded=call('attachment.upload','POST','/files',{file:http.file(png,'performance-noise.png','image/png')},201,true);
     if(uploaded&&active())call('attachment.bind','POST',`/applications/${created.id}/bindings`,{expectedVersion:saved.rowVersion,fileId:uploaded.fileId,purpose:'GENERAL'});
   }
 }
 const left=Math.min(began+interval*1000,exec.scenario.startTime+(warmup+duration)*1000)-Date.now();
 if(left>0)sleep(left/1000);
}
