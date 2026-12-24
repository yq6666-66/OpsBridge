<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {feedback,stamp,useOps,type Order} from './store'

type Assignment={id:number,helper:string,invited_by:string,state:string,instruction:string,
  invited_at:string,conclusion?:string,closed_at?:string}
type Data={version:number,revision?:number,amount?:number,helpers:Assignment[],
  available?:{username:string,name:string}[],lastUrged?:string}
const props=defineProps<{order:Order}>()
const ops=useOps(),data=ref<Data>(),error=ref(''),busy=ref(false)
const isChief=computed(()=>ops.role==='CHIEF')
const coordinator=computed(()=>isChief.value||ops.role==='TECH'&&props.order.assignee===ops.user?.username)
const canUrge=computed(()=>isChief.value&&['待接单','已接单','维修中'].includes(props.order.status))
const permitted=computed(()=>['CHIEF','TECH','LEAD','QA','PATROL'].includes(ops.role))
const helper=ref(''),instruction=ref(''),reason=ref(''),notes=ref<Record<number,string>>({})
let rev=0,last='',key=''
async function load(){
  const request=++rev
  data.value=undefined
  error.value=''
  if(!permitted.value)return
  try{
    const result=await ops.call<Data>('/work-orders/'+props.order.id+'/coordination')
    if(rev!==request)return
    if(result.version!==props.order.version){error.value='工单已更新，请刷新后查看协作。';return}
    data.value=result
    if(!result.available?.some(u=>u.username===helper.value))helper.value=''
  }catch(e){if(rev===request)error.value=feedback(e)}
}
watch(()=>[props.order.id,props.order.version,ops.user?.username],load,{immediate:true})
async function send(action:string,note:string,taskId?:number){
  if(busy.value||!data.value||!note.trim())return
  const body={action,note:note.trim(),version:data.value.version,taskId,helper:action==='发起协作'?helper.value:undefined}
  const content=JSON.stringify(body)
  if(content!==last){last=content;key=crypto.randomUUID()}
  busy.value=true
  error.value=''
  try{
    await ops.commit('/work-orders/'+props.order.id+'/actions',body,key)
    last='';helper.value=instruction.value=reason.value=''
    notes.value={}
  }catch(e){error.value=feedback(e)}
  finally{busy.value=false}
}
</script>
<template>
  <section v-if="permitted&&(error||data?.revision||data?.helpers.length||canUrge||data?.available)" class="card pad collab">
    <div class="row between">
      <h2>审批与协作</h2>
      <small v-if="data?.revision">复审规则 V{{data.revision}}<template v-if="data.amount"> · 满 {{data.amount}} 元或紧急单</template></small>
    </div>
    <p v-if="error" role="alert" class="error">{{error}} <button class="link" @click="ops.refresh().then(load)">刷新</button></p>
    <template v-if="data">
      <details v-if="canUrge">
        <summary>催办主修人员<span v-if="data.lastUrged"> · 上次 {{stamp(data.lastUrged)}}</span></summary>
        <form class="row" @submit.prevent="send('催办',reason)">
          <input v-model.trim="reason" class="grow" required maxlength="500" aria-label="催办原因" placeholder="填写催办原因，5 分钟内限一次">
          <button :disabled="busy">发送催办</button>
        </form>
      </details>
      <form v-if="data.available?.length" class="row" @submit.prevent="send('发起协作',instruction)">
        <select v-model="helper" required aria-label="协作人员">
          <option value="" disabled>选择协作人员</option>
          <option v-for="person in data.available" :key="person.username" :value="person.username">{{person.name}} · {{person.username}}</option>
        </select>
        <input class="grow" v-model.trim="instruction" required maxlength="500" aria-label="协作要求" placeholder="需要协助的维修事项">
        <button :disabled="busy">发起协作</button>
      </form>
      <p v-else-if="data.available&&!data.helpers.length">暂无可协作的其他维修员。</p>
      <div class="entry" v-for="h in data.helpers" :key="h.id">
        <div class="grow">
          <div class="row between">
            <strong>{{ops.name(h.helper)}} · {{h.state}}</strong>
            <small>{{ops.name(h.invited_by)}} 发起 · {{stamp(h.invited_at)}}</small>
          </div>
          <p>{{h.instruction}}</p>
          <small v-if="h.conclusion">{{h.conclusion}} · {{stamp(h.closed_at||'')}}</small>
          <form class="row" v-if="h.state==='待协作'&&(coordinator||h.helper===ops.user?.username)"
            @submit.prevent="send(coordinator?'取消协作':'提交协作',notes[h.id],h.id)">
            <input class="grow" v-model.trim="notes[h.id]" required maxlength="500" :aria-label="coordinator?'取消原因':'协作记录'" :placeholder="coordinator?'填写取消原因':'填写协作结果'">
            <button :disabled="busy">{{coordinator?'取消协作':'提交协作'}}</button>
          </form>
        </div>
      </div>
    </template>
  </section>
</template>
<style scoped>
.collab{min-width:0;overflow-wrap:anywhere}
form,details{margin-top:12px}
summary{cursor:pointer;color:var(--brand)}
form .grow{min-width:min(190px,100%)}
select{width:auto;max-width:100%}
</style>
