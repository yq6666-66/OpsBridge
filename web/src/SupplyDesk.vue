<script setup lang="ts">
import {computed,onMounted,reactive,ref} from 'vue'
import {ApiError,feedback,stamp,tone,useOps} from './store'
import {ElMessageBox} from 'element-plus'

type Order={id:number,version:number,status:string,partCode:string,qty:number,received:number,applicant:string,
 source:string,target:string,fromBin:string,toBin:string,sender?:string,amount?:number,receivedAmount?:number,
 supplier?:string,price?:number,warehouse:string,bin:string,createdAt:string}
type Event={version:number,action:string,actor:string,qty:number,amount?:number,note?:string,voucher?:string,createdAt:string}
type Board={dual:boolean,price:boolean,transfers:Order[],purchases:Order[],suppliers:{id:number,name:string,partCode:string,quote:number}[]}
const props=defineProps<{warehouse:string,buy:boolean}>()
const emit=defineEmits<{changed:[]}>()
const ops=useOps(), data=ref<Board>(),busy=ref(false),error=ref('')
const clerk=ops.role==='STORE',path='/supply/'+(props.buy?'purchases':'transits')
const options=computed(()=>ops.db.stock.filter(b=>b.warehouse===props.warehouse&&b.qty>0))
const dest=ref(props.warehouse==='WH03'?'WH01':'WH03'),bin=ref('A01'),qty=ref(1),idx=ref(0),price=ref(0)
const entries=computed(()=>(props.buy?data.value?.purchases:data.value?.transfers)?.filter(r=>props.buy?r.warehouse===props.warehouse:
 data.value?.dual||[r.source,r.target].includes(props.warehouse))||[])
