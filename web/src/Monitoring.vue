<script setup lang="ts">
import {ref, reactive, computed, onMounted, onBeforeUnmount, nextTick, watch} from 'vue'
import AlarmPair from './AlarmPair.vue'
import {useRoute} from 'vue-router'
import {Activity, CirclePlus, RefreshCw, MapPin, Settings2, X} from '@lucide/vue'
import {ElMessage} from 'element-plus'
import {init,use,type ECharts} from 'echarts/core'
import {LineChart, BarChart} from 'echarts/charts'
import {GridComponent, TooltipComponent, LegendComponent, MarkLineComponent, AriaComponent} from 'echarts/components'
import {CanvasRenderer} from 'echarts/renderers'
import {feedback, useOps, stamp, today, ApiError} from './store'

use([LineChart,BarChart,GridComponent,TooltipComponent,LegendComponent,MarkLineComponent,AriaComponent,CanvasRenderer])
type Limits={low:number,high:number,cycles:number,revision:number}
type Point=Limits & {code:string,deviceCode:string,deviceName:string,area:string,deviceStatus:string,site:string,x:number,y:number,
  metric:string,unit:string,latest:number|null,state:string,sampledAt:number|null,consecutive:number,activeId:number|null,lastRule:number|null,starts:number}
type EventRow={id:number,code:string,revision:number,openedAt:number,lastAt:number,direction:number,peak:number,
  restoredAt:number|null,acknowledgedBy:string|null,ackAt:number|null,conclusion:string|null,orderNo:string|null}
type Snapshot={now:number,points:Point[],alarms:EventRow[],mqtt:string,devices:{code:string,name:string,area:string,status:string}[]}
type History={samples:{sampledAt:number,receivedAt:number,messageId:string,amount:number,applied:boolean,revision:number,consecutive:number}[],
  gaps:{sinceMs:number,resumedMs:number}[],rules:(Limits&{author:string,starts:number})[]}
type Metrics={trend:{date:string,created:number,accepted:number}[],devices:number,failed:number,faultRate:number|null,created:number,
  area:string,areas?:string[],from:string,to:string,overdue:number,measured:number,snapshot?:string,detailCount?:number,
  accepted:number,repairMinutes:number|null,totalMinutes:number|null,timed:number,cost?:number,confirmed?:number,serverTime:string,
  details?:{id:number,no:string,area:string,deviceCode:string,status:string,repair?:number,sla?:number,elapsed?:number,createdAt:string,
    response?:number,overdue?:boolean,resolvedAt?:string,material?:number,labor?:number,total?:number}[]}
