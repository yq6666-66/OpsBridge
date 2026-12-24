<script setup lang="ts">
import {ref,computed,watch,defineAsyncComponent} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {ElMessageBox,ElMessage} from 'element-plus'
import {CirclePlus,ChevronRight,ArrowLeft,ClipboardList,Boxes,ClipboardCheck,Bell,MonitorCog,ScanLine,Search,Package,ArrowUpRight,Inbox,FileSpreadsheet,Users,Truck,ListChecks,CalendarDays,CheckCheck} from '@lucide/vue'
import {useOps,feedback,stamp,tone,today,type Order,type Picking} from './store'
import ActionDialog from './ActionDialog.vue'
import NewEmployee from './NewEmployee.vue'

const s=useOps(),route=useRoute(),router=useRouter()
const Enterprise=defineAsyncComponent(()=>import('./Enterprise.vue'))
const Knowledge=defineAsyncComponent(()=>import('./Knowledge.vue'))
const Monitoring=defineAsyncComponent(()=>import('./Monitoring.vue'))
const StockPlus=defineAsyncComponent(()=>import('./StockPlus.vue'))
const OrderCollaboration=defineAsyncComponent(()=>import('./OrderCollaboration.vue'))
const AssetLife=defineAsyncComponent(()=>import('./AssetLife.vue'))
const Implementation=defineAsyncComponent(()=>import('./Implementation.vue'))
const Imports=defineAsyncComponent(()=>import('./Imports.vue'))
const page=computed(()=>String(route.params.page||'home'))
const id=computed(()=>String(route.params.id||''))
const act=ref<InstanceType<typeof ActionDialog>>()
const current=computed(()=>page.value==='orders'?s.order(Number(id.value)):undefined)
const asset=computed(()=>page.value==='devices'?s.device(id.value):undefined)
const qr=ref('')
watch(asset,async d=>{
 qr.value=''
 if(!d)return
 const src=await (await import('qrcode')).toDataURL(d.code,{width:180})
 if(d.code===asset.value?.code)qr.value=src
},{immediate:true})
const tabs:Record<string,string>={audit:'操作日志',orders:'工单中心',accept:'待我验收',devices:'设备台账',tasks:'巡检任务',picks:'领料管理',stock:'库存与流水',users:'员工与账号',dict:'数据字典',inbox:'消息中心'}
const filter=ref(''),query=ref(''),board=ref('pending'),ledger=ref(false)
watch(page,()=>{filter.value=query.value='';ledger.value=false})
const matches=(...parts:unknown[])=>!query.value||parts.join(' ').toLowerCase().includes(query.value.trim().toLowerCase())
const accepts=(label:string)=>!filter.value||filter.value===label
const openOrder=(id:number)=>router.push('/orders/'+id)
const canReport=computed(()=>['PATROL','CHIEF'].includes(s.role))
const actionMap:Record<string,string[]>={
 待复审:['复审退回','复审通过'],待审核:['退回补充','审核通过'],待派单:['派单'],待补充:['重新提交'],待接单:['接单'],
 已接单:['开始维修'],待开工:['开始维修'],维修中:['申请领料','提交完工'],待验收:['退回返修','验收通过']
}
function actions(o:Order):string[]{
 if(s.role==='CHIEF'&&o.orderType==='MAINT'&&o.status==='待审核')return ['审核通过']
 if(s.role==='LEAD'&&o.status==='待复审')return actionMap['待复审']||[]
 const me=s.user?.username
 if(s.role==='CHIEF'&&o.status==='待接单')return ['改派']
 const allowed=(o.status==='待审核'&&s.role==='CHIEF'&&o.reporter!==me)
  ||(o.status==='待派单'&&s.role==='CHIEF')
  ||(o.status==='待验收'&&s.role==='QA'&&o.assignee!==me)
  ||(o.status==='待补充'&&o.reporter===me)
  ||(s.role==='TECH'&&o.assignee===me&&['待接单','已接单','待开工','维修中'].includes(o.status))
 return allowed?actionMap[o.status]||[]:[]
}
function pickActions(p:Picking):string[]{
 if(p.status==='待审批'&&s.role==='CHIEF')return ['驳回','批准']
 if(p.status==='待出库'&&s.role==='STORE')return ['确认出库']
 if(['待出库','待审批'].includes(p.status)&&s.role==='TECH'&&s.order(p.orderId)?.assignee===s.user?.username)return ['撤回']
 return []
}
const orders=computed(()=>[...s.db.orders].sort((a,b)=>b.id-a.id))
const needs=computed(()=>orders.value.filter(o=>actions(o).some(a=>a!=='改派')))
const sortedTasks=computed(()=>[...s.db.tasks].sort((a,b)=>{
 const pending=Number(b.status==='待巡检')-Number(a.status==='待巡检')
 return pending||(a.status==='待巡检'?a.period.localeCompare(b.period)||a.id-b.id:b.id-a.id)
}))
const tasks=computed(()=>s.db.tasks.filter(t=>t.status==='待巡检'))
const picks=computed(()=>s.db.pickings.filter(p=>pickActions(p).some(a=>a!=='撤回')))
const latest=computed(()=>[...s.db.inbox].sort((a,b)=>b.id-a.id))
const counters=computed(()=>[
 {name:'待办工单',n:needs.value.length,icon:ClipboardList,url:'/orders',show:['CHIEF','TECH','QA','PATROL','LEAD'].includes(s.role),color:'blue'},
 {name:'待巡检任务',n:tasks.value.length,icon:ClipboardCheck,url:'/tasks',show:['CHIEF','PATROL'].includes(s.role),color:'warn'},
 {name:'领料待处理',n:picks.value.length,icon:Boxes,url:'/picks',show:['CHIEF','STORE'].includes(s.role),color:'ok'},
 {name:'备件预警',n:s.db.stock.filter(b=>b.qty<=b.threshold).length,icon:Boxes,url:'/stock',show:['STORE','ADMIN'].includes(s.role),color:'bad'},
 {name:'在册设备',n:s.db.devices.length,icon:Package,url:'/devices',show:!['CHIEF','SUMMARY','IMPLEMENTER'].includes(s.role),color:'blue'},
 {name:'未读消息',n:s.unread,icon:Bell,url:'/inbox',show:true,color:'violet'}
].filter(c=>c.show))
const shortcuts=computed(()=>[
 {name:'分配巡检',icon:ClipboardCheck,show:s.role==='CHIEF',run:()=>act.value?.open('分配巡检')},
 {name:'提交报修',icon:CirclePlus,show:canReport.value,run:()=>act.value?.open('提交报修')},
 {name:'巡检任务',icon:ScanLine,show:s.role==='PATROL',run:()=>router.push('/tasks')},
 {name:'待我验收',icon:CheckCheck,show:s.role==='QA',run:()=>router.push('/accept')},
 {name:'维修工单',icon:ClipboardList,show:s.role==='TECH',run:()=>router.push('/orders')},
 {name:'新增入库',icon:Boxes,show:s.role==='STORE',run:()=>act.value?.open('新增入库')},
 {name:'库存流水',icon:ListChecks,show:s.role==='STORE',run:()=>{router.push('/stock').then(()=>ledger.value=true)}},
 {name:'导入导出',icon:FileSpreadsheet,show:['ADMIN','IMPLEMENTER'].includes(s.role),run:()=>router.push('/imports')},
 {name:'员工账号',icon:Users,show:s.role==='ADMIN',run:()=>router.push('/users')},
 {name:'故障分类',icon:ListChecks,show:s.role==='ADMIN',run:()=>router.push('/dict')},
 {name:'设备台账',icon:MonitorCog,show:true,run:()=>router.push('/devices')},
 {name:'领料管理',icon:Truck,show:['CHIEF','TECH','STORE'].includes(s.role),run:()=>router.push('/picks')},
 {name:'消息中心',icon:Bell,show:['QA','PATROL','TECH'].includes(s.role),run:()=>router.push('/inbox')},
].filter(i=>i.show))
const work=computed(()=>[
 ...needs.value.map(o=>({id:o.no,title:o.description,sub:o.no+' · '+o.deviceCode+' '+(s.device(o.deviceCode)?.name||''),status:o.status,icon:ClipboardList,run:()=>openOrder(o.id)})),
 ...picks.value.map(p=>({id:'pick'+p.id,title:'领料 · '+(s.part(p.partCode)?.name||p.partCode)+' × '+p.qty,sub:'领料单 #'+p.id+' · '+p.bin,status:p.status,icon:Truck,run:()=>router.push('/picks/'+p.id)})),
 ...tasks.value.filter(t=>t.assignee===s.user?.username).map(t=>({id:'task'+t.id,title:'巡检 · '+(s.device(t.deviceCode)?.name||t.deviceCode),sub:t.period+' · '+t.deviceCode,status:t.status,icon:ClipboardCheck,run:()=>act.value?.open('巡检反馈',{task:t})})),
 ...s.db.stock.filter(b=>['STORE','ADMIN'].includes(s.role)&&b.qty<=b.threshold).map(b=>({id:b.bin+b.partCode,title:(s.part(b.partCode)?.name||b.partCode)+' · 余 '+b.qty,sub:b.partCode+' · '+b.bin,status:'库存预警',icon:Boxes,run:()=>router.push('/stock')}))
])
const desk=computed(()=>board.value==='pending'?work.value:orders.value.slice(0,8).map(o=>({id:o.id,title:o.description,sub:o.no+' · '+stamp(o.createdAt),status:o.status,icon:ClipboardList,run:()=>openOrder(o.id)})))
const states=computed(()=>[...new Set((page.value==='orders'?s.db.orders:page.value==='picks'?s.db.pickings:s.db.tasks).map(i=>i.status))])
const records=computed(()=>orders.value.filter(o=>
 (!asset.value||o.deviceCode===asset.value.code)&&(asset.value||(page.value==='accept'?o.status==='待验收':accepts(o.status))&&matches(o.no,o.deviceCode,o.description,s.device(o.deviceCode)?.name))))
