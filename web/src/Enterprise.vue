<script setup lang="ts">
import {ref, reactive, onMounted, watch, computed} from 'vue'
import {useRoute} from 'vue-router'
import {useOps,stamp,feedback,today} from './store'
import {ElMessage} from 'element-plus'
const s=useOps(),page=String(useRoute().params.page)
type Row=Record<string,string>
const state=ref<Record<string,Row[]>>({}),busy=ref(false),error=ref('')
const requestId=ref(''),trace=ref<Record<string,Row[]>>()
async function diagnostics(){
 trace.value=undefined;error.value=''
 try{trace.value=await s.call('/enterprise/diagnostics/'+encodeURIComponent(requestId.value))}
 catch(e){error.value=feedback(e)}
}
const chosen=ref(''),asset=ref('')
const grant=reactive({site:'MAIN',area:'*',warehouse:'WH01',price:false,minutes:0,multi:false})
const registration=reactive({code:'',name:'',model:'',area:'A区'})
const period=ref(30),date=ref(today()),opening=ref(false)
const selected=computed(()=>s.db.users.find(u=>u.username===chosen.value))
watch(selected,u=>{if(u)Object.assign(grant,{site:u.site,area:u.area,warehouse:u.warehouse,price:!!u.price,multi:!!u.extra,minutes:0})})
async function load(){
 try{state.value=await s.call('/enterprise');error.value=''}catch(e){error.value=feedback(e)}
}
async function send(route:string,body:unknown){
 if(busy.value)return
 busy.value=true
 try{await s.commit('/enterprise/'+route,body);opening.value=false;await load()}catch(e){error.value=feedback(e)}
 finally{busy.value=false}
}
onMounted(load)
function lifecycle(code:string,action:string){
 if(action==='报废'&&!confirm('报废后不能重新启用。确认报废 '+code+'？'))return
 send('assets',{code,action})
}
const elapsed=(r:Row,key:string)=>r[key]?Math.floor((Date.parse(r[key])-Date.parse(r.created_at))/60000)+' 分钟':'—'
</script>
<template>
<div class="ent">
 <p v-if="error" class="error" role="alert">{{error}}</p>
 <div class="row between"><h1>{{page==='scope'?'授权与配置':page==='assets'?'保养与时效':'模拟集成'}}</h1>
 <div class="row"><button @click="load">刷新</button>
 <button v-if="page==='assets'&&s.role==='CHIEF'" @click="opening=!opening">采购登记</button>
 <button v-if="page==='integration'||page==='assets'&&s.role==='CHIEF'" class="primary" :disabled="busy" @click="send('run',{})">{{page==='integration'?'处理待发事件':'检查到期计划'}}</button></div></div>
 <template v-if="page==='scope'">
  <form class="card" @submit.prevent="send('scope',{username:chosen,...grant})">
   <h2>员工业务范围</h2><p>保存后原会话失效。价格授权仅对主管和仓管员生效。</p>
   <div class="fields">
    <label>员工<select v-model="chosen" required><option disabled value="">选择员工</option><option v-for="u in s.db.users.filter(u=>u.role!=='ADMIN')" :key="u.username" :value="u.username">{{u.name}} · {{u.username}}</option></select></label>
    <label>所在园区<select v-model="grant.site"><option value="MAIN">默认园区</option><option value="EAST">东园区</option></select></label>
    <label>设备区域<select v-model="grant.area"><option value="*">全部区域</option><option>A区</option><option>B区</option><option>设备间</option></select></label>
    <label>仓库<select v-model="grant.warehouse"><option>WH01</option><option>WH02</option><option value="*">两仓</option><option value="NONE">无</option></select></label>
    <label v-if="selected?.role==='IMPLEMENTER'">导入授权分钟，0 表示撤销<input v-model.number="grant.minutes" type="number" min="0" max="480"/></label>
   </div>
   <div class="row"><label><input type="checkbox" v-model="grant.price"> 查看价格</label><label><input type="checkbox" v-model="grant.multi"> 可切换两个园区</label><button class="primary" :disabled="busy">保存授权</button></div>
  </form>
  <article class="card"><h2>按请求编号核查</h2>
    <form class="fields" @submit.prevent="diagnostics"><label>请求编号<input v-model.trim="requestId" required placeholder="复制操作日志中的请求编号"/></label><button>查询</button></form>
    <template v-if="trace"><p v-if="!trace.audit?.length">未找到请求</p>
    <p v-for="r in trace.audit" :key="r.route">{{stamp(r.created_at)}} · {{r.actor}} · {{r.route}} · {{r.status}}</p>
    <p v-for="r in trace.changes" :key="r.subject">{{r.kind}} · {{r.subject}} · {{r.before_value}} → {{r.after_value}}</p></template>
  </article>
  <article class="card"><h2>变更记录</h2><div v-for="r in state.changes" :key="r.id" class="entry"><div><strong>{{r.kind}} · {{r.subject}}</strong><p>{{r.before_value}} → {{r.after_value}}</p><small>{{r.actor}} · {{stamp(r.changed_at)}} · {{r.request_id}}</small></div></div><p v-if="!state.changes?.length">暂无配置变更</p></article>
 </template>
 <template v-if="page==='assets'">
  <form v-if="opening" class="card" @submit.prevent="send('assets',{...registration,action:'采购登记'})">
    <h2>设备采购登记</h2><div class="fields"><label>设备编码<input v-model.trim="registration.code" required/></label><label>设备名称<input v-model.trim="registration.name" required/></label><label>型号<input v-model.trim="registration.model" required/></label><label>区域<select v-model="registration.area"><option>A区</option><option>B区</option><option>设备间</option></select></label></div><button class="primary" :disabled="busy">登记</button>
  </form>
  <article class="card"><h2>设备生命周期</h2>
   <div v-for="d in state.assets" :key="d.code">
    <div class="entry"><div class="grow"><strong>{{d.code}} · {{d.name}}</strong><small>{{d.area}} · {{d.lifecycle}} · {{d.next_due?'下次保养 '+d.next_due:'未设保养计划'}}</small></div>
     <div v-if="s.role==='CHIEF'&&d.lifecycle!=='已报废'" class="row"><button v-if="d.lifecycle==='已启用'" @click="asset=asset===d.code?'':d.code">保养计划</button><button @click="lifecycle(d.code,d.lifecycle==='已启用'?'停用':'启用')">{{d.lifecycle==='已启用'?'停用':'启用'}}</button><button @click="lifecycle(d.code,'报废')">报废</button></div>
    </div>
    <details><summary>查看变更、维修与保养记录</summary>
      <p v-for="(h,i) in state.history?.filter(h=>h.subject===d.code)" :key="i">{{stamp(h.changed_at)}} · {{h.actor}} · {{h.after_value}}</p>
      <p v-for="w in s.db.orders.filter(w=>w.deviceCode===d.code)" :key="w.id"><RouterLink :to="'/orders/'+w.id">{{w.no}} · {{w.orderType==='MAINT'?'保养':'维修'}} · {{w.status}}</RouterLink></p>
    </details>
    <form v-if="asset===d.code" class="fields" @submit.prevent="send('assets',{code:d.code,action:'保养计划',days:period,date});asset=''"><label>首个执行日期<input required type="date" v-model="date"></label><label>间隔天数<input type="number" v-model.number="period" required min="1" max="3650"></label><button class="primary">保存计划</button></form>
   </div>
  </article>
  <article class="card"><h2>故障单时效</h2><p>首次响应目标 5 分钟，修复目标 30 分钟。未验收工单显示暂计修复时长。</p>
   <div v-for="t in state.timers" :key="t.no" class="entry"><div class="grow"><strong>{{t.no}} · {{t.status}}</strong><small>报修 {{stamp(t.created_at)}}</small></div><span>响应 {{elapsed(t,'accepted_at')}}　修复 {{elapsed(t,'submitted_at')}}</span></div>
  </article>
 </template>
 <template v-if="page==='integration'">
  <article class="card"><h2>本地模拟端</h2><p>模拟库存交换与企业微信回执，事件不会发送至真实企业。</p>
   <div v-for="m in state.modes" :key="m.target" class="entry"><strong class="grow">{{m.target==='ERP'?'ERP 库存交换':'企业微信通知'}}</strong><select :value="m.mode" @change="send('mode',{target:m.target,mode:($event.target as HTMLSelectElement).value})"><option>正常</option><option>断连</option><option>回执丢失</option></select></div>
  </article>
  <article class="card"><h2>投递记录</h2><div v-for="e in state.events" :key="e.id" class="entry"><div class="grow"><strong>{{e.target}} · {{e.event_key}}</strong><small>{{stamp(e.created_at)}} · 尝试 {{e.tries}} 次 · {{e.receipt||'未收到回执'}} {{e.last_error?' · 上次异常 '+e.last_error:''}}</small></div><span class="tag" :class="e.state==='已确认'?'ok':'warn'">{{e.state}}</span><button v-if="e.state==='待人工补发'" :disabled="busy" @click="send('retry',{id:Number(e.id)})">重新排队</button></div><p v-if="!state.events?.length">暂无投递记录</p></article>
 </template>
</div>
</template>
<style scoped>
details{padding:8px 0 12px;cursor:pointer;color:var(--brand)}.ent{display:grid;gap:20px;min-width:0;overflow-wrap:anywhere}.card{padding:20px}.fields{display:flex;gap:16px;flex-wrap:wrap;align-items:end;margin:18px 0}.fields label{display:grid;gap:6px;flex:1 1 150px}input:not([type=checkbox]),select{padding:9px;border-radius:8px;border:1px solid var(--rule);max-width:100%;background:white}.row,.entry{flex-wrap:wrap}.entry{min-width:0;gap:14px}.grow{min-width:140px;flex:1}p,small{color:var(--muted);margin:6px 0}small{display:block}h2{font-size:17px}
</style>
