import catalog from './tools.json' with {type:'json'};
export const tools = catalog.map(({tier,...tool})=>tool);
export const versions = ['2025-11-25','2025-06-18','2025-03-26'];
export const byName = new Map(catalog.map(t=>[t.name,t]));
export const views = new Set(['device_status','screenshot','get_screen','list_apps','wait_for_text']);
export const isObject = v=>v!==null && typeof v==='object' && !Array.isArray(v);
export function check(schema,value) {
  if (schema.type==='object') {
    if(!isObject(value)) return false;
    if((schema.required||[]).some(k=>!Object.hasOwn(value,k))) return false;
    return Object.entries(value).every(([k,v])=>schema.properties?.[k] ? check(schema.properties[k],v) : schema.additionalProperties!==false);
  }
  if(schema.type==='string' && (typeof value!=='string'||value.length>(schema.maxLength??4096))) return false;
  if(schema.type==='boolean' && typeof value!=='boolean') return false;
  if(schema.type==='integer' && (!Number.isSafeInteger(value)||value<(schema.minimum??-100000)||value>(schema.maximum??100000))) return false;
  if(schema.type==='array') {
    if(!Array.isArray(value)||value.length<(schema.minItems??0)||value.length>(schema.maxItems??20))return false;
    if(schema.items && !value.every(v=>check(schema.items,v)))return false;
  }
  return !schema.enum||schema.enum.includes(value);
}
export function validate(name,args) {
  const t=byName.get(name);
  if(!t||!check(t.inputSchema,args))return false;
  if(name==='run_steps')return args.steps.every(s=>s.tool!=='run_steps'&&validate(s.tool,s.args??{}));
  return true;
}
export const rpcError=(id,code,message)=>({jsonrpc:'2.0',id,error:{code,message}});
export const rpcResult=(id,result)=>({jsonrpc:'2.0',id,result});
export const toolError=(code,message)=>({isError:true,content:[{type:'text',text:code+': '+message}]});
export function token(prefix=''){return prefix+Array.from(crypto.getRandomValues(new Uint8Array(32)),n=>n.toString(16).padStart(2,'0')).join('')}
export function sixDigits(){let n;do{n=crypto.getRandomValues(new Uint32Array(1))[0]}while(n>=4294000000);return String(n%1000000).padStart(6,'0')}
export async function digest(value){return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(value))),n=>n.toString(16).padStart(2,'0')).join('')}
export async function pkce(v){const bytes=new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(v)));return btoa(String.fromCharCode(...bytes)).replaceAll('+','-').replaceAll('/','_').replace(/=+$/,'')}
export function redirectAllowed(s){try{if(typeof s!=='string'||s.length>500)return false;const u=new URL(s);return u.protocol==='https:'&&!u.username&&!u.password&&!u.hash}catch{return false}}
export const escapeHTML=s=>String(s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
