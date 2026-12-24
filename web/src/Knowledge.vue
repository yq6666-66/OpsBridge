<script setup lang="ts">
import {ref,watch,computed,onMounted,onUnmounted} from 'vue'
import {useOps,feedback} from './store'
import ManualPanel from './ManualPanel.vue'
const ops=useOps(),task=ref('查手册'),query=ref('循环泵渗漏'),busy=ref(false),error=ref('')
const examples:Record<string,string>={'查手册':'循环泵渗漏','相似案例':'P-01','排查建议':'水温波动','报修草稿':'过滤器压差持续偏高','维修总结':ops.db.orders.find(o=>o.status==='已验收')?.no||'','指标查询':'本月设备故障率','月报草稿':'上月运维月报'}
const tasks=computed(()=>Object.keys(examples).filter(t=>!['指标查询','月报草稿'].includes(t)||['CHIEF','LEAD'].includes(ops.role)))
type Source={id:string,title:string,excerpt:string,manualId?:number,version?:number}
type Reply={engine:string,answer:string,sources:Source[]}
const point=ref('')
const result=ref<Reply>()
const excerpts=ref<Record<string,string>>({}),checking=ref(''),editing=ref(false)
function clear(){result.value=undefined;checking.value='';excerpts.value={}}
function clearHidden(){if(document.hidden)clear()}
onMounted(()=>document.addEventListener('visibilitychange',clearHidden))
onUnmounted(()=>document.removeEventListener('visibilitychange',clearHidden))
watch(editing,clear)
watch(task,t=>{query.value=examples[t]||'';result.value=undefined;error.value=''})
async function toggle(e:Event,item:Source){
 const node=e.currentTarget as HTMLDetailsElement
 if(!node.open){delete excerpts.value[item.id];return}
 const original=result.value
 checking.value=item.id
 try{
  let value=item.excerpt
  if(item.manualId){
   const doc=await ops.call<{content:string}>('/manuals/'+item.manualId+'/'+item.version)
   value=doc.content
  }else await ops.call('/assistant/verify',{task:task.value,id:item.id})
  if(result.value===original&&node.open)excerpts.value[item.id]=value
 }catch(err){
  if(result.value===original){clear();error.value='引用已失效或无法读取，请重新查询。'+feedback(err)}
 }finally{if(checking.value===item.id)checking.value=''}
}
async function ask(){
 if(busy.value||!query.value.trim())return
 busy.value=true;clear();error.value=''
 try{
  const answer=await ops.call<Reply>('/assistant',{query:query.value,task:task.value,point:point.value})
  if(!document.hidden)result.value=answer
 }
 catch(e){error.value=feedback(e)}finally{busy.value=false}
}
</script>
<template>
<div class="kb">
  <section>
   <div class="row between"><h2>运维助手</h2><button v-if="ops.role==='CHIEF'" :disabled="busy" @click="editing=!editing">{{editing?'返回查询':'管理手册'}}</button></div>
   <ManualPanel v-if="editing"/>
   <template v-else>
   <p>查询授权章节、示例手册和维修案例。维修总结可输入在修工单号，统计支持按月份、区域查询。模型离线时仍可查原文与统计数据。草稿需人工核实，系统不会自动提交。</p>
   <form @submit.prevent="ask">
    <select v-model="task" aria-label="任务类型" :disabled="busy"><option v-for="t in tasks" :key="t">{{t}}</option></select>
    <input v-model="query" aria-label="查询内容" :disabled="busy" maxlength="300" :placeholder="task==='维修总结'?'输入已验收工单编号':'输入设备、故障现象或指标'">
    <input v-if="task==='报修草稿'" v-model.trim="point" aria-label="关联测点" maxlength="40" placeholder="可选，引用该测点最近已确认告警">
    <button class="primary" :disabled="!query.trim()||busy">{{busy?'正在核对…':'查询'}}</button>
   </form>
   <small>请勿输入个人信息、口令或企业机密。展开引用可重新核验权限，离开标签页会清除查询结果。</small>
   <p v-if="error" role="alert">{{error}}</p>
   </template>
  </section>
  <section v-if="result" aria-live="polite"><small>{{result.engine}}</small><h2>{{task}}</h2><p>{{result.answer}}</p>
   <details v-for="item in result.sources" :key="item.id" @toggle="toggle($event,item)"><summary>{{item.id}}　{{item.title}}</summary>
    <small v-if="checking===item.id">正在核对引用权限…</small>
    <template v-if="excerpts[item.id]">
     <p class="passage">{{excerpts[item.id]}}</p>
     <RouterLink v-if="ops.db.orders.some(o=>o.no===item.id)" :to="'/orders/'+ops.db.orders.find(o=>o.no===item.id)?.id">查看原工单</RouterLink>
     <RouterLink v-if="item.id==='运营大屏'" to="/screen">核对报表</RouterLink>
    </template>
   </details>
  </section>
</div>
</template>
<style scoped>
.kb{display:grid;gap:18px;max-width:960px;margin:auto;overflow-wrap:anywhere}
.kb section{padding:clamp(16px,3vw,34px);background:white;border:1px solid var(--rule);border-radius:14px}
.kb form{display:flex;gap:10px;flex-wrap:wrap;margin:20px 0 12px}
.kb input{flex:1 1 280px;min-width:0}
.kb select,.kb button{width:auto}
.kb p{line-height:1.9}.kb small{color:var(--muted)}details{border-top:1px solid var(--rule);padding:16px 0}
summary{cursor:pointer;color:var(--brand)}
.passage{white-space:pre-wrap}
</style>
