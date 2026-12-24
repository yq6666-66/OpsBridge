<script setup lang="ts">
import {ref,onMounted} from 'vue'
import {feedback,useOps,stamp} from './store'
type Rule={revision:number,review_limit:number,note:string,created_at:string,actor:string}
const ops=useOps(),route='/enterprise/review-policies',rules=ref<Rule[]>([])
const amount=ref<number>(),note=ref(''),error=ref(''),busy=ref(false)
const emit=defineEmits<{saved:[]}>()
let rev=0
async function refresh(){
  const request=++rev
  try{
    const result=await ops.call<Rule[]>(route)
    if(request!==rev)return
    rules.value=result
    amount.value=result[0]?.review_limit
    note.value=''
    error.value=''
  }catch(e){if(request===rev)error.value=feedback(e)}
}
async function publish(){
  if(busy.value||!rules.value[0])return
  if(!confirm('对全园区新报修单启用 '+amount.value+' 元的复审起点？'))return
  busy.value=true
  try{
    await ops.commit(route,{amount:amount.value,note:note.value,version:rules.value[0].revision})
    await refresh()
    emit('saved')
  }catch(e){error.value=feedback(e)}
  finally{busy.value=false}
}
onMounted(refresh)
defineExpose({refresh})
</script>
<template>
  <article class="card pad">
    <div class="row between"><h2>故障工单复审</h2>
      <span v-if="rules[0]" class="tag blue">V{{rules[0].revision}} · 满 {{rules[0].review_limit}} 元复审</span>
    </div>
    <p>紧急单一律复审。发布后仅影响各园区新报修的故障单，已提交的工单含退回补充沿用原规则。</p>
    <p role="alert" v-if="error" class="error">{{error}}</p>
    <form class="row" @submit.prevent="publish">
      <label>复审起点（元）<input required type="number" step="0.01" min="0.01" max="999999999999.99" v-model.number="amount"></label>
      <label class="grow">变更原因<input required maxlength="300" v-model.trim="note" placeholder="记录本次调整的业务依据"></label>
      <button class="primary" :disabled="busy||!rules[0]||rules[0].review_limit===amount">发布新版本</button>
    </form>
    <details><summary>最近版本</summary>
      <div class="entry" v-for="r in rules" :key="r.revision"><div>
        <strong>V{{r.revision}} · {{r.review_limit}} 元</strong>　{{r.note}}
        <small>{{r.actor}} · {{stamp(r.created_at)}}</small>
      </div></div>
    </details>
  </article>
</template>
<style scoped>
form{align-items:end;gap:14px}
label{display:grid;gap:5px}
label.grow{min-width:min(200px,100%)}
summary{cursor:pointer;color:var(--brand);margin-top:16px}
</style>
