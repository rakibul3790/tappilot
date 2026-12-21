import {tools,versions,views,isObject,validate,rpcError,rpcResult,toolError,token,sixDigits,digest,pkce,redirectAllowed,escapeHTML} from './protocol.mjs';
const noStore={'Cache-Control':'no-store','X-Content-Type-Options':'nosniff','Referrer-Policy':'no-referrer'};
const json=(x,status=200,headers={})=>Response.json(x,{status,headers:{...noStore,...headers}});
const bad=(error,status=400)=>json({error},status);
const bearer=r=>r.headers.get('authorization')?.match(/^Bearer (\S+)$/i)?.[1]||'';
const equal=(a,b)=>{if(typeof a!=='string'||typeof b!=='string'||a.length!==b.length)return false;let diff=0;for(let i=0;i<a.length;i++)diff|=a.charCodeAt(i)^b.charCodeAt(i);return diff===0};
const hour=3600000, day=24*hour;
const fresh=(row)=>row&&row.expires>Date.now();
const blank=()=>({initialized:false,epoch:0,phone:null,setup:null,aiCode:null,ais:{},tokens:{},clients:{},requests:{},codes:{},daily:{date:'',count:0}});
const routeRE=/^\/d\/([a-f0-9]{64})(\/.*)?$/;
const metaRE=/^\/\.well-known\/(oauth-protected-resource|oauth-authorization-server)\/d\/([a-f0-9]{64})(?:\/mcp)?$/;
async function limitedBody(req,max=32768) {
  if(!req.body)return '';
  const reader=req.body.getReader(); let total=0;const chunks=[];
  try {while(true){const {value,done}=await reader.read();if(done)break;total+=value.byteLength;if(total>max){await reader.cancel();throw Error('body too large')}chunks.push(value)}}finally{reader.releaseLock()}
  const bytes=new Uint8Array(total);let off=0;for(const c of chunks){bytes.set(c,off);off+=c.length}return new TextDecoder().decode(bytes);
}
async function body(req){const result=JSON.parse(await limitedBody(req));if(!isObject(result))throw Error('object required');return result}
function page(title,message){return new Response('<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>'+escapeHTML(title)+'</title><h1>'+escapeHTML(title)+'</h1>'+message+'</html>',{headers:{...noStore,'Content-Type':'text/html; charset=utf-8','Content-Security-Policy':"default-src 'none'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'"}})}
import {createRemoteJWKSet,jwtVerify} from 'jose';
const keysets=new Map();
const hex=x=>typeof x==='string'&&/^[0-9a-f]{64}$/.test(x);
async function accounts(req,env,url){
  const {ACCESS_ISSUER:issuer,ACCESS_AUD:audience,ACCOUNT_SECRET:secret,BETA_EMAILS:emails}=env;
  const ready=url.origin==='https://tappilot-cloud.rakibislam.com'&&/^https:\/\/[a-z0-9-]+\.cloudflareaccess\.com$/.test(issuer)&&audience&&secret?.length>=32&&!!emails;
  if(url.pathname==='/app/status')return json({ready:!!ready});
  if(!ready)return bad('unavailable',503);
  const internal=(id,action,data)=>env.DEVICES.get(env.DEVICES.idFromName(id)).fetch(url.origin+'/d/'+id+'/internal/'+action,{method:'POST',body:JSON.stringify(data||{})});
  if(url.pathname==='/app/exchange'&&req.method==='POST'){
    const {id,code,verifier}=await body(req);
    if(![id,code,verifier].every(hex))return bad('invalid_request');
    return internal(id,'exchange',{hash:await digest(code),challenge:await pkce(verifier)});
  }
  if(!['/account','/account/login'].includes(url.pathname))return bad('not_found',404);
  const assertion=req.headers.get('Cf-Access-Jwt-Assertion');
  if(!assertion)return bad('sign_in_required',401);
  if(!keysets.has(issuer))keysets.set(issuer,createRemoteJWKSet(new URL(issuer+'/cdn-cgi/access/certs')));
  const verified=await jwtVerify(assertion,keysets.get(issuer),{issuer,audience,algorithms:['RS256'],requiredClaims:['exp','sub','email']}).catch(()=>null);
  const user=verified?.payload;
  if(!user?.sub||!user.email||!emails.toLowerCase().split(',').map(x=>x.trim()).includes(user.email.toLowerCase()))return bad('invitation_required',403);
  const id=await digest(JSON.stringify([secret,issuer,user.sub]));
  if(req.method==='POST'&&req.headers.get('origin')!==url.origin)return bad('wrong_origin',403);
  if(url.pathname==='/account'){
    if(req.method==='POST'){
      if((await limitedBody(req))!=='confirm=delete')return bad('confirmation_required');
      await internal(id,'delete');
      return page('TapPilot account removed','<p>Your phone and AI connections have been disconnected.</p><a href="/cdn-cgi/access/logout">Sign out</a>');
    }
    const info=await (await internal(id,'summary')).json();
    return page('TapPilot Cloud','<p>'+escapeHTML(user.email)+'</p><p>'+(info.paired?'Phone paired':'No phone paired')+' · '+info.clients+' AI connections</p><p>Requests today (UTC) · '+info.count+'</p><a href="/cdn-cgi/access/logout">Sign out</a><form method="post"><label><input type="checkbox" name="confirm" value="delete" required> Disconnect all devices and delete my relay data</label><button>Delete account</button></form>');
  }
  const state=url.searchParams.get('state'),challenge=url.searchParams.get('challenge');
  if(!hex(state)||!challenge||!/^[A-Za-z0-9_-]{43}$/.test(challenge))return bad('invalid_request');
  if(req.method==='GET')return page('Connect this phone?', '<p>'+escapeHTML(user.email)+'</p><p>Continue only if you started this from TapPilot on this phone. This will replace your previous phone and revoke all linked AI clients. Access starts off.</p><form method="post"><button name="approve" value="yes">Approve this phone</button></form>');
  if(req.method!=='POST'||await limitedBody(req)!=='approve=yes')return bad('approval_required',403);
  const code=token();
  const saved=await internal(id,'grant',{hash:await digest(code),challenge});
  if(!saved.ok)return bad('unavailable',503);
  return page('Finish in TapPilot','<p>Use this link on the same phone within two minutes.</p><a href="tappilotbeta://account/finish?id='+id+'&amp;state='+state+'&amp;code='+code+'">Return to TapPilot</a>');
}
export default {
  async fetch(req,env) {
    const url=new URL(req.url);
    if(url.pathname.startsWith('/app/')||url.pathname==='/account'||url.pathname.startsWith('/account/')){
      try{return await accounts(req,env,url)}catch{return bad('account_request_failed',400)}
    }
    if(url.pathname==='/healthz'&&req.method==='GET')return json({ok:true,service:'TapPilot closed beta'});
    if(url.pathname==='/admin/invites'&&req.method==='POST'){
      if(!env.BETA_ADMIN_SECRET||env.BETA_ADMIN_SECRET.length<32||!equal(await digest(bearer(req)),await digest(env.BETA_ADMIN_SECRET)))return bad('unauthorized',401);
      const id=token(), origin=url.origin, code=sixDigits();
      const base=origin+'/d/'+id;
      const stub=env.DEVICES.get(env.DEVICES.idFromName(id));
      const res=await stub.fetch(base+'/internal/setup',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({code})});
      if(!res.ok)return bad('invite_failed',503);
      return json({relay:base,code,expires_in:600},201);
    }
    const match=url.pathname.match(routeRE), meta=url.pathname.match(metaRE);
    if(!match&&!meta)return bad('not_found',404);
    const id=match?match[1]:meta[2];
    // The internal provisioning endpoint is never accessible via the public router.
    if(match?.[2]?.startsWith('/internal/'))return bad('not_found',404);
    return env.DEVICES.get(env.DEVICES.idFromName(id)).fetch(req);
  }
};
export class DeviceRelay {
  constructor(ctx,env){this.ctx=ctx;this.env=env;this.pending=null;this.approval=null;}
  async read(){return (await this.ctx.storage.get('state'))??blank()}
  async mutate(fn){return this.ctx.storage.transaction(async tx=>{const s=(await tx.get('state'))??blank();const value=fn(s);await tx.put('state',s);return value})}
  socket(){return this.ctx.getWebSockets('phone').find(ws=>ws.readyState===1)}
  send(ws,m){try{ws.send(JSON.stringify(m));return true}catch{return false}}
  closeAll(){for(const ws of this.ctx.getWebSockets('phone')){this.failPending(ws,'disconnected');try{ws.close(4001,'Connection ended')}catch{}}}
  failPending(ws,code){if(this.pending?.ws===ws)this.pending.finish(toolError(code,'Phone link ended. Read the screen before retrying.'));if(this.approval?.ws===ws)this.approval.finish(false)}
  async fetch(req){
    try{
      const url=new URL(req.url), match=url.pathname.match(routeRE), meta=url.pathname.match(metaRE), id=match?.[1]??meta?.[2], route=match?.[2]??'', base=url.origin+'/d/'+id;
      if(!id)return bad('not_found',404);
      if(route==='/internal/summary') {
        const s=await this.read();
        return json({paired:!!s.phone,clients:Object.keys(s.ais).length,count:s.daily.date===new Date().toISOString().slice(0,10)?s.daily.count:0});
      }
      if(route==='/internal/delete'){
        await this.mutate(s=>{const epoch=s.epoch+1;Object.assign(s,blank(),{epoch,login:null})});
        this.closeAll();return json({ok:true});
      }
      if(route==='/internal/grant'){
        const {hash,challenge}=await body(req);
        await this.mutate(s=>{s.login={hash,challenge,expires:Date.now()+120000}});
        return json({ok:true});
      }
      if(route==='/internal/exchange'){
        const {hash,challenge}=await body(req),plain=token('tpd_'),phone=await digest(plain);
        if(!fresh((await this.read()).login))return bad('invalid_grant',403);
        const ok=await this.mutate(s=>{
          if(!fresh(s.login)||!equal(s.login.hash,hash)||!equal(s.login.challenge,challenge))return false;
          const epoch=s.epoch+1,daily=s.daily;
          Object.assign(s,blank(),{epoch,daily,phone,initialized:true,login:null});
          return true;
        });
        if(!ok)return bad('invalid_grant',403);
        this.closeAll();return json({token:plain,relay:base,mcp_url:base+'/mcp'});
      }
      if(route==='/internal/setup'&&req.method==='POST'){
        const {code}=await body(req);if(!/^\d{6}$/.test(code))return bad('invalid_code');
        const hash=await digest(code);const ok=await this.mutate(s=>{if(s.initialized)return false;s.initialized=true;s.setup={hash,expires:Date.now()+600000,tries:0};return true});
        return ok?json({ok:true}):bad('conflict',409);
      }
      const state=await this.read();if(!state.initialized)return bad('not_found',404);
      if(meta?.[1]==='oauth-protected-resource')return json({resource:base+'/mcp',authorization_servers:[base],scopes_supported:['phone'],bearer_methods_supported:['header']});
      if(meta?.[1]==='oauth-authorization-server')return json({issuer:base,authorization_endpoint:base+'/authorize',token_endpoint:base+'/token',registration_endpoint:base+'/register',revocation_endpoint:base+'/revoke',response_types_supported:['code'],grant_types_supported:['authorization_code','refresh_token'],code_challenge_methods_supported:['S256'],token_endpoint_auth_methods_supported:['none'],scopes_supported:['phone']});
      if(route==='/phone/pair'&&req.method==='POST'){
        const v=await body(req), plain=token('tpd_'), hash=await digest(plain), codeHash=await digest(String(v.code??''));
        const ok=await this.mutate(s=>{if(!fresh(s.setup)||s.setup.tries>=5)return false;s.setup.tries++;if(!equal(s.setup.hash,codeHash))return false;s.phone=hash;s.setup=null;s.epoch++;s.aiCode=null;s.ais={};s.tokens={};s.requests={};s.codes={};return true});
        if(!ok)return bad('wrong_code');this.closeAll();return json({token:plain,app_name:'TapPilot',mcp_url:base+'/mcp',relay:base,version:'1.5.1-beta'});
      }
      if(route==='/phone/ws'&&req.headers.get('Upgrade')?.toLowerCase()==='websocket'){
        const phoneHash=await digest(bearer(req));if(!state.phone||!equal(state.phone,phoneHash))return bad('unauthorized',401);
        // Recheck after async hash; bind the socket to the current pairing epoch.
        const current=await this.read();if(!equal(current.phone,phoneHash))return bad('unauthorized',401);
        this.closeAll();const pair=new WebSocketPair(), [client,server]=Object.values(pair);
        this.ctx.acceptWebSocket(server,['phone']);server.serializeAttachment({epoch:current.epoch,mode:'off',base});
        this.send(server,{type:'welcome',server_time:Date.now(),app_name:'TapPilot',mcp_url:base+'/mcp'});
        return new Response(null,{status:101,webSocket:client});
      }
      if(route==='/register'&&req.method==='POST'){
        const v=await body(req), uris=v.redirect_uris;
        if(!state.phone||!Array.isArray(uris)||uris.length<1||uris.length>5||!uris.every(redirectAllowed)||('token_endpoint_auth_method' in v&&v.token_endpoint_auth_method!=='none'))return bad('invalid_client_metadata');
        const client_id=token('tpcl_'), client_name=String(v.client_name??'AI client').slice(0,80);
        const client={client_id,client_name,redirect_uris:uris,token_endpoint_auth_method:'none',grant_types:['authorization_code','refresh_token'],response_types:['code']};
        const ok=await this.mutate(s=>{if(!s.phone||Object.keys(s.clients).length>=20)return false;s.clients[client_id]=client;return true});
        return ok?json(client,201):bad('temporarily_unavailable',429);
      }
      if(route==='/authorize'&&req.method==='GET'){
        const p=Object.fromEntries(url.searchParams), c=state.clients[p.client_id];
        if(!state.phone||!c||!c.redirect_uris.includes(p.redirect_uri)||p.response_type!=='code'||p.code_challenge_method!=='S256'||!/^[A-Za-z0-9_-]{43}$/.test(p.code_challenge??'')||!p.state||p.state.length>1024||(p.resource&&p.resource!==base+'/mcp')||(p.scope&&p.scope!=='phone'))return bad('invalid_request');
        const rid=token('rq_');
        const ok=await this.mutate(s=>{for(const k in s.requests)if(!fresh(s.requests[k]))delete s.requests[k];if(Object.keys(s.requests).length>=10)return false;s.requests[rid]={client:p.client_id,redirect:p.redirect_uri,challenge:p.code_challenge,state:p.state,expires:Date.now()+600000,epoch:s.epoch};return true});
        if(!ok)return bad('temporarily_unavailable',429);
        return page('Connect TapPilot', '<p>Enter the one-time code shown in the TapPilot app. Then approve the connection on your own phone.</p><p>Client: '+escapeHTML(c.client_name)+'</p><form method="post"><input type="hidden" name="req" value="'+rid+'"><label>Sign-in code <input name="code" inputmode="numeric" pattern="[0-9]{6}" required maxlength="6" autocomplete="one-time-code"></label><button>Continue</button></form>');
      }
      if(route==='/authorize'&&req.method==='POST'){
        const p=new URLSearchParams(await limitedBody(req)), rid=p.get('req'), hash=await digest(p.get('code')??'');
        const r=await this.mutate(s=>{const a=s.requests[rid],c=s.aiCode;if(!fresh(a)||a.epoch!==s.epoch||!fresh(c)||c.tries>=5)return null;c.tries++;if(!equal(c.hash,hash))return null;s.aiCode=null;delete s.requests[rid];return a});
        if(!r)return page('Code not accepted','<p>Start the connection again and get a fresh code from your phone.</p>');
        const client=(await this.read()).clients[r.client], allowed=client&&await this.askApproval(client,req.signal,r.epoch);
        if(!allowed)return page('Connection not approved','<p>No AI access was granted.</p>');
        const plain=token('tpc_'), codeHash=await digest(plain), ai=token('ai_');
        const created=await this.mutate(s=>{if(!s.phone||s.epoch!==r.epoch||Object.keys(s.ais).length>=20)return false;const now=Date.now();for(const k in s.codes)if(!fresh(s.codes[k]))delete s.codes[k];s.ais[ai]={id:ai,name:client.client_name,kind:'oauth',created:now/1000};s.codes[codeHash]={ai,client:r.client,redirect:r.redirect,challenge:r.challenge,expires:now+120000};return true});
        if(!created)return bad('access_denied',403);
        const redirect=new URL(r.redirect);redirect.searchParams.set('code',plain);redirect.searchParams.set('state',r.state);return new Response(null,{status:303,headers:{...noStore,Location:redirect.toString()}});
      }
      if(route==='/token'&&req.method==='POST'){
        const p=new URLSearchParams(await limitedBody(req)), grant=p.get('grant_type'), client=p.get('client_id');
        if(!['authorization_code','refresh_token'].includes(grant)||!state.clients[client]||req.headers.has('Authorization'))return bad('invalid_client');
        if(p.get('resource')&&p.get('resource')!==base+'/mcp')return bad('invalid_target');
        const plain=p.get(grant==='authorization_code'?'code':'refresh_token')??'', hash=await digest(plain), verifier=p.get('code_verifier')??'';
        const challenge=grant==='authorization_code'&&/^[A-Za-z0-9._~-]{43,128}$/.test(verifier)?await pkce(verifier):null;
        const access=token('tpa_'), refresh=token('tpr_'), ah=await digest(access), rh=await digest(refresh);
        const ok=await this.mutate(s=>{const table=grant==='authorization_code'?s.codes:s.tokens, row=table[hash];
          if(!fresh(row)||row.client!==client||!s.ais[row.ai]||!s.phone)return false;
          if(grant==='authorization_code'&&(row.redirect!==p.get('redirect_uri')||!challenge||!equal(row.challenge,challenge)))return false;
          if(grant==='refresh_token'&&row.kind!=='refresh')return false;
          delete table[hash]; for(const k in s.tokens){const t=s.tokens[k];if(t.expires&&!fresh(t))delete s.tokens[k]}
          if(Object.keys(s.tokens).length>=100)return false;
          s.tokens[ah]={ai:row.ai,client,kind:'access',expires:Date.now()+hour};s.tokens[rh]={ai:row.ai,client,kind:'refresh',expires:Date.now()+30*day};return true});
        return ok?json({access_token:access,refresh_token:refresh,token_type:'Bearer',expires_in:3600,scope:'phone'}):bad('invalid_grant');
      }
      if(route==='/revoke'&&req.method==='POST'){
        const p=new URLSearchParams(await limitedBody(req)), hash=await digest(p.get('token')??'');
        const ai=await this.mutate(s=>{const t=s.tokens[hash];if(!t||t.client!==p.get('client_id'))return null;delete s.tokens[hash];return t.ai});
        if(ai)this.cancelAI(ai);return json({});
      }
      if(route==='/mcp'){
        if(req.method!=='POST')return new Response(null,{status:405,headers:{Allow:'POST'}});
        const hash=await digest(bearer(req)||req.headers.get('x-tappilot-key')||'');
        const s=await this.read(), ai=this.authorized(s,hash);
        if(!ai)return json({error:'unauthorized'},401,{'WWW-Authenticate':'Bearer resource_metadata="'+url.origin+'/.well-known/oauth-protected-resource/d/'+id+'/mcp", scope="phone"'});
        const m=await body(req);if(m.jsonrpc!=='2.0'||typeof m.method!=='string'||('id'in m&&typeof m.id!=='number'&&typeof m.id!=='string'))return json(rpcError(null,-32600,'Invalid request'));
        if(!('id'in m))return new Response(null,{status:202});
        const params=m.params??{};if(!isObject(params))return json(rpcError(m.id,-32602,'Invalid params'));
        if(m.method==='initialize')return json(rpcResult(m.id,{protocolVersion:versions.includes(params.protocolVersion)?params.protocolVersion:versions[0],capabilities:{tools:{listChanged:false}},serverInfo:{name:'TapPilot',version:'1.5.1-beta'},instructions:'Use only the phone owner’s authorized tools. Read the screen before acting. Never access passwords, PINs, OTPs or banking. Stop on denial or cancellation.'}));
        if(m.method==='ping')return json(rpcResult(m.id,{}));
        if(m.method==='tools/list')return json(rpcResult(m.id,{tools}));
        if(m.method!=='tools/call')return json(rpcError(m.id,-32601,'Method not found'));
        const args=params.arguments??{};if(!validate(params.name,args))return json(rpcResult(m.id,toolError('bad_arguments','Invalid tool arguments.')));
        // Smaller images reduce network and CPU use on the free-tier beta.
        if(params.name==='screenshot')args.max_size=Math.min(args.max_size??720,720);
        return json(rpcResult(m.id,await this.command(params.name,args,hash,req.signal)));
      }
      return bad('not_found',404);
    }catch{return bad('invalid_request')}
  }
  authorized(s,hash){const t=s.tokens[hash];return s.phone&&t&&['access','key'].includes(t.kind)&&(!t.expires||fresh(t))?s.ais[t.ai]:null}
  async askApproval(client,signal,epoch){
    const ws=this.socket();if(!ws||this.approval||ws.deserializeAttachment()?.epoch!==epoch||signal.aborted)return false;
    return new Promise(resolve=>{const id=token('approve_');const finish=value=>{if(this.approval?.id!==id)return;clearTimeout(timer);signal.removeEventListener('abort',abort);this.approval=null;resolve(value)};
      const abort=()=>finish(false),timer=setTimeout(abort,60000);this.approval={id,ws,finish};signal.addEventListener('abort',abort,{once:true});if(!this.send(ws,{type:'approve_ai',req_id:id,name:client.client_name,client_host:new URL(client.redirect_uris[0]).host,ttl_ms:55000}))finish(false);
    });
  }
  async command(name,args,hash,signal){
    if(this.pending)return toolError('busy','Phone is already handling a command.');
    const auth=await this.mutate(s=>{
      const ai=this.authorized(s,hash);if(!ai)return null;
      const date=new Date().toISOString().slice(0,10);if(s.daily.date!==date)s.daily={date,count:0};
      if(s.daily.count>=300)return false;s.daily.count++;return {ai,epoch:s.epoch};
    });
    if(!auth)return toolError(auth===false?'rate_limited':'unauthorized','Access unavailable or daily beta limit reached.');
    const ws=this.socket(), a=ws?.deserializeAttachment();
    if(!ws||a?.epoch!==auth.epoch)return name==='device_status'?{content:[{type:'text',text:'{"online":false}'}],isError:false}:toolError('phone_offline','Phone disconnected.');
    if(name!=='device_status'&&(a.mode==='off'||(!views.has(name)&&a.mode!=='control')))return toolError('view_only','Phone has not enabled the required mode.');
    if(this.pending||signal.aborted)return toolError('busy','Command cancelled or phone busy.');
    return new Promise(resolve=>{
      const id=token('cmd_');let timer;const deadline=Date.now()+90000;
      const finish=value=>{if(this.pending?.id!==id)return;clearTimeout(timer);signal.removeEventListener('abort',abort);this.pending=null;resolve(value)};
      const abort=()=>{this.send(ws,{type:'cancel',id});finish(toolError('cancelled','Command ended. Check the phone before retrying.'))};
      const schedule=ms=>{clearTimeout(timer);timer=setTimeout(abort,Math.max(0,Math.min(ms,deadline-Date.now())))};
      this.pending={id,ws,name,ai:auth.ai.id,finish,schedule,abort};signal.addEventListener('abort',abort,{once:true});
      const ttl=name==='wake_phone'?70000:name==='run_steps'?45000:name==='wait_for_text'?35000:15000;schedule(ttl);
      if(!this.send(ws,{type:'cmd',id,tool:name,args,ai:{id:auth.ai.id,name:auth.ai.name},sent_at:Date.now(),ttl_ms:ttl}))abort();
    });
  }
  cancelAI(ai){if(this.pending?.ai===ai)this.pending.abort()}
  async webSocketMessage(ws,raw){
    if(typeof raw!=='string'||raw.length>12_000_000)return;let m;try{m=JSON.parse(raw)}catch{return}if(!isObject(m))return;
    const a=ws.deserializeAttachment(),s=await this.read();if(!a||!s.phone||s.epoch!==a.epoch){try{ws.close(4001,'Unpaired')}catch{}return}
    if(m.type==='ping'){this.send(ws,{type:'pong',t:m.t});return}
    if(m.type==='state'){a.mode=['off','view','control'].includes(m.mode)?m.mode:'off';ws.serializeAttachment(a);if(a.mode!=='control'&&this.pending?.ws===ws&&(a.mode==='off'||!views.has(this.pending.name)))this.pending.abort();return}
    if(m.type==='approve_ai_result'&&this.approval?.ws===ws&&this.approval.id===m.req_id){this.approval.finish(m.allow===true);return}
    if(this.pending?.ws===ws&&this.pending.id===m.id){
      if(m.type==='progress'&&['awaiting_approval','paused'].includes(m.status))this.pending.schedule(m.status==='awaiting_approval'?50000:20000);
      if(m.type==='result'){
        if(m.ok!==true){this.pending.finish(toolError(String(m.error?.code??'failed').slice(0,80),String(m.error?.message??'Phone failed.').slice(0,512)));return}
        const content=[{type:'text',text:JSON.stringify(m.data??{})}];if(typeof m.image_b64==='string'&&m.image_b64.length<11_000_000&&m.mime==='image/jpeg')content.push({type:'image',data:m.image_b64,mimeType:'image/jpeg'});
        this.pending.finish({isError:false,content});
      }
    }
    if(m.type==='rpc'){
      try{const data=await this.phoneRpc(m.method,isObject(m.params)?m.params:{},a);this.send(ws,{type:'rpc_result',rid:m.rid,ok:true,data});if(m.method==='unpair')this.closeAll()}
      catch{this.send(ws,{type:'rpc_result',rid:m.rid,ok:false,error:{code:'not_available',message:'Request unavailable.'}})}
    }
  }
  async phoneRpc(method,p,a){
    const name=String(p.name??'AI').slice(0,60), code=sixDigits(), key=token('tpk_'), id=token('ai_'), keyHash=await digest(key), codeHash=await digest(code);
    let revoked=null;
    const result=await this.mutate(s=>{
      if(!s.phone||s.epoch!==a.epoch)return null;
      if(method==='new_ai_code'){s.aiCode={hash:codeHash,tries:0,expires:Date.now()+300000};return {code,expires_in:300,mcp_url:a.base+'/mcp'}}
      if(method==='list_ais')return {ais:Object.values(s.ais)};
      if(method==='create_key'&&Object.keys(s.ais).length<20){s.ais[id]={id,name,kind:'key',created:Date.now()/1000};s.tokens[keyHash]={ai:id,kind:'key'};return {id,name,key,mcp_url:a.base+'/mcp'}}
      if(method==='rename_ai'&&s.ais[p.id]){s.ais[p.id].name=name;return {ok:true}}
      if(method==='revoke_ai'){if(!s.ais[p.id])return {revoked:false};revoked=p.id;delete s.ais[p.id];for(const k in s.tokens)if(s.tokens[k].ai===p.id)delete s.tokens[k];for(const k in s.codes)if(s.codes[k].ai===p.id)delete s.codes[k];return {revoked:true}}
      if(method==='unpair'){s.login=null;s.phone=null;s.epoch++;s.ais={};s.tokens={};s.clients={};s.requests={};s.codes={};s.aiCode=null;s.setup=null;return {ok:true}}
      return null;
    });
    if(revoked)this.cancelAI(revoked);if(!result)throw Error('not available');return result;
  }
  webSocketClose(ws){this.failPending(ws,'phone_offline')}
  webSocketError(ws){this.failPending(ws,'phone_offline');try{ws.close(1011,'Connection error')}catch{}}
}
