<script setup lang="ts">
import {computed,onMounted,ref,watch} from 'vue'
import {ArrowRight,CheckCircle2,CircleAlert,Download,RefreshCw} from '@lucide/vue'
import {ElMessage,ElMessageBox} from 'element-plus'
import {ApiError,feedback,stamp,useOps} from './store'

const templates={DEVICE:'设备台账',PART:'备件档案',OPENING:'期初库存'}
type Kind=keyof typeof templates
const states={READY:'预检通过',INVALID:'预检未通过',SUPERSEDED:'已失效',COMMITTED:'已入账'}
type Batch={batchId:string,templateType:Kind,rowCount:number,errorCount:number,status:keyof typeof states,voucher?:string}
type Issue={id:number,problem:string,owner:string,reporter:string,state:string,version:number}
type Summary={
 site:string,area:string,actor:string,schema:string,observedAt:string,demo:boolean,batches:Batch[],
 checks:{name:string,ok:boolean,detail:string,page:string}[],
 issues?:Issue[],owners?:{username:string,name:string}[],
 events?:{issueId:number,version:number,actor:string,state:string,createdAt:string,evidence:string}[]
}
const s=useOps(),snapshot=ref<Summary>(),fields=ref<Record<Kind,string[]>>()
const busy=ref(false),error=ref(''),tab=ref('上线检查')
const data=ref(''),kind=ref<Kind>('DEVICE'),mapping=ref<number[]>([]),batch=ref<Batch>()
const owner=ref(''),note=ref(''),notes=ref<Record<number,string>>({}),includeClosed=ref(false)
const checks=computed(()=>snapshot.value?.checks??[])
const outstanding=computed(()=>checks.value.filter(c=>!c.ok))
const issues=computed(()=>(snapshot.value?.issues??[]).filter(i=>includeClosed.value||i.state!=='已关闭'))
const tabs=computed(()=>['上线检查','字段映射','我的批次',...(snapshot.value?.issues?['交接问题']:[])])
const lines=computed(()=>data.value.replace(/\r\n?/g,'\n').split('\n').filter(line=>line.trim()).map(line=>line.split('\t')))
const headers=computed(()=>lines.value[0]?.map(h=>h.trim())??[])
const target=computed(()=>fields.value?.[kind.value]??[])
const invalid=computed(()=>{
 const columns=headers.value
 if(lines.value.length<2)return '请复制表头和至少一行数据'
 if(lines.value.length>1001)return '超过 1000 行，请拆分'
 if(columns.some(h=>!h||h.length>100)||new Set(columns).size!==columns.length)return '请检查空白、超长或重复表头'
 if(lines.value.some(line=>line.length!==columns.length))return '各行列数不同，请检查换行或空列'
 if(mapping.value.length!==target.value.length||mapping.value.includes(-1))return '请补齐字段映射'
 if(new Set(mapping.value).size!==target.value.length)return '来源列不可重复使用'
 return ''
})
watch([target,headers],()=>{
 mapping.value=target.value.map(x=>headers.value.indexOf(x))
 batch.value=undefined
},{immediate:true})
watch(mapping,()=>batch.value=undefined,{deep:true})
async function load(){
 const [report,columns]=await Promise.all([s.call<Summary>('/implementation'),s.call<Record<Kind,string[]>>('/implementation/mapping')])
 snapshot.value=report
 if(!fields.value)fields.value=columns
 if(!report.owners?.some(o=>o.username===owner.value))owner.value=report.actor
 if(!tabs.value.includes(tab.value))tab.value='上线检查'
}
async function run(job:()=>Promise<void>){
 if(busy.value)return
 busy.value=true
 error.value=''
 try{await job()}catch(e){
  error.value=e instanceof ApiError&&e.status===403?'请核对当前岗位权限。实施专员需要管理员授予有效的临时导入权限。':feedback(e)
  if(e instanceof ApiError&&[401,403].includes(e.status)){snapshot.value=undefined;data.value=''}
 }finally{busy.value=false}
}
function preview(){
 if(invalid.value)return
 run(async()=>{
  const accepted=await ElMessageBox.confirm('将按选中的来源列生成标准工作簿，替换本人同类未提交批次。预检完成后仍需确认导入。','预检 '+(lines.value.length-1)+' 行'+templates[kind.value],{confirmButtonText:'开始预检',cancelButtonText:'取消'}).catch(()=>false)
  if(!accepted)return
  batch.value=await s.call<Batch>('/implementation/mapping',{
   type:kind.value,sourceHeaders:mapping.value.map(i=>headers.value[i]),
   rows:lines.value.slice(1).map(line=>mapping.value.map(i=>line[i]))
  })
  await load()
 })
}
let lastPayload='',key=''
function save(state:string,issue?:Issue){
 const value=(issue?notes.value[issue.id]:note.value)?.trim()
 if(!value)return
 run(async()=>{
  const body=issue?{id:issue.id,version:issue.version,state,note:value}:{owner:owner.value,state,note:value}
  const payload=JSON.stringify(body)
  if(payload!==lastPayload){key=crypto.randomUUID();lastPayload=payload}
  const result=await s.call<{id:number}>('/implementation/issues',body,key)
  lastPayload=''
  if(issue)notes.value[issue.id]=''
  else note.value=''
  ElMessage.success('已记录问题 #'+result.id+' · '+state)
  await load()
 })
}
function download(){
 run(async()=>{
  await load()
  const r=snapshot.value!
  const report=[
   'OpsBridge  ·  实施验收核对报告',
   stamp(r.observedAt)+' 上海时间  /  '+r.actor+'  /  '+r.site+' '+r.area+'  /  数据库 V'+r.schema+'  /  '+(r.demo?'本地演示':'非演示环境'),
   '仅覆盖当前授权范围。检查结果不代表业务签收。真机、断网安装、独立培训、恢复演练与签收须另附证据。',
   '', '自动核对  ·  '+outstanding.value.length+' 项待核对',
   ...r.checks.map(c=>(c.ok?'[符合] ':'[待核] ')+c.name+'  '+c.detail),
   '', '本人最近 20 批导入记录',
   ...r.batches.map(b=>[b.batchId,templates[b.templateType],states[b.status],b.rowCount+' 行',b.errorCount+' 行有误',b.voucher||'无凭证'].join('  ')),
   ...(r.issues?['','园区问题与复测记录',...r.issues.flatMap(i=>[
     '#'+i.id+' '+i.state+'  处理人 '+i.owner,
     ...(r.events??[]).filter(e=>e.issueId===i.id).map(e=>'  '+stamp(e.createdAt)+'  '+e.actor+'  '+e.state+'  '+e.evidence.replace(/[\r\n]+/g,' '))
   ])]:[]),
   '', '接收方签认 ___________________    版本 ___________________    日期 ___________________'
  ].join('\r\n')
  const url=URL.createObjectURL(new Blob(['\ufeff',report],{type:'text/plain;charset=utf-8'}))
  const a=document.createElement('a')
  a.href=url;a.download='OpsBridge-核对报告-'+r.observedAt.slice(0,10)+'.txt'
  a.click()
  window.setTimeout(()=>URL.revokeObjectURL(url),10000)
 })
}
onMounted(()=>run(load))
</script>

