<script setup lang="ts">
import {ref,onMounted} from 'vue'
import {ElMessageBox} from 'element-plus'
import {Download, Upload} from '@lucide/vue'
import {useOps,feedback} from './store'
const types={DEVICE:'设备台账',PART:'备件档案',OPENING:'期初库存'}
const states={READY:'预检通过',INVALID:'预检未通过',SUPERSEDED:'已失效',COMMITTED:'已入账'}
type Batch={batchId:string,templateType:keyof typeof types,rowCount:number,errorCount:number,status:keyof typeof states,version:number,voucherNos:string[],
 errors:{sheetName:string,rowNo:number,columnName:string,rawValue:string,reason:string,suggestion:string}[]}
const s=useOps(),type=ref<keyof typeof types>('DEVICE'),file=ref<File>(),batch=ref<Batch>(),list=ref<Batch[]>([]),busy=ref(false),error=ref(''),field=ref<HTMLInputElement>()
function reset(){batch.value=undefined;error.value='';file.value=undefined;if(field.value)field.value.value=''}
function choose(){batch.value=undefined;error.value='';file.value=field.value?.files?.[0]}
async function load(){list.value=await s.call<Batch[]>('/imports')}
async function run(job:()=>Promise<void>){
 if(busy.value)return
 busy.value=true;error.value=''
 try{await job()}catch(e){error.value=feedback(e)}
 finally{busy.value=false}
}
function preview(){run(async()=>{
 if(!file.value)return
 const data=new FormData()
 data.set('file',file.value);data.set('templateType',type.value);data.set('templateVersion','1')
 batch.value=await s.call<Batch>('/imports/preview',data)
 await load()
})}
function show(b:Batch){run(async()=>{
 reset();type.value=b.templateType
 batch.value=await s.call<Batch>('/imports/'+b.batchId)
})}
function submit(b:Batch){run(async()=>{
 if(!(await ElMessageBox.confirm('确认提交 '+b.batchId+' 中的 '+b.rowCount+' 行'+types[b.templateType]+'数据？','确认导入',{confirmButtonText:'确认导入',cancelButtonText:'取消'}).catch(()=>false)))return
 batch.value=undefined
 batch.value=await s.commit<Batch>('/imports/'+b.batchId+'/commit',{version:b.version})
 await load()
})}
onMounted(()=>run(load))
</script>

<template>
 <div class="heading"><h1>导入导出</h1>
  <div class="row"><a class="button" :href="'/api/v1/imports/templates/'+type"><Download/>空白模板</a><a class="button" :href="'/api/v1/imports/templates/'+type+'?sample=true'">示例数据</a></div>
 </div>
 <div class="stack">
  <section class="card pad">
   <h2>Excel 批量导入</h2>
   <p>请先导入设备与备件，再导入期初库存。支持不超过 2 MiB 的 .xlsx 文件。</p>
   <div class="row filters">
    <select v-model="type" :disabled="busy" aria-label="模板类型" @change="reset"><option v-for="(label,key) in types" :key="key" :value="key">{{label}}</option></select>
    <input style="width:min(100%,330px)" type="file" accept=".xlsx" ref="field" aria-label="选择工作簿" @change="choose" :disabled="busy">
    <button :disabled="busy||!file" @click="preview" class="primary"><Upload/>预检文件</button>
   </div>
   <p v-if="error" role="alert" class="error">{{error}} <button class="link" @click="run(load)">刷新批次</button></p>
  </section>
  <section v-if="batch" class="card pad" aria-live="polite">
   <div class="row between"><h2>{{batch.batchId}} <span class="tag" :class="batch.status==='INVALID'?'bad':'blue'">{{states[batch.status]}}</span></h2>
    <button v-if="batch.status==='READY'" :disabled="busy" @click="submit(batch)" class="primary">确认导入</button>
    <a v-if="batch.status==='COMMITTED'" :href="'/api/v1/imports/'+batch.batchId+'/export'">导出对账</a>
    <a v-if="batch.errorCount" :href="'/api/v1/imports/'+batch.batchId+'/errors'">下载错误报告</a>
   </div>
   <p>{{types[batch.templateType]}} · 共 {{batch.rowCount}} 行，预检通过 {{batch.rowCount-batch.errorCount}} 行，错误 {{batch.errorCount}} 行，已入账 {{batch.status==='COMMITTED'?batch.rowCount:0}} 行</p>
   <div v-if="batch.errors.length" class="tableWrap"><table><thead><tr><th>工作表</th><th>行号</th><th>字段</th><th>原值</th><th>错误原因</th><th>修正建议</th></tr></thead>
    <tbody><tr v-for="(e,i) in batch.errors" :key="i"><td>{{e.sheetName}}</td><td>{{e.rowNo}}</td><td>{{e.columnName}}</td><td class="loss">{{e.rawValue}}</td><td>{{e.reason}}</td><td>{{e.suggestion}}</td></tr></tbody>
   </table></div>
   <p v-if="batch.voucherNos.length">凭证 {{batch.voucherNos.join('、')}}</p>
  </section>
  <section class="card pad">
   <div class="row between"><h2>最近批次</h2><button class="link" @click="run(load)" :disabled="busy">刷新记录</button></div>
   <button class="entry" v-for="b in list" :key="b.batchId" @click="show(b)" :disabled="busy">
    <span class="grow">{{b.batchId}}<small>{{types[b.templateType]}} · {{b.rowCount}} 行</small></span>
    <span class="tag" :class="b.status==='INVALID'?'bad':'blue'">{{states[b.status]}}</span>
   </button>
   <div v-if="!list.length" class="blank">暂无导入批次</div>
  </section>
 </div>
</template>