const s=useOps(),route=useRoute()
const page=computed(()=>route.params.page)
const screen=computed(()=>page.value==='screen'),map=computed(()=>page.value==='map')
const manager=computed(()=>s.role==='CHIEF'),operator=computed(()=>manager.value||s.role==='PATROL')
const snap=ref<Snapshot>(),selected=ref(''),history=ref<History>(),metrics=ref<Metrics>()
const area=ref(''),loading=ref(false),busy=ref(false),stale=ref(''),failure=ref('')
const fmt=(ms:number|null|undefined)=>ms==null?'—':stamp(new Date(ms).toISOString())
const areas=computed(()=>Array.from(new Set([...s.db.devices.map(d=>d.area),...(screen.value?metrics.value?.areas??[]:[])])))
const points=computed(()=>snap.value?.points.filter(p=>!area.value||p.area===area.value)||[])
const devices=computed(()=>snap.value?.devices.filter(d=>!area.value||d.area===area.value)||[])
const requested=computed(()=>map.value?String(route.params.id||''):'')
const targetDevice=computed(()=>devices.value.find(d=>d.code===requested.value))
const unlocated=computed(()=>devices.value.filter(d=>!points.value.some(p=>p.deviceCode===d.code)))
const point=computed(()=>points.value.find(p=>p.code===selected.value))
const alarmList=computed(()=>snap.value?.alarms.filter(a=>a.code===selected.value)||[])
const color=(p:Point)=>p.state==='正常'?'good':p.activeId!==null?'danger':p.state==='越限观察'?'warn':'idle'
const from=ref(stamp(new Date(Date.now()-6*86400000).toISOString()).slice(0,10)),to=ref(today())
const chart=ref<HTMLDivElement>()
const exporting=ref(false),detailKind=ref('all')
const shown=computed(()=>metrics.value?.details?.filter(item=>{
  if(detailKind.value==='overdue')return item.overdue
  if(detailKind.value==='priced')return item.total!=null
  if(detailKind.value==='accepted')return item.elapsed!=null
  return true
})??[])
const changedDates=computed(()=>from.value!==metrics.value?.from||to.value!==metrics.value?.to)
function drill(date:string){
  from.value=to.value=date
  detailKind.value='all'
  void load(true)
}
async function exportReport(){
  const m=metrics.value
  if(!m?.snapshot||exporting.value||changedDates.value||stale.value)return
  exporting.value=true
  try{
    const query=new URLSearchParams({from:m.from,to:m.to,area:m.area,snapshot:m.snapshot})
    const blob=await s.call<Blob>('/reports/operations.xlsx?'+query,undefined,undefined,true)
    if(metrics.value?.snapshot!==m.snapshot||changedDates.value){ElMessage.warning('筛选或数据已变更，请重新导出');return}
    const a=document.createElement('a')
    a.href=URL.createObjectURL(blob)
    a.download='运营明细-'+m.from+'-'+m.to+'.xlsx'
    a.click()
    setTimeout(()=>URL.revokeObjectURL(a.href),30000)
  }catch(e){
    if(e instanceof ApiError && [401,403].includes(e.status))metrics.value=undefined
    ElMessage.error(feedback(e))
  }finally{exporting.value=false}
}
let graph:ECharts|undefined, rev=0, timer=0

function draw(){
  if(!chart.value){graph?.dispose();graph=undefined;return}
  if(graph?.getDom()!==chart.value){graph?.dispose();graph=init(chart.value)}
  const fg=screen.value?'#c8dcec':'#526781',line=screen.value?'#24435e':'#e9eef4'
  const base={
    animation:false,aria:{enabled:true},tooltip:{trigger:'axis',renderMode:'richText'},
    grid:{left:14,top:34,right:36,bottom:8,containLabel:true},
    textStyle:{color:fg},
    yAxis:{type:'value',scale:!screen.value,minInterval:screen.value?1:undefined,splitLine:{lineStyle:{color:line}}},
  }
  if(screen.value&&metrics.value){
    const rows=metrics.value.trend
    graph.off('click')
    graph.on('click',event=>{
      const day=rows[event.dataIndex]
      if(day&&metrics.value?.details)drill(day.date)
    })
    graph.setOption({...base,legend:{textStyle:{color:fg}},
      xAxis:{type:'category',data:rows.map(r=>r.date.slice(5))},
      series:[{name:'新增报修',type:'bar',data:rows.map(r=>r.created),itemStyle:{color:'#4ecfc5',borderRadius:[4,4,0,0]}},
        {name:'验收通过',type:'bar',data:rows.map(r=>r.accepted),itemStyle:{color:'#579efb',borderRadius:[4,4,0,0]}}]},true)
  }else if(point.value&&history.value){
    const p=point.value,rows=history.value.samples.filter(r=>r.applied).reverse()
    const data:(number|null)[][]=[]
    rows.forEach((row,i)=>{
      const prev=rows[i-1]
      if(prev && Math.floor(row.sampledAt/60000)>Math.floor(prev.sampledAt/60000)+1)data.push([prev.sampledAt+60000,null])
      data.push([row.sampledAt,row.amount])
    })
    graph.setOption({...base,xAxis:{type:'time',axisLabel:{formatter:(x:number)=>fmt(x).slice(11,16)}},
      tooltip:{trigger:'axis',renderMode:'richText',valueFormatter:(v:unknown)=>String(v)+' '+p.unit},
      series:[{name:p.metric,type:'line',data,connectNulls:false,symbolSize:7,itemStyle:{color:'#165bcc'},
        areaStyle:{color:'#dceafb'},markLine:{symbol:'none',lineStyle:{color:'#b93238'},data:[{yAxis:p.high},{yAxis:p.low}]}}]},true)
  }
  graph.resize()
}

