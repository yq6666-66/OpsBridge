<script setup lang="ts">
import {onMounted,ref} from 'vue'
import {ElMessage,ElMessageBox} from 'element-plus'
import {feedback,stamp,useOps} from './store'

const roles={CHIEF:'仅主管',TECH:'主管和维修员',PATROL:'主管和巡检员',LEAD:'主管和运维负责人',ALL:'所有助手岗位'}
type Manual={id:number,code:string,title:string,latest:number,area:string,audience:keyof typeof roles,section:string,keywords:string,enabled:boolean,changedAt:string}
type Directory={site:string,area:string,items:Manual[]}
const api=useOps(),busy=ref(false),error=ref(''),directory=ref<Directory>(),editing=ref(false)
const empty=()=>({id:undefined as number|undefined,version:undefined as number|undefined,code:'',title:'',area:directory.value?.area||'*',
 audience:'CHIEF' as keyof typeof roles,section:'',keywords:'',content:'',authorized:false})
const draft=ref(empty())
async function run(fn:()=>Promise<void>){
 if(busy.value)return
 busy.value=true;error.value=''
 try{await fn()}catch(e){error.value=feedback(e)}
 finally{busy.value=false}
}
async function load(){directory.value=await api.call<Directory>('/manuals')}
function edit(m?:Manual){
 draft.value=empty()
 if(m)Object.assign(draft.value,{id:m.id,version:m.latest,code:m.code,title:m.title,area:m.area,audience:m.audience,section:m.section,keywords:m.keywords})
 editing.value=true;error.value=''
}
async function readFile(event:Event){
 const input=event.target as HTMLInputElement,file=input.files?.[0]
 if(!file)return
 input.value=''
 await run(async()=>{
  draft.value.content='';draft.value.authorized=false
  if(!/\.(txt|md)$/i.test(file.name)||file.size>96000){error.value='请选择不超过 96 KB 的纯文本或 Markdown 文件';return}
  try{
   const text=new TextDecoder('utf-8',{fatal:true}).decode(await file.arrayBuffer())
   if(text.length>24000||!text.trim()){error.value='正文须有内容，最多 24000 字符';return}
   draft.value.content=text
  }catch{error.value='请另存为 UTF-8 文本后重试'}
 })
}
function publish(){
 run(async()=>{
  const v=await api.call<{version:number}>('/manuals',draft.value)
  ElMessage.success('已发布 '+draft.value.code+' · v'+v.version)
  editing.value=false;draft.value=empty();await load()
 })
}
function withdraw(item:Manual){
 run(async()=>{
  if(!await ElMessageBox.confirm('停用后将无法检索或打开原引用。再次发布须提交新版本。','停用 '+item.code,{confirmButtonText:'确认停用',cancelButtonText:'取消'}).catch(()=>false))return
  await api.call('/manuals/'+item.id+'/withdraw',{version:item.latest})
  await load()
 })
}
onMounted(()=>run(load))
</script>

<template>
 <p v-if="error" class="error" role="alert">{{error}}</p>
 <template v-if="directory">
  <p>{{directory.site}} · {{directory.area==='*'?'全部区域':directory.area}}。每个编号管理一个章节，仅检索已启用的最新版本。内置示例手册单独保留。</p>
  <form v-if="editing" @submit.prevent="publish" class="manual">
   <h3>{{draft.version?draft.code+' · 发布 v'+(draft.version+1):'新增手册章节'}}</h3>
   <div class="fields">
    <label>手册编号<input v-model.trim="draft.code" placeholder="如 PUMP-A" maxlength="40" :disabled="!!draft.id||busy" required></label>
    <label>手册标题<input v-model.trim="draft.title" maxlength="120" :disabled="busy" required></label>
    <label>章节<input v-model.trim="draft.section" placeholder="如 第 3 节" maxlength="80" :disabled="busy" required></label>
    <label>可见区域<select v-model="draft.area" :disabled="!!draft.id||directory.area!=='*'||busy"><option value="*">园区通用</option><option>A区</option><option>B区</option><option>设备间</option></select></label>
    <label>可见岗位<select v-model="draft.audience" :disabled="busy"><option v-for="(name,key) in roles" :key="key" :value="key">{{name}}</option></select></label>
   </div>
   <label>检索词<input v-model.trim="draft.keywords" maxlength="300" :disabled="busy" placeholder="用空格分隔，如 机械密封 泵轴" required></label>
   <label>从文件读取正文<input type="file" accept=".txt,.md" :disabled="busy" @change="readFile"></label>
   <small>仅提取 UTF-8 纯文本或 Markdown 正文，最多 24000 字符。替换版本须重新提供完整章节。</small>
   <label>章节正文<textarea v-model="draft.content" rows="7" maxlength="24000" :disabled="busy" required @input="draft.authorized=false"/></label>
   <label class="confirm"><input v-model="draft.authorized" type="checkbox" :disabled="busy" required>已核对授权范围，正文已脱敏且可供上述岗位查阅</label>
   <div class="row"><button class="primary" :disabled="!draft.authorized||busy">发布章节</button>
    <button type="button" @click="editing=false;draft=empty();error=''" :disabled="busy">取消</button></div>
  </form>
  <template v-else>
   <div class="row"><button class="primary" :disabled="busy" @click="edit()">新增章节</button><button class="link" :disabled="busy" @click="run(load)">刷新目录</button></div>
   <p v-if="directory.items.length===0">当前范围内尚未发布手册章节。</p>
   <div v-for="item in directory.items" :key="item.id" class="chapter row between">
    <div class="grow"><strong>{{item.title}} · {{item.section}}</strong>
     <small>{{item.code}} · v{{item.latest}} · {{item.area==='*'?'园区通用':item.area}} · {{roles[item.audience]}}</small>
     <small>{{item.enabled?'已发布':'已停用'}} · {{stamp(item.changedAt)}}</small>
    </div>
    <div class="row"><button :disabled="busy" @click="edit(item)">发布新版</button>
     <button class="link" v-if="item.enabled" :disabled="busy" @click="withdraw(item)">停用</button>
    </div>
   </div>
  </template>
 </template>
</template>

<style scoped>
.chapter{margin-top:16px;border-top:1px solid var(--rule);padding-top:16px}
.chapter .grow{min-width:min(240px,100%)}
.fields{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(210px,100%),1fr));gap:14px}
.manual,.manual label{display:grid;gap:6px;min-width:0}
.manual{gap:16px}
.manual h3{margin:0}
.manual label.confirm{display:flex;gap:8px;align-items:center}
.confirm input{width:18px;height:18px}
</style>
