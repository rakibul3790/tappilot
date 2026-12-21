import test from 'node:test';
import assert from 'node:assert/strict';
import worker,{DeviceRelay} from '../src/worker.mjs';
import {validate,digest,pkce,tools} from '../src/protocol.mjs';

class Store {value; async get(){return structuredClone(this.value)} async put(_,v){this.value=structuredClone(v)} async transaction(fn){return fn(this)}}
const devices=new Map();
const env={BETA_ADMIN_SECRET:'test-secret-not-for-deployment-1234567890',DEVICES:{idFromName:n=>n,get(n){if(!devices.has(n)){const ctx={storage:new Store(),getWebSockets:()=>[]};const obj=new DeviceRelay(ctx,{});devices.set(n,obj)}return {fetch:(r,init)=>devices.get(n).fetch(r instanceof Request?r:new Request(r,init))}}}};
const request=(path,opts={})=>worker.fetch(new Request(path.startsWith('http')?path:'https://beta.example'+path,opts),env);
async function invite(){const r=await request('/admin/invites',{method:'POST',headers:{Authorization:'Bearer '+env.BETA_ADMIN_SECRET}});assert.equal(r.status,201);return r.json()}
async function pair(inv){const res=await request(inv.relay+'/phone/pair',{method:'POST',body:JSON.stringify({code:inv.code})});assert.equal(res.status,200);return res.json()}
const mcp=(base,key,m)=>request(base+'/mcp',{method:'POST',headers:{Authorization:'Bearer '+key},body:JSON.stringify(m)});
const obj=base=>devices.get(base.split('/').at(-1));
test('catalog and argument validation',()=>{assert.equal(tools.length,19);assert.equal(validate('tap',{x:1,y:2}),true);assert.equal(validate('tap',{x:'1',y:2}),false);assert.equal(validate('run_steps',{steps:[{tool:'tap',args:{x:'1'}}]}),false);assert.equal(validate('run_steps',{steps:[{tool:'wake_phone'}]}),false)});
test('admin-only invitation and single-use pairing',async()=>{assert.equal((await request('/admin/invites',{method:'POST'})).status,401);const i=await invite();assert.equal((await request(i.relay+'/internal/setup',{method:'POST',body:JSON.stringify({code:'123456'})})).status,404);await pair(i);assert.equal((await request(i.relay+'/phone/pair',{method:'POST',body:JSON.stringify({code:i.code})})).status,400)});
test('wrong setup code cannot be brute forced after five failures',async()=>{const i=await invite();let wrong=i.code==='000000'?'000001':'000000';for(let n=0;n<5;n++)assert.equal((await request(i.relay+'/phone/pair',{method:'POST',body:JSON.stringify({code:wrong})})).status,400);assert.equal((await request(i.relay+'/phone/pair',{method:'POST',body:JSON.stringify({code:i.code})})).status,400)});
test('isolated device access and revocation',async()=>{const a=await invite(),b=await invite();await pair(a);await pair(b);const relay=obj(a.relay), attachment={epoch:1,base:a.relay};const k=await relay.phoneRpc('create_key',{name:'Owner AI'},attachment);const msg={jsonrpc:'2.0',id:1,method:'tools/list'};assert.equal((await mcp(a.relay,k.key,msg)).status,200);assert.equal((await mcp(b.relay,k.key,msg)).status,401);await relay.phoneRpc('revoke_ai',{id:k.id},attachment);assert.equal((await mcp(a.relay,k.key,msg)).status,401)});
test('unpair invalidates all device access',async()=>{const a=await invite();await pair(a);const relay=obj(a.relay), attachment={epoch:1,base:a.relay};const k=await relay.phoneRpc('create_key',{name:'Owner AI'},attachment);await relay.phoneRpc('unpair',{},attachment);assert.equal((await mcp(a.relay,k.key,{jsonrpc:'2.0',id:1,method:'tools/list'})).status,401);await assert.rejects(relay.phoneRpc('create_key',{},attachment))});
test('protected resource and authorization metadata scoped to device',async()=>{const i=await invite();await pair(i);const path=new URL(i.relay).pathname;const pr=await request('/.well-known/oauth-protected-resource'+path+'/mcp');assert.equal((await pr.json()).resource,i.relay+'/mcp');const as=await request('/.well-known/oauth-authorization-server'+path);assert.equal((await as.json()).issuer,i.relay)});
test('OAuth authorization code requires owner approval and PKCE',async()=>{const i=await invite();await pair(i);const r=obj(i.relay);const reg=await request(i.relay+'/register',{method:'POST',body:JSON.stringify({redirect_uris:['https://client.example/cb'],client_name:'Test AI'})});assert.equal(reg.status,201);const c=await reg.json();const verifier='v'.repeat(64), challenge=await pkce(verifier);
const auth=new URL(i.relay+'/authorize');auth.search=new URLSearchParams({client_id:c.client_id,redirect_uri:'https://client.example/cb',response_type:'code',code_challenge_method:'S256',code_challenge:challenge,state:'client-state',scope:'phone'});
const page=await request(auth.toString());assert.equal(page.status,200);const rid=(await page.text()).match(/name="req" value="([^"]+)"/)[1];
const p=await r.phoneRpc('new_ai_code',{}, {epoch:1,base:i.relay});
r.askApproval=async()=>true; // socket integration separately requires Wrangler runtime
const result=await request(i.relay+'/authorize',{method:'POST',body:new URLSearchParams({req:rid,code:p.code})});assert.equal(result.status,303);
const code=new URL(result.headers.get('location')).searchParams.get('code');
const grant={grant_type:'authorization_code',client_id:c.client_id,redirect_uri:'https://client.example/cb',code};
assert.equal((await request(i.relay+'/token',{method:'POST',body:new URLSearchParams({...grant,code_verifier:'x'.repeat(64)})})).status,400);
const exchange=await request(i.relay+'/token',{method:'POST',body:new URLSearchParams({...grant,code_verifier:verifier})});assert.equal(exchange.status,200);const t=await exchange.json();
assert.equal((await request(i.relay+'/token',{method:'POST',body:new URLSearchParams({...grant,code_verifier:verifier})})).status,400);
assert.equal((await mcp(i.relay,t.access_token,{jsonrpc:'2.0',id:1,method:'tools/list'})).status,200);
const refresh=await request(i.relay+'/token',{method:'POST',body:new URLSearchParams({grant_type:'refresh_token',client_id:c.client_id,refresh_token:t.refresh_token})});assert.equal(refresh.status,200);
assert.equal((await request(i.relay+'/token',{method:'POST',body:new URLSearchParams({grant_type:'refresh_token',client_id:c.client_id,refresh_token:t.refresh_token})})).status,400);
});
test('phone state enforces Off/View, then authorized command and cancellation',async()=>{
  const i=await invite();await pair(i);const r=obj(i.relay),a={epoch:1,base:i.relay,mode:'off'};
  const sent=[];const ws={readyState:1,deserializeAttachment:()=>a,serializeAttachment:v=>Object.assign(a,v),send:x=>sent.push(JSON.parse(x))};
  r.ctx.getWebSockets=()=>[ws];const k=await r.phoneRpc('create_key',{name:'Owner AI'},a),h=await digest(k.key);
  assert.equal((await r.command('tap',{x:2,y:2},h,new AbortController().signal)).isError,true);
  a.mode='view';assert.equal((await r.command('tap',{x:2,y:2},h,new AbortController().signal)).isError,true);
  a.mode='control';const signal=new AbortController(),pending=r.command('tap',{x:2,y:2},h,signal.signal);
  while(!sent.length)await new Promise(resolve=>setTimeout(resolve,1));
  assert.equal(sent[0].type,'cmd');signal.abort();assert.equal((await pending).isError,true);assert.equal(sent[1].type,'cancel');
});