async function load(reset=false){
  const token=++rev
  if(reset){snap.value=undefined;metrics.value=undefined;history.value=undefined}
  loading.value=true
  try{
    const data=s.role==='SUMMARY'?undefined:await s.call<Snapshot>('/monitor')
    if(token!==rev)return
    const list=data?.points.filter(p=>!area.value||p.area===area.value)||[]
    const chosen=list.find(p=>p.code===selected.value) || (requested.value?list.find(p=>p.deviceCode===requested.value):list.find(p=>p.code==='T-01')||list[0])
    const detail=!screen.value&&!map.value&&chosen?await s.call<History>('/monitor/'+chosen.code+'/history'):undefined
    const report=screen.value?await s.call<Metrics>('/monitor/metrics?'+new URLSearchParams({area:area.value,from:from.value,to:to.value})):undefined
    if(token!==rev)return
    snap.value=data;selected.value=chosen?.code||'';history.value=detail;metrics.value=report
    stale.value=''
    if(alarm.value&&!alarmList.value.some(a=>a.id===alarm.value?.id))panel.value?.close()
    await nextTick()
    draw()
  }catch(e){
    if(token!==rev)return
    if(reset || e instanceof ApiError && [401,403].includes(e.status)){
      snap.value=undefined;metrics.value=undefined;history.value=undefined
      panel.value?.close()
    }
    stale.value=feedback(e)
  }finally{if(token===rev)loading.value=false}
}
function select(p:Point){
  if(screen.value)return
  selected.value=p.code;history.value=undefined
  if(!map.value)void load()
}
const panel=ref<HTMLDialogElement>(),mode=ref(''),alarm=ref<EventRow>()
const cfg=reactive({low:0,high:1,cycles:3,revision:0})
const field=reactive({code:'',metric:'',unit:'',x:50,y:50,deviceCode:''})
const form=reactive({deviceCode:'',action:'check',note:'',orderNo:'',priority:'普通',taskId:null as number|null,estimate:0})
const jointTasks=computed(()=>s.db.tasks.filter(t=>t.assignee===s.user?.username &&
    t.deviceCode===form.deviceCode && ['待巡检','已报修'].includes(t.status)))
