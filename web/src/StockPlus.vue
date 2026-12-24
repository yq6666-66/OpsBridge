<script setup lang="ts">
import {computed,reactive,ref,watch} from 'vue'
import SupplyDesk from './SupplyDesk.vue'
import {ElMessage} from 'element-plus'
import {ApiError,feedback,stamp,useOps} from './store'

type Supplier={id:number,name:string,partCode:string,quote:number,leadDays:number,enabled:boolean}
type Balance={warehouse:string,partCode:string,qty:number,amount?:number,average?:number,usedQty:number,safety:number,
 priorQty:number,leadDays?:number,suggested?:number,bins:{bin:string,qty:number,threshold:number}[]}
type Take={id:number,warehouse:string,partCode:string,bin:string,expected:number,actual?:number,actor:string,
 status:string,reviewer?:string,note?:string,voucher?:string}
type Data={warehouses:string[],price:boolean,balances?:Balance[],suppliers?:Supplier[],takes?:Take[],
 movements?:{id:number,warehouse:string,voucher:string,partCode:string,bin:string,delta:number,kind:string,createdAt:string,amount?:number,supplier?:string,unitPrice?:number}[],
 issues?:{warehouse:string,id:number,voucher:string,partCode:string,bin:string,qty:number,no:string,status:string,available:number,issueAmount?:number}[],
 returns?:{warehouse:string,id:number,qty:number,voucher?:string,applicant:string,receiver?:string,partCode:string,bin:string,issueNo:string,no:string,amount?:number,unitCost?:number}[],
 orders?:{id:number,no:string,deviceCode:string,orderType:string,status:string,laborId?:number,hours?:number,reviewer?:string,
 rate?:number,material?:number,labor?:number,total?:number,confirmed?:boolean}[],totals?:Record<string,number>}
const ops=useOps(),data=ref<Data>(),error=ref(''),saving=ref(false),loading=ref(false),days=ref(30),tab=ref('')
const store=computed(()=>ops.role==='STORE'),tech=computed(()=>ops.role==='TECH')
const tabs=computed(()=>[
 ...(!tech.value?['库存分析','跨园调拨',...(data.value?.price?['请购收货']:[]),'调拨盘点','收发流水']:[]),
 ...(data.value?.suppliers?['供应与入库']:[]),
 ...(data.value?.issues?['退料管理']:[]),
 ...(data.value?.orders?['工时与成本']:[])
])
const bins=['A01','A02','B01'],wh=ref(''),part=ref(''),bin=ref('A01'),dest=ref('B01'),qty=ref(1)
const target=computed(()=>wh.value==='WH01'?'WH02':'WH01')
const supplier=reactive({name:'',quote:0,leadDays:1}),vendor=ref<number>(),price=ref(0)
const v=reactive<Record<string,number>>({}),note=reactive<Record<number,string>>({})
const fmt=(a?:number)=>a==null?'—':'¥'+Number(a).toFixed(2)
const label=(code:string)=>[code,ops.part(code)?.name].filter(Boolean).join(' · ')
const stock=computed(()=>data.value?.balances?.filter(b=>b.warehouse===wh.value)??[])
const vendors=computed(()=>data.value?.suppliers?.filter(b=>b.partCode===part.value)??[])
const needsPrice=(t:Take)=>Number(t.actual)>t.expected&&!stock.value.find(b=>b.partCode===t.partCode)?.qty
const source=computed(()=>({warehouse:wh.value,partCode:part.value,bin:bin.value}))
let revision=0
async function load(){
 const rev=++revision
 loading.value=true
 error.value=''
 try{
  const res=await ops.call<Data>('/materials?days='+days.value)
  if(rev!==revision)return
  data.value=res
  if(!res.warehouses.includes(wh.value))wh.value=res.warehouses[0]
  if(!ops.part(part.value))part.value=ops.db.parts[0]?.code||''
  if(!tabs.value.includes(tab.value))tab.value=tabs.value[0]
 }catch(e){if(rev===revision){error.value=feedback(e);data.value=undefined}}
 finally{if(rev===revision)loading.value=false}
}
let retry:{payload:string,key:string}|undefined
async function post(path:string,body:object={}){
 if(saving.value||loading.value)return
 saving.value=true
 const payload=path+JSON.stringify(body)
 const key=retry?.payload===payload?retry.key:crypto.randomUUID()
 try{
  await ops.commit(path,body,key)
  retry=undefined
  await load()
 }catch(e){
  retry=e instanceof ApiError&&e.status===0?{payload,key}:undefined
  ElMessage.error(feedback(e))
  if(e instanceof ApiError&&e.status===403)await load()
 }finally{saving.value=false}
}
function choose(s:Supplier){
 Object.assign(supplier,{name:s.name,quote:s.quote,leadDays:s.leadDays})
 if(s.enabled){vendor.value=s.id;price.value=s.quote}
}
watch(part,()=>{vendor.value=undefined;price.value=0;Object.assign(supplier,{name:'',quote:0,leadDays:1})})
watch(()=>[ops.user?.username,ops.role,ops.db.priceAccess].join('/'),()=>{
 data.value=undefined;part.value='';tab.value='';retry=undefined
 for(const k of Object.keys(v))delete v[k]
 for(const k of Object.keys(note))delete note[Number(k)]
 if(ops.user)load()
 else revision++
},{immediate:true})
</script>

