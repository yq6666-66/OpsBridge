<script setup lang="ts">
import {ref, reactive, computed, nextTick, watch, defineAsyncComponent} from 'vue'
import {X, ArrowRight} from '@lucide/vue'
import {useOps, today, feedback, type Order, type Task, type Picking, ApiError} from './store'
import Scan from './Scan.vue'
import {ElMessageBox} from 'element-plus'

const TouchButton=defineAsyncComponent(async()=>{
 await import('vant/es/button/style')
 return (await import('vant/es/button')).Button
})
const compact=ref(false)
const s=useOps()
const dialog=ref<HTMLDialogElement>(),action=ref(''),busy=ref(false),error=ref(''),message=ref('')
const target=ref<Order>(),task=ref<Task>(),pick=ref<Picking>()
const init=()=>({warehouse:s.db.warehouses?.[0]||'WH01',deviceCode:'',category:'',assignee:'',note:'',period:today(),partCode:'',bin:'A01',qty:1,price:0,priority:"普通",estimate:0,abnormal:false,alarmId:'' as number|''})
const f=reactive(init())
const stock=computed(()=>s.db.stock.filter(l=>l.warehouse===f.warehouse))
function changeWarehouse(){
 extras.value=[]
 if(mode.value==='申请领料'){
  f.partCode=stock.value[0]?.partCode||''
  f.bin=stock.value[0]?.bin||''
 }
}
const mode=computed(()=>action.value)
const extras=ref<{partCode:string,bin:string,qty:number}[]>([])
function addLine(){
 const b=stock.value.find(l=>!(f.partCode===l.partCode&&f.bin===l.bin)&&!extras.value.some(e=>e.partCode===l.partCode&&e.bin===l.bin))
 if(b)extras.value.push({partCode:b.partCode,bin:b.bin,qty:1})
}
const opts=computed(()=>s.db.users.filter(u=>u.enabled&&u.role===(mode.value==='分配巡检'?'PATROL':'TECH')&&u.username!==target.value?.assignee))
const bins=computed(()=>stock.value.filter(t=>t.partCode===f.partCode))
const enabled=computed(()=>s.db.categories.filter(c=>c.enabled))
const issue=computed(()=>mode.value==='确认出库')
const primaryKey=(p:Picking)=>'issue-'+s.user?.username+'-'+p.id
const noteTitle=computed(()=>({
 '复审退回':'退回原因','退回补充':'需要补充的内容','重新提交':'补充说明','退回返修':'返修原因','驳回':'驳回原因',
 '提交完工':'处理过程及复测结果','验收通过':'验收意见','提交报修':'故障现象',
 '巡检反馈':f.abnormal?'故障现象':'巡检记录','新增分类':'故障分类名称'
} as Record<string,string>)[mode.value])
let key='',initial='',last=''
function open(act:string,opt:{order?:Order,task?:Task,pick?:Picking,device?:string}={}){
 compact.value=matchMedia('(max-width:600px)').matches
 target.value=opt.order;task.value=opt.task;pick.value=opt.pick
 extras.value=[];action.value=act;error.value=message.value=''
 Object.assign(f,init(),{
  priority:opt.order?.priority||'普通',estimate:opt.order?.estimate||0,
  deviceCode:opt.task?'':opt.device||s.db.devices[0]?.code||'',
  category:enabled.value[0]?.name||'',assignee:opts.value[0]?.username||'',
  partCode:(act==='申请领料'?s.db.stock.find(t=>t.warehouse===s.db.warehouses?.[0])?.partCode:s.db.parts[0]?.code)||''
 })
 if(act==='申请领料')f.bin=bins.value[0]?.bin||''
 key=crypto.randomUUID();last='';initial=JSON.stringify(f)
 nextTick(()=>{dialog.value?.showModal();dialog.value?.querySelector<HTMLElement>('input,textarea,select')?.focus()})
}
async function cancel(){
 if(busy.value)return
 if((extras.value.length||JSON.stringify(f)!==initial)&&!window.confirm('放弃当前填写的内容？'))return
 dialog.value?.close();action.value=''
}
watch(()=>s.user?.username,()=>{dialog.value?.close();action.value=''})
const queryPending=ref(false)
async function check(p:Picking){
 if(queryPending.value)return
 queryPending.value=true
 const k=primaryKey(p)
 try{
  const result=await s.call<{resultState:string,issueNo:string}>('/pickings/'+p.id+'/issue-result',undefined,sessionStorage.getItem(k)||undefined)
  if(result.resultState!=='UNRESOLVED')sessionStorage.removeItem(k)
  await s.refresh()
  await ElMessageBox.alert(result.resultState==='ISSUED'?'原凭证号 '+result.issueNo:
    result.resultState==='NOT_ISSUED'?'已确认未出库。请复核库存和权限后办理。':'结果待查，请勿重复出库。','出库结果',{confirmButtonText:'知道了'}).catch(()=>{})
 }catch(e){await ElMessageBox.alert(feedback(e),'暂时无法查回凭证',{confirmButtonText:'关闭'}).catch(()=>{})}
 finally{queryPending.value=false}
}
function request():[string,unknown]{
 const a=action.value, order=target.value!, p=pick.value!
 switch(a){
  case '分配巡检':return ['/inspection-tasks',{deviceCode:f.deviceCode,assignee:f.assignee,period:f.period}]
  case '巡检反馈':return ['/inspection-tasks/'+task.value!.id+'/results',{priority:f.priority,estimate:f.estimate,deviceCode:f.deviceCode,abnormal:f.abnormal,remark:f.note,category:f.category,
     ...(f.abnormal&&f.alarmId!==''?{alarmId:f.alarmId}:{})}]
  case '提交报修':return ['/work-orders',{deviceCode:f.deviceCode,priority:f.priority,estimate:f.estimate,description:f.note,category:f.category}]
  case '申请领料':return ['/pickings',{orderId:order.id,warehouse:f.warehouse,items:[{partCode:f.partCode,bin:f.bin,qty:f.qty},...extras.value]}]
  case '新增入库':return ['/receipts',{warehouse:f.warehouse,partCode:f.partCode,bin:f.bin,qty:f.qty,price:f.price}]
  case '新增分类':return ['/categories',{name:f.note,enabled:true}]
  case '批准':case '撤回':case '驳回':case '确认出库':
   return ['/pickings/'+p.id+'/actions',{action:a==='确认出库'?'出库':a,note:f.note||a}]
  default:return ['/work-orders/'+order.id+'/actions',{action:a,...(a==='重新提交'?{estimate:f.estimate,priority:f.priority}:{}),note:f.note||a,round:order.reviewRound,version:order.version,assignee:f.assignee}]
 }
}
async function send(){
 if(busy.value)return
 error.value=''
 if(f.deviceCode!==task.value?.deviceCode&&task.value){error.value='设备编码与巡检任务不符，请重新核对。';return}
 if(noteTitle.value&&!f.note.trim()){error.value='请填写'+noteTitle.value;return}
 if(pick.value&&issue.value&&sessionStorage.getItem(primaryKey(pick.value))){
  error.value='上次结果尚待核实，请先查询原凭证。';return
 }
 if(action.value==='申请领料'){
  const keys=[f,...extras.value].map(l=>l.partCode+'|'+l.bin)
  if(new Set(keys).size!==keys.length){error.value='同一备件和库位请合并填写数量';return}
 }
 const [path,payload]=request()
 if(last&&last!==JSON.stringify(payload))key=crypto.randomUUID()
 last=JSON.stringify(payload)
 busy.value=true
 if(issue.value&&pick.value)sessionStorage.setItem(primaryKey(pick.value),key)
 try{
  await s.commit(path,payload,key)
  if(issue.value&&pick.value)sessionStorage.removeItem(primaryKey(pick.value))
  dialog.value?.close();action.value=''
 }catch(e){
  if(issue.value&&pick.value&&(!(e instanceof ApiError)||!e.status||e.status>=500)){
   dialog.value?.close();action.value=''
   await check(pick.value)
  }else{
   if(issue.value&&pick.value)sessionStorage.removeItem(primaryKey(pick.value))
   error.value=feedback(e)
  }
 }finally{busy.value=false}
}
defineExpose({open,check})
</script>
<template>
<dialog ref="dialog" @cancel.prevent="cancel" aria-labelledby="dialogTitle">
 <form v-if="mode" @submit.prevent="send">
  <div class="row between"><h2 id="dialogTitle">{{mode}}</h2><button type="button" aria-label="关闭" class="icon" :disabled="busy" @click="cancel"><X/></button></div>
  <div v-if="target" class="info">{{target.no}} · {{target.deviceCode}}<br>{{target.description}}</div>
  <div v-if="pick" class="info">领料单 #{{pick.id}} · {{pick.warehouse}} · {{s.order(pick.orderId)?.no}}<br><div v-for="line in pick.items" :key="line.partCode+line.bin">{{s.part(line.partCode)?.name||line.partCode}} × {{line.qty}} · 库位 {{line.bin}}</div>
   <p v-if="issue">确认后将扣减库存，生成出库凭证。</p><p v-if="mode==='批准'">批准后由仓管员出库，此时不扣库存。</p>
  </div>
  <label v-if="['分配巡检','提交报修'].includes(mode)">关联设备
   <select required v-model="f.deviceCode"><option v-for="d in s.db.devices" :key="d.code" :value="d.code">{{d.code}} · {{d.name}} · {{d.area}}</option></select>
  </label>
  <label v-if="mode==='分配巡检'">巡检日期<input v-model="f.period" required type="date"></label>
  <label v-if="['派单','改派','分配巡检'].includes(mode)">{{mode==='分配巡检'?'巡检员':'维修员'}}
   <select required v-model="f.assignee"><option v-for="u in opts" :key="u.username" :value="u.username">{{u.name}} · {{u.username}}</option></select>
  </label>
  <template v-if="task">
   <div class="info">{{task.period}} · {{s.device(task.deviceCode)?.area}} · {{s.device(task.deviceCode)?.name}}</div>
   <label>现场设备编号<input v-model.trim="f.deviceCode" required placeholder="扫码或手动输入设备编码"></label>
   <Scan @code="f.deviceCode=$event"/>
   <label>巡检结果<select v-model="f.abnormal"><option :value="false">正常</option><option :value="true">异常并报修</option></select></label>
   <label v-if="f.abnormal">关联告警编号（可选）
    <input type="number" min="1" step="1" v-model.number="f.alarmId" placeholder="同一异常请填写已确认的告警编号">
    <small v-if="f.alarmId">将核对同区测点及本人任务，若已有关联工单则沿用原单，不改动原审批信息。</small>
   </label>
  </template>
  <label v-if="mode==='提交报修'||(task&&f.abnormal)">故障分类
   <select v-model="f.category" required><option v-for="c in enabled" :key="c.name">{{c.name}}</option></select>
  </label>
  <template v-if="mode==='提交报修'||(task&&f.abnormal)||mode==='重新提交'">
   <label>优先级<select v-model="f.priority"><option>普通</option><option>紧急</option></select></label>
   <label>预计费用（元）<input type="number" min="0" step="0.01" required v-model.number="f.estimate"/></label>
   <small v-if="f.priority==='紧急'||f.estimate>=1000">主管初审后需由运维负责人复审。</small>
  </template>
  <template v-if="['申请领料','新增入库'].includes(mode)">
   <label>仓库<select v-model="f.warehouse" required @change="changeWarehouse"><option v-for="wh in s.db.warehouses" :key="wh">{{wh}}</option></select></label>
   <label>备件
    <select v-model="f.partCode" required @change="f.bin=mode==='申请领料'?bins[0]?.bin||'':'A01'">
     <option v-for="p in s.db.parts" :key="p.code" :value="p.code">{{p.code}} · {{p.name}} {{p.spec}}</option>
    </select>
   </label>
   <label>库位
    <select v-if="mode==='申请领料'" v-model="f.bin" required><option v-for="b in bins" :key="b.bin" :value="b.bin">{{b.bin}} · 可用 {{b.qty}}</option></select>
    <select v-else v-model="f.bin"><option>A01</option><option>A02</option><option>B01</option></select>
   </label>
   <label>数量（{{s.part(f.partCode)?.unit||'件'}}）<input type="number" v-model.number="f.qty" min="1" required></label>
   <label v-if="mode==='新增入库'">原价（元）<input type="number" v-model.number="f.price" min="0" step="0.01" required></label>
  </template>
  <template v-if="mode==='申请领料'">
   <div v-for="(line,i) in extras" :key="i" class="info">
    <label>明细 {{i+2}} · 备件与库位
     <select required :value="line.partCode+'|'+line.bin" @change="[line.partCode,line.bin]=($event.target as HTMLSelectElement).value.split('|')">
      <option v-for="b in stock" :key="b.partCode+b.bin" :value="b.partCode+'|'+b.bin">{{s.part(b.partCode)?.name}} · {{b.bin}} · 余 {{b.qty}}</option>
     </select>
    </label>
    <label>数量<input type="number" v-model.number="line.qty" min="1" required></label>
    <button type="button" class="link" @click="extras.splice(i,1)">移除明细</button>
   </div>
   <button v-if="extras.length+1<Math.min(50,stock.length)" type="button" @click="addLine">增加领料明细</button>
  </template>
  <label v-if="noteTitle">{{noteTitle}}
   <textarea v-model="f.note" rows="3" required :maxlength="mode==='新增分类'?24:500"></textarea>
  </label>
  <div v-if="error" class="error" role="alert">{{error}}</div>
  <div class="row end">
   <button type="button" :disabled="busy" @click="cancel">取消</button>
   <TouchButton v-if="compact" native-type="submit" type="primary" :loading="busy">{{mode}}</TouchButton>
   <button v-else type="submit" class="primary" :disabled="busy">{{busy?'正在办理…':mode}}<ArrowRight/></button>
  </div>
 </form>
</dialog>
</template>