watch(()=>[form.deviceCode,form.action],()=>{form.taskId=null})
function open(name:string,event?:EventRow){
  failure.value='';mode.value=name;alarm.value=event
  const p=point.value
  if(name==='新增测点'){
    Object.assign(field,{code:'',metric:'',unit:'',x:50,y:50,deviceCode:devices.value[0]?.code||''})
    Object.assign(cfg,{low:0,high:100,cycles:3,revision:0})
  }else if(p){
    Object.assign(cfg,{low:p.low,high:p.high,cycles:p.cycles,revision:p.revision})
    Object.assign(form,{deviceCode:p.deviceCode,action:'check',note:'',orderNo:'',priority:'普通',taskId:null,estimate:0})
  }
  panel.value?.showModal()
}
async function write(path:string,data:unknown){
  if(busy.value)return
  failure.value='';busy.value=true
  try{
    const res=await s.call<{result?:string}|null>('/monitor/'+path,data)
    panel.value?.close()
    ElMessage.success(res?.result||'配置已保存')
    await s.refresh()
    await load()
  }catch(e){
    failure.value=feedback(e)
    if(!panel.value?.open)ElMessage.error(failure.value)
  }finally{busy.value=false}
}
function save(){
  if(mode.value==='核查告警'&&alarm.value)void write('alarms/'+alarm.value.id,{...form,orderNo:form.action==='link'?form.orderNo:null})
  else if(mode.value==='新增测点')void write('points',{...field,limits:cfg})
  else void write(selected.value+'/rules',cfg)
}
watch([page,area,requested],()=>{selected.value='';panel.value?.close();void load(true)})
watch(()=>s.db.devices.map(d=>d.code).join(','),()=>{area.value='';void load(true)})
function resize(){graph?.resize()}
onMounted(()=>{
  void load()
  timer=window.setInterval(()=>{if(!loading.value&&!busy.value)void load()},15000)
  window.addEventListener('resize',resize)
})
onBeforeUnmount(()=>{rev++;window.clearInterval(timer);window.removeEventListener('resize',resize);graph?.dispose()})
</script>
<template>
<section class="monitor" :class="{night:screen}">
  <div class="heading">
    <div><h1>{{screen?'运营大屏':map?'二维场馆图':'环境监测'}}</h1>
      <small v-if="screen&&metrics">北京时间 · 更新于 {{stamp(metrics.serverTime)}} · 仅统计故障工单</small>
      <small v-else-if="snap">MQTT {{snap.mqtt}} · 更新于 {{fmt(snap.now)}} · 每 15 秒刷新</small>
    </div>
    <div class="toolbar">
      <select v-if="areas.length" v-model="area" aria-label="区域筛选"><option value="">全部授权区域</option><option v-for="v in areas" :key="v">{{v}}</option></select>
      <button v-if="manager&&!screen&&!map" @click="open('新增测点')"><CirclePlus/>新增测点</button>
      <button @click="load()" :disabled="loading"><RefreshCw/>刷新</button>
    </div>
  </div>
  <p role="alert" v-if="stale" class="warning">{{stale}} {{snap||metrics?' · 上次数据已过期':' · 暂无可验证的数据'}}</p>
  <template v-if="screen">
    <form class="toolbar" @submit.prevent="load(true)">
      <label>起始日期<input type="date" v-model="from" required></label><label>截止日期<input type="date" v-model="to" required></label>
      <button class="primary">查询</button>
    </form>
    <template v-if="metrics">
      <p v-if="changedDates">当前数据为 {{metrics.from}} 至 {{metrics.to}}，请查询后导出。</p>
      <div class="kpis">
        <article><small>设备故障率</small><strong>{{metrics.faultRate===null?'—':metrics.faultRate+'%'}}</strong><small>{{metrics.devices?metrics.failed+' 台故障 / '+metrics.devices+' 台在管':'暂无统计基础'}}</small></article>
        <article><small>报修工单</small><strong>{{metrics.created}}</strong><small>期间通过验收 {{metrics.accepted}} 单</small></article>
        <article><small>平均实际维修</small><strong>{{metrics.repairMinutes??'—'}}</strong><small>分钟 · {{metrics.timed}} 单有维修计时</small></article>
        <article><small>平均报修至验收</small><strong>{{metrics.totalMinutes??'—'}}</strong><small>分钟 · {{metrics.accepted}} 单已验收</small></article>
        <article><small>修复超时</small><strong>{{metrics.overdue}}</strong><small>{{metrics.measured}} 单有最终提交记录 · 超过 30 分钟</small></article>
        <article v-if="metrics.cost!==undefined"><small>已核定维修费用</small><strong>{{metrics.cost.toFixed(2)}}</strong><small>元 · {{metrics.confirmed}} 单</small></article>
      </div>
      <div class="split">
        <article class="trend">
          <h2>工单趋势</h2><div ref="chart" class="chart" role="img" aria-label="区间内每日新增和验收的故障工单"></div>
          <details><summary>按日核对</summary>
            <div v-for="t in metrics.trend" :key="t.date" class="row">{{t.date}}<span>新增 {{t.created}}</span><span>验收 {{t.accepted}}</span>
              <button v-if="metrics.details" @click="drill(t.date)">查看当日</button>
            </div>
          </details>
        </article>
        <article v-if="snap" class="signals">
          <h2>当前测点 · {{points.filter(p=>p.activeId).length}} 个活动告警</h2>
          <div class="row" v-for="p in points" :key="p.code">
            <div><b>{{p.metric}}</b><small>{{p.code}} · {{p.deviceCode}} · {{p.area}}</small></div>
            <span>{{p.latest??'—'}} {{p.unit}}</span><span :class="color(p)">{{p.state}}{{p.state==='断报'&&p.activeId?' · 告警未恢复':''}}</span>
          </div>
          <p v-if="!points.length">当前范围没有监测点</p>
        </article>
      </div>
      <article>
        <details><summary>指标定义与范围</summary>
          <p>工单按报修时所在区域统计。故障率按区间内报修且通过审核的故障设备数，除以同期在管设备数。设备按所选范围去重，跨区后各区分母不能直接相加。</p>
          <p>维修计时累加各次开工或退回至提交的时间。修复从报修计至最终提交，全程计至验收。验收跨日按通过日期计入，未核定的时长不计入均值。</p>
          <p v-if="metrics.cost!==undefined">费用仅计可查看且已核定的订单，材料按实发减退料金额，加上核定人工费。</p>
        </details>
      </article>
      <article v-if="metrics.details">
        <div class="heading"><h2>统计依据</h2>
          <div class="toolbar">
            <select aria-label="筛选页面内工单" v-model="detailKind">
              <option value="all">全部明细</option><option value="accepted">期间验收</option>
              <option value="overdue">修复超时</option><option v-if="metrics.cost!==undefined" value="priced">已核定费用</option>
            </select>
            <button :disabled="loading||exporting||changedDates||!!stale" @click="exportReport">{{exporting?'正在导出':'导出区间明细'}}</button>
          </div>
        </div>
        <p>当前可查 {{metrics.detailCount}} 单，页面最多筛选前 200 单。导出包含区间内全部授权明细。调区后仅可回查当前仍有权限的工单。</p>
        <p v-if="!shown.length">暂无匹配的工单</p>
        <div class="row" v-for="o in shown" :key="o.id">
          <div><RouterLink class="drill-order" :to="'/orders/'+o.id">{{o.no}}</RouterLink><small>{{o.area}} · {{o.deviceCode}} · {{o.status}}</small></div>
          <div><span>首次响应 {{o.response??'—'}} 分钟</span><small>报修 {{stamp(o.createdAt)}}</small></div>
          <span>维修 {{o.repair??'—'}} 分钟</span><span :class="{danger:o.overdue}">修复 {{o.sla??'—'}} 分钟</span><span>全程 {{o.elapsed??'—'}} 分钟</span>
          <div v-if="o.total!=null">¥{{o.total.toFixed(2)}}<small>材料 {{o.material?.toFixed(2)}} · 人工 {{o.labor?.toFixed(2)}}</small></div>
        </div>
      </article>
    </template>
  </template>
  <template v-else-if="snap&&map">
    <article>
      <p v-if="requested&&!targetDevice" class="warning" role="status">当前范围内未找到设备，请核对园区和区域。</p>
      <p v-else-if="targetDevice&&unlocated.some(d=>d.code===requested)" class="warning" role="status">
       {{targetDevice.code}} · {{targetDevice.name}} 未定位，尚无关联测点。
       <RouterLink :to="'/devices/'+encodeURIComponent(requested)">返回设备台账</RouterLink>
      </p>
      <div class="plan">
        <div class="zone z1">A 区</div><div class="zone z2">B 区</div>
        <div class="zone z3">设备间</div><div class="zone z4">通行区</div>
        <button v-for="p in points" :key="p.code" class="pin" :class="[color(p),{chosen:p.code===selected}]"
          :style="{left:Math.min(89,Math.max(11,p.x))+'%',top:Math.min(90,Math.max(10,p.y))+'%'}" @click="select(p)">
          <MapPin/>{{p.code}}<small>{{p.state}}</small>
        </button>
      </div>
      <p>示意平面，不按实际比例绘制。位置以台账区域为准。</p>
      <div v-if="point" class="row">
        <div><h2>{{point.deviceCode}} · {{point.deviceName}}</h2><small>{{point.area}} · {{point.deviceStatus}}</small></div>
        <div>{{point.metric}} {{point.latest??'—'}} {{point.unit}}<small>采样 {{fmt(point.sampledAt)}}</small></div>
        <span :class="color(point)">{{point.state}} {{point.activeId?' · 告警 #'+point.activeId:''}}</span>
        <RouterLink :to="'/devices/'+point.deviceCode">查看台账</RouterLink>
      </div>
      <div class="row" v-for="a in alarmList.slice(0,3)" :key="a.id">
        告警 #{{a.id}} · {{a.restoredAt?'已恢复':'未恢复'}}<span>{{a.orderNo||'暂无可见工单'}}</span>
      </div>
      <details><summary>未定位设备 · {{unlocated.length}}</summary>
        <RouterLink class="row" v-for="d in unlocated" :key="d.code" :to="'/devices/'+d.code">{{d.code}} · {{d.name}}<span>查看台账</span></RouterLink>
      </details>
    </article>
  </template>
  <div v-else-if="snap" class="columns">
    <article>
      <h2>测点列表 · {{points.length}}</h2>
      <p v-if="!points.length">未配置测点或当前没有授权。</p>
      <button v-for="p in points" :key="p.code" class="point" :class="{selected:selected===p.code}" @click="select(p)">
        <span>{{p.code}} · {{p.metric}}<small>{{p.area}} / {{p.deviceName}}</small></span>
        <span :class="color(p)">{{p.state}}<small>{{p.latest??'—'}} {{p.unit}}</small></span>
      </button>
    </article>
    <div v-if="point" class="detail">
      <article>
        <div class="heading"><div><h2>{{point.code}} · {{point.metric}} <span :class="color(point)">{{point.state}}</span></h2>
          <small>{{point.deviceCode}} · {{point.deviceName}} · {{point.area}}</small></div>
          <button v-if="manager" @click="open('设置规则')"><Settings2/>设置规则</button>
        </div>
        <div class="measure"><b>{{point.latest??'—'}} {{point.unit}}</b><span>最近采样 {{fmt(point.sampledAt)}}</span></div>
        <p>规则 v{{point.revision}} · 正常范围 {{point.low}} 至 {{point.high}} {{point.unit}} · 连续 {{point.cycles}} 次判定
          {{point.starts>snap.now/60000?' · 下一采样周期生效':''}}</p>
        <p v-if="point.activeId">活动告警 #{{point.activeId}} · 按触发版本判断恢复，当前连续正常 {{point.consecutive}} 次。</p>
        <div class="chart" v-if="history?.samples.length" ref="chart"></div>
        <div v-else-if="history" class="empty">
          <Activity/><p>暂无有效采样</p>
          <button class="primary" v-if="manager&&s.session.demo" :disabled="busy" @click="write(selected+'/demo',{})">回放模拟越限</button>
        </div>
        <details v-if="history">
          <summary>读数、断报与规则版本</summary>
          <p v-for="g in history.gaps" :key="g.sinceMs">断报 {{fmt(g.sinceMs)}} 至 {{fmt(g.resumedMs)}}</p>
          <div class="row" v-for="r in history.rules" :key="r.revision">v{{r.revision}} · {{r.low}} 至 {{r.high}} · {{r.cycles}} 次<span>{{r.author}} · {{r.starts?fmt(r.starts*60000):'初始化'}}</span></div>
          <div class="row" v-for="r in history.samples" :key="r.messageId">
            <div>采样 {{fmt(r.sampledAt)}}<small>接收 {{fmt(r.receivedAt)}}</small><small>{{r.messageId}}</small></div>
            <span>{{r.amount}} {{point.unit}}</span><span>{{r.applied?'已采纳 · v'+r.revision:'仅历史'}}</span>
          </div>
        </details>
      </article>
      <article>
        <AlarmPair v-if="manager" :key="point.code" :point="point.code" :peers="snap.points.filter(p=>p.area===point?.area&&p.code!==point?.code)"/>
        <h2>告警与现场核查</h2>
        <p v-if="!alarmList.length">暂无告警记录</p>
        <div class="row" v-for="a in alarmList" :key="a.id">
          <div>
            <b>#{{a.id}} · {{a.direction===1?'高于上限':'低于下限'}} · 极值 {{a.peak}} {{point.unit}}</b>
            <small>触发 {{fmt(a.openedAt)}} · v{{a.revision}}</small>
            <small>{{a.ackAt?'确认 '+fmt(a.ackAt)+' · '+a.acknowledgedBy:'待确认'}} · {{a.restoredAt?'恢复 '+fmt(a.restoredAt):'尚未恢复'}}</small>
            <p v-if="a.orderNo&&!a.conclusion">规则已关联 {{a.orderNo}} · 请核查现场</p>
            <p v-if="a.conclusion">{{a.conclusion}} {{a.orderNo||''}}</p>
          </div>
          <button v-if="operator&&!a.ackAt" :disabled="busy" @click="write('alarms/'+a.id,{action:'ack'})">确认告警</button>
          <button v-else-if="operator&&!a.conclusion" :disabled="busy" @click="open('核查告警',a)">现场核查</button>
        </div>
      </article>
    </div>
  </div>
  <p v-if="loading&&!metrics&&!snap" role="status">正在读取授权范围…</p>
  <dialog ref="panel" aria-label="监测操作">
    <form @submit.prevent="save">
      <div class="heading"><h2>{{mode}} · {{selected}}</h2><button class="icon" type="button" @click="panel?.close()" aria-label="关闭"><X/></button></div>
      <template v-if="mode==='核查告警'">
        <label>处理方式<select v-model="form.action"><option value="check">现场无设备故障</option><option value="report">提交报修</option><option value="link">关联已有工单</option></select></label>
        <label v-if="form.action!=='check'">故障设备<select v-model="form.deviceCode" required>
          <option v-for="d in devices.filter(d=>d.area===point?.area)" :key="d.code" :value="d.code">{{d.code}} · {{d.name}}</option>
        </select></label>
        <label v-if="form.action==='link'">已有工单号<input v-model.trim="form.orderNo" required></label>
        <template v-if="form.action==='report'">
          <label v-if="s.role==='PATROL'">本人巡检任务（可选）
            <select v-model="form.taskId"><option :value="null">仅从告警报修</option>
              <option v-for="t in jointTasks" :key="t.id" :value="t.id">#{{t.id}} · {{t.period}} · {{t.status}}</option>
            </select>
            <small v-if="form.taskId">请先在现场核对设备编号。已报修的任务沿用原单，待巡检的任务将同时记录为异常。</small>
          </label>
          <label>优先级<select v-model="form.priority"><option>普通</option><option>紧急</option></select></label>
          <label>预计费用（元）<input type="number" min="0" step="0.01" required v-model.number="form.estimate"></label>
        </template>
        <label>核查结论<textarea required v-model.trim="form.note" maxlength="500"/></label>
      </template>
      <template v-else>
        <template v-if="mode==='新增测点'">
          <label>测点编码<input v-model.trim="field.code" pattern="[A-Z0-9_\-]{1,40}" placeholder="例如 T-03" required></label>
          <label>监测设备<select v-model="field.deviceCode" required><option v-for="d in devices" :key="d.code" :value="d.code">{{d.code}} · {{d.name}}</option></select></label>
          <div class="pair"><label>指标<input v-model.trim="field.metric" required></label><label>单位<input v-model.trim="field.unit" required></label></div>
          <div class="pair"><label>水平位置 %<input v-model.number="field.x" type="number" min="0" max="100" required></label><label>垂直位置 %<input v-model.number="field.y" type="number" min="0" max="100" required></label></div>
        </template>
        <div class="pair"><label>正常下限<input v-model.number="cfg.low" type="number" step="0.00001" required></label><label>正常上限<input v-model.number="cfg.high" type="number" step="0.00001" required></label></div>
        <label>连续采样次数<input v-model.number="cfg.cycles" type="number" min="1" max="60" required></label>
        <small>端点值为正常。变更从下一分钟生效，已有告警按触发规则恢复。</small>
      </template>
      <p v-if="failure" class="warning" role="alert">{{failure}}</p>
      <button class="primary" :disabled="busy">确认提交</button>
    </form>
  </dialog>