const timeline=computed(()=>s.db.events.filter(e=>e.orderId===current.value?.id).sort((a,b)=>a.createdAt.localeCompare(b.createdAt)))
const items=computed(()=>s.db.pickings.filter(p=>current.value?p.orderId===current.value.id:(!id.value||p.id===Number(id.value))&&accepts(p.status)&&matches(p.id,s.order(p.orderId)?.no,p.partCode,s.part(p.partCode)?.name)))
async function read(m:{id:number,orderId:number|null,seen:boolean}){
 try{
  if(!m.seen){await s.call('/inbox/'+m.id+'/read',{});await s.refresh()}
  if(m.orderId&&s.order(m.orderId)&&s.role!=='ADMIN')openOrder(m.orderId)
  else router.push('/inbox')
 }catch(e){ElMessage.error(feedback(e))}
}
const saving=ref(false)
async function toggle(u:{enabled:boolean,name:string,username?:string}){
 if(saving.value)return
 const label=u.enabled?'停用':'启用'
 if(!(await ElMessageBox.confirm('确定'+label+'「'+u.name+'」？','确认变更',{confirmButtonText:label,cancelButtonText:'取消'}).catch(()=>false)))return
 saving.value=true
 try{await s.commit(u.username?'/users/'+u.username:'/categories',u.username?{enabled:!u.enabled}:{name:u.name,enabled:!u.enabled})}
 catch(e){ElMessage.error(feedback(e))}
 finally{saving.value=false}
}
</script>

