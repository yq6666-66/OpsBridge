import {defineStore} from 'pinia'
import {computed, ref} from 'vue'
import {ElMessage} from 'element-plus'

export const roles = {
 chief:['CHIEF','运维主管'], chief2:['CHIEF','主管 02'], patrol:['PATROL','巡检员'], tech:['TECH','维修员'],
 store:['STORE','仓管员'], qa:['QA','验收员'], admin:['ADMIN','系统管理员']
}
export type Account = keyof typeof roles
type User = {username:string,name:string,role:string,enabled:boolean,mustChange?:boolean,department?:string,site?:string,area?:string,extra?:string,warehouse?:string,price?:boolean,importUntil?:string}
type Session = {csrf:string,user:User|null,demo:boolean}
export type Device = {code:string,name:string,model:string,area:string,status:string}
export type Task = {id:number,deviceCode:string,assignee:string,period:string,status:string,remark:string}
export type Order = {id:number,no:string,deviceCode:string,description:string,category:string,status:string,
 priority?:string,estimate?:number,reviewRound?:number,orderType?:string,reporter:string,assignee:string|null,version:number,createdAt:string}
export type Picking = {warehouse:string,id:number,orderId:number,partCode:string,bin:string,qty:number,status:string,issueNo:string|null,items:{partCode:string,bin:string,qty:number}[]}
type Workspace = {
 scope?:{site:string,area:string,extra:string|null},priceAccess?:boolean,
 users:User[],devices:Device[],tasks:Task[],orders:Order[],
 events:{orderId:number,actor:string,action:string,note:string,createdAt:string}[],
 parts:{code:string,name:string,unit:string,spec:string}[],
 warehouses?:string[],
 stock:{warehouse:string,partCode:string,bin:string,qty:number,threshold:number}[],
 ledger:{warehouse:string,voucher:string,partCode:string,bin:string,delta:number,price:number,kind:string,actor:string,createdAt:string}[],
 pickings:Picking[],categories:{name:string,enabled:boolean}[],
 audit:{actor:string,requestId:string,route:string,status:number,createdAt:string}[],inbox:{id:number,title:string,orderId:number|null,done:boolean,seen:boolean,createdAt:string}[]
}
const empty=():Workspace=>({users:[],devices:[],tasks:[],orders:[],events:[],parts:[],stock:[],ledger:[],pickings:[],categories:[],inbox:[],audit:[]})
export function stamp(s:string) {
 if(!s) return '—'
 const dt=new Date(s)
 if(!Number.isFinite(dt.valueOf())) return s
 return dt.toLocaleString('sv-SE',{timeZone:'Asia/Shanghai',hour12:false})
}
export const today=()=>stamp(new Date().toISOString()).slice(0,10)
export const tone=(s:string)=>/通过|正常|已验收|已出库|运行|已报修|已办/.test(s)?'ok':/退回|驳回|异常|预警|停机/.test(s)?'bad':/待|检修/.test(s)?'warn':/撤回|禁用/.test(s)?'gray':'blue'
export class ApiError extends Error {
 constructor(public status:number,msg:string,public code?:string){super(msg)}
}
export function feedback(e:unknown){
 return e instanceof ApiError?e.message:'连接失败，请检查服务状态后重试'
}
export const useOps=defineStore('ops',()=>{
 const session=ref<Session>({user:null,demo:false,csrf:''})
 const db=ref(empty()), error=ref(''), loading=ref(false),ready=ref(false), busy=ref(false)
 const user=computed(()=>session.value.user), role=computed(()=>user.value?.role||'')
 let request=0, generation=0
 function clear(){
  generation++;request++;db.value=empty();session.value.user=null
 }
 async function call<T=unknown>(path:string,data?:unknown,key?:string,file=false):Promise<T>{
  const identity=generation
  const headers:Record<string,string>={}
  let res:Response
  if(key)headers['Idempotency-Key']=key
  if(data!==undefined){
   headers['X-CSRF-TOKEN']=session.value.csrf
   headers['Idempotency-Key']=key||crypto.randomUUID()
   if(!(data instanceof FormData || data instanceof URLSearchParams))headers['Content-Type']='application/json'
  }
  try {
   res=await fetch('/api/v1'+path,{
    method:data===undefined?'GET':'POST',headers,signal:AbortSignal.timeout(20000),cache:'no-store',
    body:data instanceof FormData || data instanceof URLSearchParams?data:JSON.stringify(data)
   })
  } catch {
   throw new ApiError(0,data!==undefined?'未收到办理结果，请先刷新核对原单。':'连接失败，请检查后端是否已启动。')
  }
  const result=file&&res.ok?await res.blob():await res.json().catch(()=>null)
  if(identity!==generation)throw new ApiError(409,'登录身份已变更，请重新查询')
  if(!res.ok){
   if(res.status===401 || (res.status===403 && path==='/workspace'))clear()
   throw new ApiError(res.status,result?.message||({401:'请重新登录',403:'权限已变更，请重新核对授权'} as Record<number,string>)[res.status]||'服务暂不可用，请稍后再试',result?.code)
  }
  return result as T
 }
 async function refresh(){
  const rev=++request
  loading.value=true
  try{
   const ws=await call<Workspace>('/workspace')
   if(rev!==request)return
   if(!ws?.devices)throw new ApiError(502,'暂时无法读取工作区')
   db.value={...empty(),...ws}
   error.value=''
  }catch(e){if(rev===request || !user.value)error.value=feedback(e)}
  finally{if(rev===request||!user.value)loading.value=false}
 }
 async function boot(account?:string, password='',auto=false){
  if(busy.value)return
  busy.value=true;error.value=''
  try{
   const current=await call<Session>('/session')
   if(!current?.csrf)throw new ApiError(502,'连接失败，请检查服务及代理配置')
   session.value=current
   if(account&&current.user){
    await call('/logout',{})
    clear()
    session.value=await call<Session>('/session')
   }
   const target=account||(auto&&session.value.demo&&!session.value.user?'chief':'')
   if(target){
    await call('/login',new URLSearchParams({username:target,password:session.value.demo?'local-demo':password}))
    session.value=await call<Session>('/session')
    if(!user.value)throw new ApiError(401,'登录失败，请核对账号和密码')
   }
   if(user.value&&!user.value.mustChange)await refresh()
  }catch(e){error.value=feedback(e)}
  finally{ready.value=true;busy.value=false}
 }
 async function logout(){
  if(busy.value)return
  busy.value=true
  try{await call('/logout',{});clear();error.value=''}
  catch(e){error.value=feedback(e)}
  finally{busy.value=false}
 }
 const name=(id?:string|null)=>db.value.users.find(u=>u.username===id)?.name||id||'未分配'
 const device=(code:string)=>db.value.devices.find(d=>d.code===code)
 const part=(code:string)=>db.value.parts.find(p=>p.code===code)
 const order=(id:number)=>db.value.orders.find(o=>o.id===id)
 const unread=computed(()=>db.value.inbox.filter(m=>!m.seen).length)
 const queue=computed(()=>db.value.inbox.filter(m=>!m.done))
 async function commit<T=unknown>(path:string,data:unknown,key?:string){
  const result=await call<T>(path,data,key)
  await refresh()
  if(!error.value){
   ElMessage.closeAll()
   const resultText=String((result as {result?:unknown})?.result||'')
   ElMessage.success('已提交'+(resultText?' · '+resultText:'，工作区已更新'))
  }
  return result
 }
 return {session,db,user,role,error,loading,ready,busy,boot,logout,refresh,call,commit,name,device,order,part,unread,queue}
})
