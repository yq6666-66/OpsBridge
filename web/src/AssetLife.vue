<script setup lang="ts">
import {computed, nextTick, onMounted, reactive, ref} from 'vue'
import {ElMessage} from 'element-plus'
import {Printer, Download, MapPin, RefreshCw} from '@lucide/vue'
import {feedback, stamp, useOps, type Device} from './store'

type Profile = {id:number,serial_no:string,warranty_until:string,capitalized_on:string,cost:number,residual:number,useful_months:number,actor:string,saved_at:string}
type FileRow = {id:number,label:string,media_type:string,digest:string,bytes:number,actor:string,stored_at:string}
type Life = {
  canMove:boolean,price:boolean,asOf:string,
  asset:{area:string,lifecycle:string,next_due?:string,enabled_on:string,status:string},
  indicators:{openOrders:number,tasks:number,alarms:number},
  profile?:Profile, versions?:Profile[], images?:FileRow[],
  value?:{elapsed:number,accumulated:number,remaining:number},
  moves?:{id:number,from_area:string,to_area:string,actor:string,reason:string,moved_at:string}[]
}
const props=defineProps<{code:string}>()
const s=useOps(),path='/asset-life/'+encodeURIComponent(props.code)
const life=ref<Life>(),busy=ref(false),err=ref(''),file=ref<HTMLInputElement>(),label=ref('')
const selected=ref<string[]>([]),search=ref(''),labels=ref<(Device&{qr:string})[]>([])
const form=reactive({serial:'',warranty:'',start:'',cost:'',residual:'0',months:60})
const to=ref(''),reason=ref('')
const options=computed(()=>s.db.devices.filter(d=>[d.name,d.code,d.area].join(' ').toLowerCase().includes(search.value.trim().toLowerCase())))
const health=computed(()=>{
  const d=life.value
  if(!d)return ''
  if(d.asset.lifecycle!=='已启用')return d.asset.lifecycle
  if(d.indicators.alarms)return '存在告警'
  if(d.indicators.openOrders)return '有未结工单'
  if(d.asset.next_due && d.asset.next_due<=d.asOf)return '保养到期'
  return d.asset.status
})
const money=(n:number)=>n.toLocaleString('zh-CN',{style:'currency',currency:'CNY'})
const title=(d:Device)=>d.code+' · '+d.name+' · '+d.area
async function load(){
  life.value=undefined
  const data=await s.call<Life>(path)
  life.value=data
  const p=data.profile
  if(p && data.price)Object.assign(form,{serial:p.serial_no,warranty:p.warranty_until,start:p.capitalized_on,
    cost:String(p.cost),residual:String(p.residual),months:p.useful_months})
  else Object.assign(form,{serial:'',start:data.asset.enabled_on,months:60,warranty:'',cost:'',residual:'0'})
  label.value=reason.value=to.value=''
}
async function perform(fn:()=>Promise<void>){
  if(busy.value)return
  busy.value=true
  err.value=''
  try {await fn()}
  catch(e){err.value=feedback(e)}
  finally {busy.value=false}
}
onMounted(()=>{if(props.code)perform(load)})
async function save(route:string,body:unknown){
  await perform(async()=>{
    await s.call(path+route,body)
    ElMessage.success('资产档案已更新')
    if(route==='/move')await s.refresh()
    await load()
  })
}
function upload(){
  const image=file.value?.files?.[0]
  if(!image)return
  if(image.size>2097152){err.value='单张图片不能超过 2 MiB';return}
  const body=new FormData()
  body.append('file',image)
  body.append('label',label.value)
  save('/images',body)
}
function download(row:FileRow){
  perform(async()=>{
    const blob=await s.call<Blob>(path+'/images/'+row.id,undefined,undefined,true)
    const a=document.createElement('a')
    a.href=URL.createObjectURL(blob)
    a.download='asset-'+row.id+(row.media_type==='image/png'?'.png':'.jpg')
    a.click()
    setTimeout(()=>URL.revokeObjectURL(a.href),30000)
  })
}
function printLabels(){
  perform(async()=>{
    const codes=new Set(selected.value)
    if(codes.size<1 || codes.size>100)return
    const ws=await s.call<{devices:Device[]}>('/workspace')
    const allowed=ws.devices.filter(d=>codes.has(d.code))
    if(allowed.length!==codes.size){err.value='设备范围已变更，请刷新后重新选择';return}
    const qr=await import('qrcode')
    labels.value=await Promise.all(allowed.map(async d=>({...d,qr:await qr.toDataURL(d.code,{width:250,margin:4})})))
    try {
      await nextTick()
      await Promise.all([...document.querySelectorAll<HTMLImageElement>('.life-print img')].map(img=>img.decode()))
      window.print()
    }finally{labels.value=[]}
  })
}
</script>