<template>
<ActionDialog ref="act"/>
<div v-if="page==='home'">
 <div class="heading"><div><h1>我的工作台</h1><div class="sub"><CalendarDays/>{{today()}} <span>·</span>澜湾海洋馆</div></div>
  <button class="primary" v-if="shortcuts[0]" @click="shortcuts[0].run"><component :is="shortcuts[0].icon"/>{{shortcuts[0].name}}</button>
 </div>
 <section class="card metrics">
  <RouterLink v-for="c in counters" :key="c.name" :to="c.url"><i :class="c.color"><component :is="c.icon"/></i><div><small>{{c.name}}</small><strong>{{c.n}}</strong></div><ChevronRight/></RouterLink>
 </section>
 <div class="cols">
  <section class="card worklist">
   <div class="segments">
    <button :class="{active:board==='pending'}" @click="board='pending'">待我处理 <b>{{work.length}}</b></button>
    <button v-if="s.role!=='ADMIN'" :class="{active:board==='recent'}" @click="board='recent'">最近工单</button>
   </div>
   <button class="entry" v-for="d in desk" :key="d.id" @click="d.run"><i :class="d.icon===Truck?'ok':d.icon===ClipboardCheck?'warn':'blue'"><component :is="d.icon"/></i>
    <span class="grow"><strong>{{d.title}}</strong><small>{{d.sub}}</small></span>
    <span class="tag" :class="tone(d.status)">{{d.status}}</span><ChevronRight/>
   </button>
   <div v-if="!desk.length" class="blank"><Inbox/>{{board==='pending'?'暂无待处理事项':'暂无工单'}}</div>
  </section>
  <div class="stack">
   <section class="card pad"><h2>快捷操作</h2><div class="quick">
    <button v-for="i in shortcuts" :key="i.name" @click="i.run"><component :is="i.icon"/>{{i.name}}</button>
   </div></section>
   <section class="card pad">
    <div class="row between"><h2>最新消息</h2><RouterLink to="/inbox">全部 <ArrowUpRight/></RouterLink></div>
    <button v-for="m in latest.slice(0,4)" :key="m.id" class="notice" @click="read(m)">
     <span class="dot" :class="{muted:m.seen}"></span><span>{{m.title}}<small>{{stamp(m.createdAt)}}</small></span>
    </button>
    <p v-if="!latest.length" class="blank">暂无消息</p>
   </section>
  </div>
 </div>