<template>
 <div class="heading">
  <div><h1>实施中心</h1><small v-if="snapshot" class="sub">{{snapshot.site}} · {{snapshot.area==='*'?'全部区域':snapshot.area}} · 数据库 V{{snapshot.schema}} · {{stamp(snapshot.observedAt)}}</small></div>
  <div class="row">
   <button :disabled="busy" @click="run(load)"><RefreshCw/>重新核对</button>
   <button v-if="snapshot" class="primary" :disabled="busy" @click="download"><Download/>导出核对报告</button>
  </div>
 </div>
 <p v-if="error" class="error" role="alert">{{error}}</p>
 <p v-if="busy&&!snapshot" aria-live="polite">正在读取当前授权范围…</p>
 <div v-if="snapshot" class="stack implementation">
  <div class="row filters">
   <button v-for="name in tabs" :key="name" :aria-pressed="tab===name" :class="{active:tab===name}" @click="tab=name">{{name}}</button>
  </div>
  <section v-if="tab==='上线检查'" class="card pad">
   <div class="row between"><h2>当前范围核对</h2><span class="tag" :class="outstanding.length?'warn':'ok'">{{outstanding.length}} 项待核对 / 共 {{checks.length}} 项</span></div>
   <p v-if="s.role==='ADMIN'">先配置<RouterLink to="/users">员工账号</RouterLink>与<RouterLink to="/scope">授权范围</RouterLink>，再导入设备、备件与期初库存。请在库存账簿初始化后复核差异。</p>
   <p v-else>当前显示本人的迁移检查。请在临时授权到期前完成预检和导入，再由管理员核对系统状态。</p>
   <div v-for="c in checks" :key="c.name" class="check">
    <CheckCircle2 v-if="c.ok" class="gain"/><CircleAlert v-else class="loss"/>
    <div class="grow"><strong>{{c.name}}</strong><small>{{c.detail}}</small></div>
    <RouterLink v-if="c.page" :to="'/'+c.page">查看<ArrowRight/></RouterLink>
    <button class="link" v-else-if="c.name==='交接问题'" @click="tab='交接问题'">跟踪<ArrowRight/></button>
   </div>
   <p>检查仅覆盖当前授权范围。真机扫码、断网试装、培训复测、恢复演练与接收方签认需另外留证。</p>
  </section>
  <section v-if="tab==='字段映射'" class="card pad">
   <div class="row between"><h2>从 Excel 复制数据</h2><RouterLink to="/imports">使用标准模板导入 <ArrowRight/></RouterLink></div>
   <p>复制含表头的矩形区域，最多 1000 行。请用文本保留编码前导零，日期使用 YYYY-MM-DD。多行单元格请改用标准模板。</p>
   <label>目标模板<select v-model="kind" :disabled="busy"><option v-for="(label,k) in templates" :key="k" :value="k">{{label}}</option></select></label>
   <label>来源数据<textarea v-model="data" :disabled="busy" rows="4" maxlength="1800000" placeholder="在此粘贴含表头的数据，列之间用制表符分隔"/></label>
   <div v-if="headers.length" class="mapping">
    <label v-for="(name,index) in target" :key="name">{{name}}
     <select v-model="mapping[index]" :disabled="busy"><option :value="-1">选择来源列</option><option v-for="(h,i) in headers" :key="i" :value="i">{{h}}</option></select>
     <small v-if="mapping[index]>=0">首行 · {{lines[1]?.[mapping[index]]||'空值'}}</small>
    </label>
   </div>
   <div class="row">
    <button class="primary" :disabled="busy||!!invalid" @click="preview">生成预检批次</button>
    <span aria-live="polite">{{invalid||'已映射 '+target.length+' 列，共 '+(lines.length-1)+' 行'}}</span>
   </div>
   <p v-if="batch" aria-live="polite">{{states[batch.status]}} · {{batch.batchId}} · 错误 {{batch.errorCount}} 行
    <a v-if="batch.errorCount" :href="'/api/v1/imports/'+batch.batchId+'/errors'">下载错误报告</a>
    <RouterLink v-else to="/imports">前往最近批次确认导入</RouterLink>
   </p>
  </section>
  <section v-if="tab==='我的批次'" class="card pad">
   <div class="row between"><h2>本人最近 20 批</h2><RouterLink to="/imports">预检与确认导入 <ArrowRight/></RouterLink></div>
   <p v-if="!snapshot.batches.length">暂无批次，可从字段映射或标准模板开始。</p>
   <div v-for="b in snapshot.batches" :key="b.batchId" class="check">
    <div class="grow"><strong>{{templates[b.templateType]}} · {{states[b.status]}}</strong><small>{{b.batchId}} · 共 {{b.rowCount}} 行，错误 {{b.errorCount}} 行</small><small v-if="b.voucher">凭证 {{b.voucher}}</small></div>
    <a v-if="b.status==='COMMITTED'" :href="'/api/v1/imports/'+b.batchId+'/export'">导出对账</a>
    <a v-if="b.errorCount" :href="'/api/v1/imports/'+b.batchId+'/errors'">下载错误报告</a>
   </div>
  </section>
  <template v-if="tab==='交接问题'&&snapshot.issues">
   <section class="card pad">
    <div class="row between"><h2>登记问题</h2><button class="link" @click="includeClosed=!includeClosed">{{includeClosed?'隐藏已关闭':'显示已关闭'}}</button></div>
    <form @submit.prevent="save('待处理')">
     <label>处理人<select v-model="owner" required :disabled="busy"><option v-for="person in snapshot.owners" :key="person.username" :value="person.username">{{person.name}} · {{person.username}}</option></select></label>
     <label>问题描述<textarea v-model="note" :disabled="busy" rows="2" maxlength="500" placeholder="填写出现问题的步骤和现象，请勿录入敏感信息" required/></label>
     <button class="primary" :disabled="busy||!note.trim()">登记问题</button>
    </form>
   </section>
   <div v-if="!issues.length" class="blank card">当前筛选范围内没有问题</div>
   <section class="card pad" v-for="issue in issues" :key="issue.id">
    <div class="row between"><h2>#{{issue.id}} · {{issue.problem}}</h2><span class="tag" :class="issue.state==='已关闭'?'ok':'warn'">{{issue.state}}</span></div>
    <p>处理人 {{issue.owner}} · 登记人 {{issue.reporter}}</p>
    <div v-for="event in snapshot.events?.filter(e=>e.issueId===issue.id)" :key="event.version" class="check">
     <div><small>{{stamp(event.createdAt)}} · {{event.actor}} · {{event.state}}</small>{{event.evidence}}</div>
    </div>
    <template v-if="issue.state!=='已关闭'">
     <label>{{issue.state==='待处理'?'修复版本与处理记录':'复测结果与证据编号'}}<textarea v-model="notes[issue.id]" :disabled="busy" maxlength="500" rows="2"/></label>
     <div class="row">
      <button v-if="issue.state==='待处理'" class="primary" :disabled="busy||!notes[issue.id]?.trim()" @click="save('待复测',issue)">提交复测</button>
      <template v-else>
       <button class="primary" :disabled="busy||!notes[issue.id]?.trim()" @click="save('已关闭',issue)">复测通过并关闭</button>
       <button :disabled="busy||!notes[issue.id]?.trim()" @click="save('待处理',issue)">退回处理</button>
      </template>
     </div>
    </template>
   </section>
  </template>
 </div>
</template>

<style scoped>
.check{display:flex;align-items:center;gap:12px;padding:15px 0;border-top:1px solid var(--rule)}
.check small{margin-top:3px}
.check a{white-space:nowrap}
label{display:grid;gap:6px;margin:14px 0;min-width:0}
.mapping{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));gap:14px;margin-bottom:18px}
.mapping label{margin:0;align-content:start}
.mapping small{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.implementation select{max-width:380px}
</style>