<template>
<section class="card pad space life">
  <details v-if="!code">
    <summary><Printer/> 批量制签 <small>按设备选择，单次最多 100 张</small></summary>
    <div class="row">
      <input class="grow" aria-label="筛选制签设备" placeholder="编码、名称或区域" v-model="search">
      <button :disabled="busy||options.length>100" @click="selected=options.map(d=>d.code)">全选筛选结果</button>
      <button :disabled="busy" @click="selected=[]">清空</button>
      <button class="primary" :disabled="busy||!selected.length||selected.length>100" @click="printLabels">打印 {{selected.length}} 张</button>
    </div>
    <div class="life-choices">
      <label v-for="d in options" :key="d.code"><input type="checkbox" :value="d.code" v-model="selected" :disabled="busy||selected.length>=100&&!selected.includes(d.code)"> {{title(d)}}</label>
      <small v-if="!options.length">未找到匹配的设备</small>
    </div>
    <Teleport to="body">
      <div v-if="labels.length" class="life-print">
        <section v-for="d in labels" :key="d.code">
          <img :src="d.qr" :alt="d.code">
          <div><strong>{{d.code}}</strong><div>{{d.name}}</div><span>{{d.model}} · {{d.area}}</span></div>
        </section>
      </div>
    </Teleport>
  </details>
  <template v-else>
    <div class="row between">
      <h2>资产档案</h2>
      <button class="link" :disabled="busy" @click="perform(load)"><RefreshCw/>刷新档案</button>
    </div>
    <template v-if="life">
      <div class="life-grid">
        <div><small>设备情况</small><strong>{{health}}</strong><small>未结工单 {{life.indicators.openOrders}} · 告警 {{life.indicators.alarms}} · 待巡检 {{life.indicators.tasks}}</small></div>
        <div><small>序列号</small><strong>{{life.profile?.serial_no||'暂未建档'}}</strong><small>下次保养 {{life.asset.next_due||'未排期'}}</small></div>
        <div><small>保修截止</small><strong>{{life.profile?.warranty_until||'未登记'}}</strong><small v-if="life.profile">{{life.profile.warranty_until>=life.asOf?'保修期内':'已过保'}}</small></div>
        <div v-if="life.value"><small>预计净值 · {{life.asOf}}</small><strong>{{money(life.value.remaining)}}</strong><small>{{life.value.elapsed}} 个月已折旧 {{money(life.value.accumulated)}}</small></div>
      </div>
      <details v-if="life.price">
        <summary>保修与折旧</summary>
        <p>按直线法从入账次月计提，累计折旧精确至分，预计净值不低于残值。仅供运维估算。</p>
        <form v-if="life.asset.lifecycle!=='已报废'" @submit.prevent="save('/profile',{...form,revision:life?.profile?.id??0})">
          <div class="life-grid">
            <label>设备序列号<input v-model.trim="form.serial" maxlength="80" required></label>
            <label>入账日期<input v-model="form.start" type="date" :max="life.asOf" required></label>
            <label>保修截止日<input v-model="form.warranty" type="date" :min="form.start" required></label>
            <label>原值（元）<input v-model="form.cost" type="number" min=".01" step=".01" required></label>
            <label>预计残值（元）<input v-model="form.residual" type="number" min="0" step=".01" :max="form.cost" required></label>
            <label>折旧月数<input v-model.number="form.months" type="number" min="1" max="600" required></label>
          </div>
          <button class="primary" :disabled="busy">保存档案</button>
        </form>
        <p v-for="v in life.versions" :key="v.id">{{stamp(v.saved_at)}} · {{s.name(v.actor)}} · 原值 {{money(v.cost)}} · 残值 {{money(v.residual)}} · {{v.useful_months}} 个月</p>
      </details>
      <details v-if="life.moves">
        <summary><MapPin/> 区域变更记录</summary>
        <form class="row" v-if="life.canMove&&life.asset.lifecycle!=='已报废'" @submit.prevent="save('/move',{to,reason,from:life?.asset.area,revision:life?.moves?.[0]?.id??0})">
          <label>从 {{life.asset.area}} 调至<select v-model="to" required><option value="">选择区域</option><option v-for="a in ['A区','B区','设备间'].filter(a=>a!==life?.asset.area)" :key="a">{{a}}</option></select></label>
          <label class="grow">调区原因<input v-model.trim="reason" maxlength="240" required placeholder="请填写搬迁或移交原因"></label>
          <button :disabled="busy">确认调区</button>
        </form>
        <small v-if="!life.moves.length">暂无调区记录</small>
        <p v-for="m in life.moves" :key="m.id">{{stamp(m.moved_at)}} · {{s.name(m.actor)}} · {{m.from_area}} → {{m.to_area}} · {{m.reason}}</p>
      </details>
      <details v-if="life.images">
        <summary>档案附件（{{life.images.length}}）</summary>
        <small>上传已脱敏的铭牌或保修凭证，限 JPG、PNG，单张 2 MiB 以内。系统重新编码后保存。</small>
        <form class="row" v-if="life.asset.lifecycle!=='已报废'" @submit.prevent="upload">
          <label class="grow">图片说明<input v-model.trim="label" maxlength="100" required></label>
          <label class="grow">选择图片<input type="file" ref="file" accept="image/jpeg,image/png" required></label>
          <button :disabled="busy">存入档案</button>
        </form>
        <div class="row between" v-for="f in life.images" :key="f.id">
          <div>{{f.label}}<small>{{stamp(f.stored_at)}} · {{s.name(f.actor)}} · {{Math.ceil(f.bytes/1024)}} KiB</small></div>
          <button :disabled="busy" @click="download(f)"><Download/>下载</button>
        </div>
      </details>
    </template>
    <p v-else-if="busy">正在读取档案…</p>
  </template>
  <p v-if="err" role="alert">{{err}}</p>