</div>
<Monitoring v-else-if="['screen','monitor','map'].includes(page)"/>
<Enterprise v-else-if="['scope','assets','integration'].includes(page)"/>
<Knowledge v-else-if="page==='assistant'"/>
<StockPlus v-else-if="page==='materials'"/>
<Implementation v-else-if="page==='implementation'"/>
<Imports v-else-if="page==='imports'"/>
<template v-else>
 <button class="link back" v-if="id" @click="router.push('/'+page)"><ArrowLeft/>返回{{tabs[page]}}</button>
 <div v-if="current" class="heading">
  <div>
   <h1>{{current.description}} <span class="tag" :class="tone(current.status)">{{current.status}}</span></h1>
   <div class="sub">{{current.no}} <span>·</span>{{stamp(current.createdAt)}} 报修</div>
  </div>
  <div class="row actions" v-if="actions(current).length">
   <button v-for="a in actions(current)" :key="a" :class="{primary:a===actions(current).at(-1)}" @click="act?.open(a,{order:current})">{{a}}</button>
  </div>
 </div>
 <div v-else-if="!asset" class="heading">
  <h1>{{tabs[page]}}</h1>
  <button class="primary" v-if="page==='tasks'&&s.role==='CHIEF'" @click="act?.open('分配巡检')"><CirclePlus/>分配巡检</button>
  <button class="primary" v-if="page==='orders'&&canReport" @click="act?.open('提交报修')"><CirclePlus/>提交报修</button>
  <button class="primary" v-if="page==='stock'&&s.role==='STORE'" @click="act?.open('新增入库')"><CirclePlus/>新增入库</button>
  <button class="primary" v-if="page==='dict'" @click="act?.open('新增分类')"><CirclePlus/>新增分类</button>
  <NewEmployee v-if="page==='users' && s.role==='ADMIN' && !s.session.demo"/>
 </div>
 <div v-if="asset" class="card pad row between space">
  <div><h1>{{asset.name}} <span class="tag" :class="tone(asset.status)">{{asset.status}}</span></h1><p>{{asset.code}} · {{asset.area}} · {{asset.model}}</p>
   <div class="row">
    <button v-if="canReport" class="primary" @click="act?.open('提交报修',{device:asset.code})">提交报修</button>
    <RouterLink class="button" v-if="['CHIEF','LEAD','PATROL','TECH','QA'].includes(s.role)" :to="'/map/'+encodeURIComponent(asset.code)">场馆定位</RouterLink>
   </div>
  </div>
  <img :src="qr" :alt="asset.code+' 设备二维码'" width="116" height="116">
 </div>
 <AssetLife v-if="page==='devices'&&(!id||asset)&&['CHIEF','LEAD','ADMIN'].includes(s.role)" :key="s.user?.username+'-'+id" :code="id" />
 <div v-if="id&&((page==='orders'&&!current)||(page==='devices'&&!asset))" class="card blank">未找到记录或当前岗位无权访问</div>
 <div v-else :class="{cols:!!current}">
  <div class="stack">
   <section v-if="current" class="card pad">
    <h2>工单信息</h2>
    <div class="details">
     <div><small>故障设备</small><RouterLink :to="'/devices/'+encodeURIComponent(current.deviceCode)">{{current.deviceCode}} {{s.device(current.deviceCode)?.name}}</RouterLink></div>
     <div><small>所在位置</small>{{s.device(current.deviceCode)?.area||'—'}}</div>
     <div><small>审批轮次</small>第 {{current.reviewRound}} 轮 · {{current.priority}} <span v-if="current.estimate!=null">· 预计 {{current.estimate}} 元</span></div>
     <div><small>故障分类</small>{{current.category}}</div>
     <div><small>报修人</small>{{s.name(current.reporter)}}</div>
     <div><small>维修人员</small>{{s.name(current.assignee)}}</div>
    </div>
    <div v-for="e in timeline.filter(e=>['提交完工','退回返修','验收通过'].includes(e.action))" :key="e.createdAt+e.action" class="note"><small>{{e.action}} · {{s.name(e.actor)}}</small>{{e.note}}</div>
   </section>
   <OrderCollaboration v-if="current" :key="current.id" :order="current"/>
   <section class="card pad">
    <h2 v-if="current">领料记录</h2><h2 v-if="asset">维修历史</h2>
    <div v-if="!id" class="row filters">
     <div v-if="page==='stock'" class="row"><button v-for="(v,i) in ['库存余额','出入库流水']" :key="v" :class="{active:ledger===!!i}" @click="ledger=!!i">{{v}}</button></div>
     <label class="search"><Search/><input v-model="query" aria-label="搜索" placeholder="搜索编号或名称" type="search"></label>
     <select v-if="['orders','tasks','picks'].includes(page)" aria-label="筛选状态" v-model="filter"><option value="">全部状态</option><option v-for="v in states" :key="v">{{v}}</option></select>
     <select v-if="page==='inbox'" aria-label="筛选消息" v-model="filter"><option value="">全部消息</option><option>未读</option><option>已读</option><option>待办</option></select>
    </div>
    <div class="records">
    <template v-if="current||page==='picks'">
     <div v-for="p in items" :key="p.id" class="entry">
      <div class="grow"><div v-for="line in p.items" :key="line.bin+line.partCode"><strong>{{s.part(line.partCode)?.name||line.partCode}} × {{line.qty}} · {{line.bin}}</strong></div>
       <small>领料单 #{{p.id}} · {{p.warehouse}} <RouterLink v-if="!current&&s.order(p.orderId)" :to="'/orders/'+p.orderId">{{s.order(p.orderId)?.no}}</RouterLink> {{p.issueNo}}</small>
      </div>
      <span :class="tone(p.status)" class="tag">{{p.status}}</span>
      <div class="row"><button v-if="s.role==='STORE'&&['待出库','已出库'].includes(p.status)" @click="act?.check(p)">查凭证</button>
      <button v-for="a in pickActions(p)" :key="a" :class="{primary:['确认出库','批准'].includes(a)}" @click="act?.open(a,{pick:p})">{{a}}</button></div>
     </div>
    </template>
    <template v-else-if="page==='orders'||page==='accept'||asset">
     <button v-for="o in records" :key="o.id" class="entry" @click="openOrder(o.id)">
      <div class="grow"><strong>{{o.description}}</strong><small>{{o.no}} · {{o.deviceCode}} · {{stamp(o.createdAt)}}</small></div>
      <span class="desktop">{{s.name(o.assignee)}}</span>
      <span :class="tone(o.status)" class="tag">{{o.status}}</span><ChevronRight/>
     </button>
    </template>
    <template v-else-if="page==='tasks'">
     <div class="entry" v-for="t in sortedTasks.filter(t=>accepts(t.status)&&matches(t.deviceCode,s.device(t.deviceCode)?.name,t.period))" :key="t.id">
      <div class="grow"><strong>{{t.deviceCode}} {{s.device(t.deviceCode)?.name}}</strong><small>#{{t.id}} · {{s.device(t.deviceCode)?.area}} · {{t.period}} · {{s.name(t.assignee)}}</small>{{t.remark}}</div>
      <span class="tag" :class="tone(t.status)">{{t.status}}</span>
      <RouterLink v-if="t.status==='待巡检'" class="button" :to="'/map/'+encodeURIComponent(t.deviceCode)" :aria-label="t.deviceCode+' 场馆定位'">定位</RouterLink>
      <button class="primary" v-if="t.assignee===s.user?.username&&t.status==='待巡检'" @click="act?.open('巡检反馈',{task:t})">执行巡检</button>
     </div>
    </template>
    <template v-else-if="page==='devices'">
     <button v-for="d in s.db.devices.filter(d=>matches(d.name,d.code,d.area,d.model))" :key="d.code" class="entry" @click="router.push('/devices/'+encodeURIComponent(d.code))">
      <i class="blue"><MonitorCog/></i><div class="grow"><strong>{{d.name}}</strong><small>{{d.code}} · {{d.model}} · {{d.area}}</small></div>
      <span class="tag" :class="tone(d.status)">{{d.status}}</span><ChevronRight/>
     </button>
    </template>
    <template v-else-if="page==='stock'">
     <template v-if="!ledger">
      <div class="entry" v-for="b in s.db.stock.filter(b=>matches(s.part(b.partCode)?.name,b.bin,b.partCode))" :key="b.warehouse+b.partCode+b.bin">
       <div class="grow"><strong>{{s.part(b.partCode)?.name||b.partCode}}</strong><small>{{b.warehouse}} · {{b.partCode}} · {{b.bin}} · 预警下限 {{b.threshold}}</small></div>
       <span v-if="b.qty<=b.threshold" class="tag bad">库存预警</span><strong>{{b.qty}} {{s.part(b.partCode)?.unit}}</strong>
      </div>
     </template>
     <template v-else>
      <div class="entry" v-for="(b,i) in s.db.ledger.filter(b=>matches(s.part(b.partCode)?.name,b.bin,b.partCode,b.voucher))" :key="i">
       <div class="grow"><strong>{{b.kind==="OPENING"?"期初":b.kind}} · {{s.part(b.partCode)?.name}} · {{b.voucher}}</strong><small>{{stamp(b.createdAt)}} · {{b.warehouse}} · {{b.partCode}} · {{b.bin}} · {{s.name(b.actor)}}</small></div>
       <span v-if="b.price!=null">¥ {{Number(b.price).toFixed(2)}}</span>
       <strong :class="b.delta<0?'loss':'gain'">{{b.delta>0?'+':''}}{{b.delta}}</strong>
      </div>
     </template>
    </template>
    <template v-else-if="page==='inbox'">
     <button v-for="m in latest.filter(m=>matches(m.title,m.id)&&(accepts(m.seen?'已读':'未读')||(filter==='待办'&&!m.done)))" :key="m.id" class="entry" @click="read(m)">
      <span class="dot" :class="{muted:m.seen}"></span><span class="grow">{{m.title}}<small>{{stamp(m.createdAt)}} · {{m.seen?'已读':'未读'}}</small></span>
      <span class="tag" :class="m.done?'ok':'warn'">{{m.done?'已办结':'待办'}}</span><ChevronRight/>
     </button>
    </template>
    <template v-else-if="page==='users'">
     <div v-for="u in s.db.users.filter(u=>matches(u.name,u.username,u.role))" :key="u.username" class="entry">
      <div class="grow"><strong>{{u.name}}</strong><small>{{u.username}} · {{u.department}} · {{u.role}}</small></div>
      <span class="tag" :class="u.enabled?'ok':'gray'">{{u.enabled?'启用':'停用'}}</span>
      <button :disabled="saving||u.username===s.user?.username" @click="toggle(u)">{{u.enabled?'停用':'启用'}}</button>
     </div>
    </template>
    <template v-else-if="page==='audit'">
     <div v-for="a in s.db.audit.filter(a=>matches(a.actor,a.requestId,a.route,a.status))" :key="a.requestId" class="entry">
      <div class="grow"><strong>{{a.actor}} · {{a.route}}</strong><small>{{stamp(a.createdAt)}} · {{a.requestId}}</small></div>
      <span class="tag" :class="a.status<400?'ok':'bad'">{{a.status}}</span>
     </div>
    </template>
    <template v-else-if="page==='dict'">
     <div v-for="c in s.db.categories.filter(c=>matches(c.name))" :key="c.name" class="entry">
      <div class="grow">{{c.name}}<small>故障分类</small></div>
      <span class="tag" :class="c.enabled?'ok':'gray'">{{c.enabled?'启用':'停用'}}</span>
      <button :disabled="saving" @click="toggle(c)">{{c.enabled?'停用':'启用'}}</button>
     </div>
    </template>
    <div class="blank"><Inbox/>{{query||filter?'没有符合条件的记录':'暂无记录'}}<button v-if="query||filter" class="link" @click="query=filter=''">清空筛选</button></div>
    </div>
   </section>
  </div>
  <section v-if="current" class="card pad">
   <h2>处理时间线</h2>
   <ol class="timeline">
    <li v-for="(e,i) in timeline" :key="i">
     <small>{{stamp(e.createdAt)}}</small>
     <strong>{{e.action}} · {{s.name(e.actor)}}</strong>
     <p v-if="e.note&&e.note!==e.action">{{e.note}}</p>
    </li>
   </ol>
   <p v-if="!timeline.length" class="blank">暂无处理记录</p>
  </section>
 </div>
</template>
</template>