const detail=ref<number>(),events=ref<Event[]>([]),units=reactive<Record<number,number>>({}),note=reactive<Record<number,string>>({})
const grade=(v:number)=>'¥'+Number(v).toFixed(2)
const selected=computed(()=>props.buy?data.value?.suppliers[idx.value]:options.value[idx.value])
const pending=ref<{url:string,body:object,key:string}>()
async function load(){
 try{
  data.value=await ops.call<Board>('/supply')
  price.value=data.value.suppliers[0]?.quote||0
  for(const r of entries.value)units[r.id]=r.qty-r.received
 }catch(e){error.value=feedback(e)}
}
onMounted(load)
async function show(id:number){
 if(detail.value===id){detail.value=undefined;return}
 detail.value=undefined
 try{events.value=await ops.call<Event[]>(path+'/'+id);detail.value=id}
 catch(e){error.value=feedback(e)}
}
async function post(url:string,body:object,key=crypto.randomUUID() as string){
 if(busy.value)return
 error.value='';busy.value=true
 try{
  await ops.commit(url,body,key)
  pending.value=undefined
  emit('changed')
 }catch(e){
  if(!(e instanceof ApiError)||e.status===0||e.status>=500)pending.value={url,body,key}
  else pending.value=undefined
  error.value=feedback(e)
 }finally{busy.value=false}
}
function apply(){
 const line=options.value[idx.value]
 if(!selected.value)return
 const body=props.buy?{supplierId:data.value!.suppliers[idx.value].id,warehouse:props.warehouse,bin:bin.value,price:price.value}:
 {source:props.warehouse,target:dest.value,fromBin:line.bin,toBin:bin.value,partCode:line.partCode}
 post(path,{...body,qty:qty.value})
}
function steps(r:Order){
 if(!clerk){
  if(!props.buy&&!data.value?.dual)return []
  if(r.status==='待审批'&&r.applicant!==ops.user?.username)return ['批准','驳回']
  if(r.status==='差异待查')return ['退回','核销']
 }else{
  if(r.status==='待收货')return ['收货']
  if(r.status==='待发货'&&props.warehouse===r.source)return ['发货']
  if(props.warehouse===r.target&&r.sender!==ops.user?.username){
   if(r.status==='在途')return ['签收']
   if(r.status==='差异待查')return ['补收']
  }
 }
 return []
}
async function handle(r:Order,action:string){
 const count=['签收','补收','收货'].includes(action)
 const why=note[r.id]?.trim()
 if((['退回','核销'].includes(action)||(count&&!props.buy&&units[r.id]<r.qty-r.received))&&!why){
  error.value='请填写差异原因或复核依据';return
 }
 if(['退回','核销','发货'].includes(action)){
  const consequence=action==='退回'?'请确认已退回调出仓。':action==='核销'?'将按原成本核销，库存不会回补。':'将扣减调出仓库存并转入在途。'
  try{await ElMessageBox.confirm(consequence,'确认'+action+' '+(r.qty-r.received)+' 件',{confirmButtonText:action,cancelButtonText:'取消'})}catch{return}
 }
 await post(path+'/'+r.id,{action,version:r.version,...(count?{qty:units[r.id]}:{}),...(why?{note:why}:{})})
}
</script>
<template>
<div class="supply">
 <p v-if="error" role="alert" class="error">{{error}}</p>
 <button v-if="pending" @click="post(pending.url,pending.body,pending.key)" :disabled="busy">用原操作标识重试</button>
 <fieldset v-if="data" :disabled="busy||!!pending">
  <div v-if="!buy" class="summary">
   <strong>在途 {{entries.filter(r=>['在途','差异待查'].includes(r.status)).reduce((n,r)=>n+r.qty-r.received,0)}} 件</strong>
   <span>其中冻结 {{entries.filter(r=>r.status==='差异待查').reduce((n,r)=>n+r.qty-r.received,0)}} 件</span>
   <span>{{data.dual?'双仓主管 · 可复核跨园单据':'按本仓权限办理，实收合格即可领用'}}</span>
  </div>
  <form v-if="clerk&&selected" @submit.prevent="apply">
   <label v-if="buy">供应商与备件<select v-model.number="idx" @change="price=data.suppliers[idx].quote">
    <option v-for="(s,i) in data.suppliers" :key="s.id" :value="i">{{s.name}} · {{s.partCode}}</option>
   </select></label>
   <label v-else>发货库存<select v-model.number="idx">
    <option v-for="(b,i) in options" :key="b.partCode+b.bin" :value="i">{{b.partCode}} {{ops.part(b.partCode)?.name}} · {{b.bin}} · 余 {{b.qty}}</option>
   </select></label>
   <label v-if="buy">采购单价<input v-model.number="price" type="number" step="0.01" min="0" required></label>
   <label v-else>调入仓<select v-model="dest"><option v-for="x in warehouse==='WH03'?['WH01','WH02']:['WH03']" :key="x">{{x}}</option></select></label>
   <label>收货库位<select v-model="bin"><option>A01</option><option>A02</option><option>B01</option></select></label>
   <label>数量<input type="number" min="1" :max="buy?100000000:options[idx]?.qty" required v-model.number="qty"></label>
   <button class="primary">{{buy?'提交请购':'申请调拨'}}</button>
  </form>
  <p v-else-if="clerk">{{buy?'请先在供应与入库中启用供应商。':'当前仓库暂无可发货库存。'}}</p>
  <article v-for="r in entries" :key="r.id">
   <div class="supply-title"><strong>{{buy?'CG':'DB'}}-{{r.id}} · {{r.partCode}} {{ops.part(r.partCode)?.name}}</strong>
    <span class="tag" :class="tone(r.status)">{{r.status}}</span>
    <button class="link" @click="show(r.id)">{{detail===r.id?'收起':'办理记录'}}</button>
   </div>
   <p>{{buy?r.supplier+' · '+r.warehouse+' / '+r.bin:r.source+' / '+r.fromBin+' → '+r.target+' / '+r.toBin}}　申请 {{r.qty}} 件 · 已收 {{r.received}} 件
    <b v-if="r.status==='差异待查'"> · 冻结 {{r.qty-r.received}} 件</b>
    <span v-if="r.price!=null"> · 采购金额 {{grade(r.qty*r.price)}}</span>
    <span v-if="r.amount!=null&&r.sender"> · 发货 {{grade(r.amount)}} · 实收 {{grade(r.receivedAmount||0)}}</span>
   </p>
   <small>{{r.applicant}} 申请 · {{stamp(r.createdAt)}}</small>
   <div v-if="steps(r).length" class="supply-actions">
    <label v-if="clerk&&r.status!=='待发货'">本次实收<input type="number" :min="r.status==='在途'?0:1" :max="r.qty-r.received" v-model.number="units[r.id]"></label>
    <input v-if="!buy" v-model="note[r.id]" aria-label="办理说明" maxlength="500" placeholder="差异原因或复核依据">
    <button v-for="a in steps(r)" :key="a" :class="{primary:!['退回','核销','驳回'].includes(a)}" @click="handle(r,a)">{{a}}</button>
   </div>
   <div v-if="detail===r.id" class="history">
    <p v-for="ev in events" :key="ev.version">{{stamp(ev.createdAt)}} · {{ev.actor}} · {{ev.action}} <span v-if="ev.qty">{{ev.qty}} 件</span> {{ev.note}} <small>{{ev.voucher}}</small></p>
   </div>
  </article>
  <p v-if="!entries.length">暂无{{buy?'请购':'跨园调拨'}}记录。</p>
 </fieldset>
</div>
</template>
<style scoped>
fieldset{border:none;padding:0;min-width:0;margin:0}
form,.supply-actions,.supply-title,.summary{display:flex;align-items:center;flex-wrap:wrap;gap:12px}
.summary{background:#e7f3f7;color:#205271;padding:14px 16px;border-radius:9px}
.summary span:last-child,.supply-title button{margin-left:auto}
form,article{border:1px solid #dae3ed;background:white;padding:16px;border-radius:12px;margin:12px 0}
form{align-items:flex-end}label{display:grid;gap:6px;color:#475b74;font-size:13px;max-width:100%}
input,select{min-width:0;max-width:100%}input[type=number]{width:105px}
.supply-actions{margin-top:12px;align-items:end}.history{border-top:1px solid #e1e8ef;margin-top:12px}
p{line-height:1.65}small{color:#596e85}.error,b{color:#a03f1f}
</style>