</section>
</template>
<style scoped>
.monitor{display:grid;gap:18px;min-width:0;grid-template-columns:minmax(0,1fr)}
.heading,.toolbar,.row,.measure{display:flex;align-items:center;gap:12px;flex-wrap:wrap}
.heading,.row,.measure{justify-content:space-between}
.toolbar{align-items:flex-end}
.monitor small{display:block;color:#67798f;margin-top:5px;font-weight:400}
.monitor h2{font-size:17px;margin:0 0 8px}
.monitor article{min-width:0;background:white;padding:20px;border-radius:14px;border:1px solid #dfe6ed}
.monitor .warning{padding:12px;background:#ffece7;color:#9f3229}
.toolbar input,.toolbar select{width:auto}
.kpis,.split,.columns,.pair,.detail{display:grid;gap:14px;min-width:0;align-content:start}
.kpis{grid-template-columns:repeat(auto-fit,minmax(150px,1fr))}
.kpis strong,.measure b{display:block;font-size:28px;font-variant-numeric:tabular-nums;margin:12px 0}
.split{grid-template-columns:repeat(auto-fit,minmax(min(100%,390px),1fr))}
.row{padding:13px 0;border-top:1px solid #8794a533;overflow-wrap:anywhere}
.night{color:#dceefc;background:#091b30;padding:20px;border-radius:16px}
.night article{background:#102942;border-color:#26435e}
.night .drill-order{color:#83dfef;text-decoration:underline;text-underline-offset:3px;font-weight:600}
.night small,.night p,.night label{color:#b1c7d8}
.night :is(input,select,button:not(.primary)){color:#192f46}
.night :is(h1,h2){color:white}.night .kpis strong{color:#74efdc}
.chart{height:260px;min-width:0;width:100%}
.monitor summary{cursor:pointer;padding:10px 0}
.plan{position:relative;height:390px;background:#f0f5f9;border-radius:10px}
.zone{position:absolute;width:48%;height:46%;padding:12px;background:#deedf6;color:#607d90;border:1px dashed #b2ccdd;border-radius:16px}
.z1,.z3{left:1%}.z2,.z4{right:1%}.z1,.z2{top:2%}.z3,.z4{bottom:2%;background:#dce9e9}
.pin{display:block;position:absolute;transform:translate(-50%,-50%);padding:7px;background:white;box-shadow:0 4px 16px #15365319;max-width:120px;overflow-wrap:anywhere}
.pin svg{width:14px;vertical-align:middle}
.pin.chosen{outline:2px solid #177d89;z-index:1}
.columns{grid-template-columns:270px minmax(0,1fr);align-items:start}
.columns>article{padding:14px}
.point{display:flex;width:100%;justify-content:space-between;text-align:left;margin-top:8px;padding:14px 10px;border-color:transparent}
.point span:last-child{text-align:right}.point.selected{background:#e9f7f6;border-color:#8ec6c7}
.empty{text-align:center;padding:32px}
.good{color:#087458}.warn{color:#975500}.danger{color:#b93238}.idle{color:#5c6b80}
.night .good{color:#6ee8c7}.night .danger{color:#ff9387}.night .warn{color:#ffcc74}.night .idle{color:#b3c8d8}
.pair{grid-template-columns:repeat(2,minmax(0,1fr))}
dialog{border:none;border-radius:16px;width:min(450px,96vw);padding:24px;color:#1c3448}
dialog::backdrop{background:#09213f73}
dialog form,dialog label{display:grid;gap:12px;min-width:0}
dialog label{gap:5px}
@media(max-width:800px){
.columns{grid-template-columns:minmax(0,1fr)}.columns>article{max-height:250px;overflow:auto}
.monitor article,.night{padding:12px}.pin{font-size:11px;padding:5px;max-width:65px}.pin svg{display:none}
.kpis strong{font-size:22px}.kpis{grid-template-columns:repeat(2,minmax(0,1fr))}.toolbar label{max-width:100%}
}
</style>