<template>
<section class="materials">
 <div class="stock-heading"><h2>仓储与成本</h2>
  <select v-if="data&&!tech" v-model="wh" aria-label="当前仓库">
   <option v-for="w in data.warehouses" :key="w" :value="w">{{w}} · {{w==='WH01'?'主仓':w==='WH03'?'东园仓':'副仓'}}</option>
  </select>
  <button :disabled="saving||loading" @click="load">{{loading?'更新中…':'刷新'}}</button>
 </div>
 <p v-if="error" role="alert">{{error}}</p>
 <template v-if="data">
  <nav><button v-for="t in tabs" :key="t" :aria-pressed="t===tab" @click="tab=t">{{t}}</button></nav>
  <fieldset :disabled="saving||loading">
   <SupplyDesk v-if="tab==='跨园调拨'||tab==='请购收货'" :key="wh+tab+revision" :warehouse="wh" :buy="tab==='请购收货'" @changed="load"/>
   <template v-if="tab==='库存分析'">
    <div class="line"><strong>补货建议</strong>
     <select v-model.number="days" aria-label="统计天数" @change="load"><option v-for="n in [7,30,90,180,365]" :key="n" :value="n">近 {{n}} 天</option></select>
     <small>按日均净领用、最短交货期和安全库存估算。缺少启用中的供应商时不估算。</small>
    </div>
    <div class="cards">
     <article v-for="b in stock" :key="b.partCode">
      <div class="line"><strong>{{label(b.partCode)}}</strong><b>现存 {{b.qty}} {{ops.part(b.partCode)?.unit}}</b></div>
      <p v-if="data.price">库存金额 {{fmt(b.amount)}} · 移动均价 {{b.average==null?'—':Number(b.average).toFixed(6)}}</p>
      <div class="line"><span v-for="x in b.bins" :key="x.bin" :class="{warn:x.qty<=x.threshold}">{{x.bin}} 余 {{x.qty}} · 阈值 {{x.threshold}}{{x.qty<=x.threshold?' 低库存':''}}</span></div>
      <p>净领用 {{b.usedQty}} · 上期 {{b.priorQty}} · 环比增减 {{b.usedQty-b.priorQty}}</p>
      <p>安全库存 {{b.safety}} · 交货期 {{b.leadDays??'—'}} 天</p>
      <b>{{b.suggested==null?'待配置供应商':'建议补货 '+b.suggested}}</b>
      <details v-if="store"><summary>调整库存下限</summary>
       <form v-for="x in b.bins" :key="x.bin" @submit.prevent="post('/stock-thresholds',{warehouse:wh,partCode:b.partCode,bin:x.bin,threshold:v[wh+b.partCode+x.bin]})">
        <label>{{x.bin}} 新下限<input type="number" min="0" required v-model.number="v[wh+b.partCode+x.bin]"></label><button>保存</button>
       </form>
      </details>
     </article>
    </div>
    <p v-if="!stock.length">本仓尚无库存记录。</p>
   </template>
   <article v-if="store&&['调拨盘点','供应与入库'].includes(tab)">
    <div class="line"><label>备件<select v-model="part"><option v-for="p in ops.db.parts" :key="p.code" :value="p.code">{{label(p.code)}}</option></select></label>
     <label>{{wh}} 库位<select v-model="bin"><option v-for="b in bins" :key="b">{{b}}</option></select></label>
     <strong>现有 {{stock.find(b=>b.partCode===part)?.bins.find(x=>x.bin===bin)?.qty??0}}</strong>
    </div>
    <template v-if="tab==='调拨盘点'">
     <p>发起盘点后，所选备件在该库位暂停收发，直至复核或撤销。</p>
     <button @click="post('/stocktakes',source)">冻结并发起盘点</button>
     <form v-if="data.warehouses.includes(target)" @submit.prevent="post('/transfers',{fromWarehouse:wh,toWarehouse:target,fromBin:bin,toBin:dest,partCode:part,qty})">
      <label>调入 {{target}}<select v-model="dest"><option v-for="b in bins" :key="b">{{b}}</option></select></label>
      <label>调拨数量<input type="number" required min="1" v-model.number="qty"></label>
      <button class="primary">确认调拨</button>
     </form>
    </template>
    <template v-else>
     <form @submit.prevent="post('/suppliers',{...supplier,partCode:part,enabled:true})">
      <label>供应商<input required maxlength="100" v-model.trim="supplier.name"></label>
      <label>报价（元）<input type="number" step=".01" required min="0" v-model.number="supplier.quote"></label>
      <label>交货天数<input type="number" min="1" max="3650" required v-model.number="supplier.leadDays"></label>
      <button>保存并启用</button>
     </form>
     <form @submit.prevent="post('/receipts',{...source,qty,price,supplierId:vendor})">
      <label>入库来源<select required v-model="vendor" @change="price=vendors.find(r=>r.id===vendor)?.quote??0">
       <option :value="undefined">请选择供应商</option><option v-for="r in vendors.filter(r=>r.enabled)" :key="r.id" :value="r.id">{{r.name}}</option>
      </select></label>
      <label>实收数量<input type="number" min="1" required v-model.number="qty"></label>
      <label>实际单价（元）<input type="number" min="0" step=".01" required v-model.number="price"></label>
      <button class="primary">确认入库</button>
     </form>
    </template>
   </article>
   <template v-if="tab==='供应与入库'">
    <p>{{store?'所选备件':'全部备件'}}的供应商资料。交货期按自然日计算。</p>
    <article v-for="r in (store?vendors:data.suppliers)" :key="r.id" class="line">
     <strong>{{r.name}}</strong>{{label(r.partCode)}} · {{fmt(r.quote)}} · {{r.leadDays}} 天 · {{r.enabled?'启用':'停用'}}
     <button v-if="store" @click="choose(r)">载入资料</button>
     <button v-if="store" @click="post('/suppliers',{...r,enabled:!r.enabled})">{{r.enabled?'停用':'启用'}}</button>
    </article>
   </template>
   <template v-if="tab==='调拨盘点'">
    <h3>盘点记录</h3>
    <p v-if="!data.takes?.some(t=>t.warehouse===wh)">本仓暂无盘点记录。</p>
    <article v-for="t in data.takes?.filter(t=>t.warehouse===wh)" :key="t.id">
     <div class="line"><strong>#{{t.id}} · {{label(t.partCode)}} / {{t.bin}}</strong><b>{{t.status}}</b>
      {{ops.name(t.actor)}} · 账面 {{t.expected}} · 实盘 {{t.actual??'—'}}</div>
     <form v-if="store&&t.actor===ops.user?.username&&t.status==='待录入'" @submit.prevent="post('/stocktakes/'+t.id+'/count',{actual:v['c'+t.id]})">
      <label>实盘数量<input required min="0" type="number" v-model.number="v['c'+t.id]"></label><button>送审</button>
     </form>
     <div class="line" v-if="t.status.startsWith('待')&&(!store||t.actor===ops.user?.username)">
      <input v-model.trim="note[t.id]" placeholder="复核意见或撤销原因" aria-label="办理意见" maxlength="500">
      <template v-if="!store&&t.status==='待复核'">
       <label v-if="needsPrice(t)&&data.price">盘盈单价<input type="number" min="0" step=".01" v-model.number="v['p'+t.id]"></label>
       <small v-if="needsPrice(t)&&!data.price">请由有价格权限的主管核价</small>
       <button v-else class="primary" :disabled="!note[t.id]" @click="post('/stocktakes/'+t.id+'/review',{note:note[t.id],price:v['p'+t.id]})">复核过账</button>
      </template>
      <button :disabled="!note[t.id]" @click="post('/stocktakes/'+t.id+'/cancel',{note:note[t.id]})">撤销盘点</button>
     </div>
     <p v-if="t.note">{{ops.name(t.reviewer)}} · {{t.note}} {{t.voucher}}</p>
    </article>
   </template>
   <template v-if="tab==='退料管理'">
    <p>主仓出库按原行退回，申请后可退数量同步扣减，核收后更新库存与材料费。</p>
    <article v-for="r in data.returns" :key="r.id">
     <div class="line"><strong>TH-{{r.id}} · {{r.no}}</strong>{{label(r.partCode)}} / {{r.bin}} × {{r.qty}} · {{ops.name(r.applicant)}}
      <b>{{r.voucher?'已核收':'待核收'}}</b><span v-if="data.price">原单位成本 {{r.unitCost}} · 核收金额 {{fmt(r.amount)}}</span>
      <button class="primary" v-if="store&&!r.voucher" @click="post('/material-returns/'+r.id+'/receive')">核收回库</button></div>
     <small>{{r.warehouse}} · 原单 {{r.issueNo}} {{r.voucher?' · '+r.voucher:''}}</small>
    </article>
    <h3>出库明细</h3><p v-if="!data.issues?.length">暂无出库记录。</p>
    <article v-for="i in data.issues" :key="i.id">
     <div class="line"><strong>{{i.no}} · {{label(i.partCode)}}</strong>{{i.warehouse}} / {{i.bin}} 实发 {{i.qty}} · 剩余 {{i.available}} <span v-if="data.price">{{fmt(i.issueAmount)}}</span></div>
     <small>{{i.voucher}}</small>
     <form v-if="tech&&i.available>0&&i.status==='维修中'" @submit.prevent="post('/material-returns',{issueLineId:i.id,qty:v['r'+i.id]})">
      <label>退回数量<input type="number" min="1" :max="i.available" required v-model.number="v['r'+i.id]"></label><button>申请退料</button>
     </form>
    </article>
   </template>
   <template v-if="tab==='工时与成本'">
    <p>每单登记一次总工时。主管核定费率且工单验收后，计入设备成本。</p>
    <div class="line" v-if="data.price"><span v-for="(a,k) in data.totals" :key="k">{{k}} {{fmt(a)}}</span></div>
    <p v-if="!data.orders?.length">暂无可登记工时的工单。</p>
    <article v-for="o in data.orders" :key="o.id">
     <div class="line"><strong>{{o.no}} · {{o.deviceCode}}</strong>{{o.orderType==='MAINT'?'保养':'维修'}} · {{o.status}} · {{o.hours??'—'}} 小时
      <b>{{o.reviewer?'已核定':o.laborId?'待核定':'待登记'}}</b></div>
     <p v-if="data.price">材料 {{fmt(o.material)}} · 人工 {{fmt(o.labor)}} · 合计 {{fmt(o.total)}} {{o.confirmed?'（已汇总）':'（暂估）'}}</p>
     <form v-if="tech&&!o.laborId" @submit.prevent="post('/labor-entries',{orderId:o.id,hours:v['h'+o.id]})">
      <label>总工时<input type="number" min=".01" step=".01" required v-model.number="v['h'+o.id]"></label><button>登记工时</button>
     </form>
     <form v-if="!tech&&data.price&&o.laborId&&!o.reviewer" @submit.prevent="post('/labor-entries/'+o.laborId+'/review',{rate:v['f'+o.id]})">
      <label>时薪（元）<input required type="number" min="0" step=".01" v-model.number="v['f'+o.id]"></label><button>核定工时与费率</button>
     </form>
    </article>
   </template>
   <template v-if="tab==='收发流水'">
    <p>本仓最近 200 行。调出和调入可凭同一单号核对。</p>
    <article v-for="m in data.movements?.filter(m=>m.warehouse===wh)" :key="m.id">
     <div class="line"><strong>{{m.kind}} · {{label(m.partCode)}} / {{m.bin}}</strong><b>{{m.delta>0?'+':''}}{{m.delta}}</b>
      <span v-if="data.price">单价 {{m.unitPrice}} · 金额 {{fmt(m.amount)}}</span>{{m.supplier}} · {{stamp(m.createdAt)}}</div>
     <small>{{m.voucher}}</small>
    </article>
   </template>
  </fieldset>
 </template>