</section>
</template>

<style scoped>
.life summary{cursor:pointer;font-weight:600;padding:8px 0;color:var(--brand)}
.life summary svg{vertical-align:middle}
.life summary small{display:inline-block;margin-left:10px}
.life-grid,.life-choices{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(195px,100%),1fr));gap:14px;margin:14px 0}
.life-grid strong{display:block;margin:4px 0;font-size:16px}
.life details+details{border-top:1px solid var(--rule)}
.life .row{margin:8px 0}
.life form.row{align-items:flex-end}
.life .grow{min-width:min(180px,100%)}
.life label{display:block}
.life .life-choices{max-height:236px;overflow:auto;gap:8px}
.life input[type=checkbox]{width:17px;min-height:17px;vertical-align:middle}
.life [role=alert]{color:#b53326}
.life-print{display:none}
@media print{
  :global(body:has(.life-print)>:not(.life-print)){display:none!important}
  .life-print{display:grid;grid-template-columns:repeat(2,1fr);gap:2mm;color:black;background:white;font-size:10pt}
  .life-print section{display:flex;align-items:center;border:1px dashed #999;break-inside:avoid;min-height:36mm;padding:2mm}
  .life-print img{width:30mm;height:30mm}
  .life-print strong{font-size:13pt}
}
</style>