</section>
</template>

<style scoped>
.materials{color:#14263d;font-size:14px;overflow-wrap:anywhere;min-width:0}
.stock-heading,nav,form,.line,label{display:flex;gap:10px;flex-wrap:wrap;align-items:center}
.stock-heading h2{margin:0 auto 0 0;font-size:21px}
nav{margin:18px 0}
fieldset{border:none;padding:0;margin:0;min-width:0}
article{border:1px solid #dce4ef;background:white;border-radius:12px;padding:16px;margin:10px 0;min-width:0}
.cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,330px),1fr));gap:12px}
p,small{color:#526781;line-height:1.65}
small{display:block}
input,select,button{font:inherit;max-width:100%;min-width:0;border:1px solid #ccd8e7;background:white;border-radius:7px;color:inherit;padding:8px 11px}
input[type=number]{width:105px}
button{cursor:pointer}
button[aria-pressed=true],button.primary{background:#165bcc;color:white;border-color:#165bcc}
button:disabled{opacity:.52;cursor:default}
button:enabled:hover{border-color:#165bcc}
form,article .line+.line{margin-top:14px}
summary{margin-top:14px;cursor:pointer}
span,b{background:#edf4ff;color:#1853a7;padding:5px 9px;border-radius:6px}
.warn,[role=alert]{color:#a73b12;background:#fff1e6}
</style>
