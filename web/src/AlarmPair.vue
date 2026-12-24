<script setup lang="ts">
import {ref,onMounted} from 'vue'
import {feedback,useOps} from './store'
const p=defineProps<{point:string,peers:{code:string,metric:string}[]}>()
const ops=useOps(),path='/alarm-pairs/'+encodeURIComponent(p.point)
const rule=ref({enabled:false,companion:'',revision:0}),msg=ref(''),busy=ref(false),saved=ref(false)
async function run(action:string){
 busy.value=true;msg.value=''
 try{
  if(action!=='read'){
   const res=await ops.call<{result:string}>(path+(action==='test'?'/evaluate':''),action==='test'?{}:rule.value)
   msg.value=res.result
  }
  rule.value=await ops.call<typeof rule.value>(path)
  saved.value=rule.value.enabled
 }catch(e){msg.value=feedback(e)}
 finally{busy.value=false}
}
onMounted(()=>run('read'))
</script>
<template>
 <details class="pair">
  <summary>联合告警 · {{saved?'启用中':'未启用'}} · v{{rule.revision}}</summary>
  <p>两个测点均在告警中且近两分钟有采样时，每 15 秒核对一次。主测点 {{point}} 的设备若只有一张在办故障单则关联，无单时自动报修。多单或已人工确认时留给值班员核查。</p>
  <form @submit.prevent="run('save')">
   <label>同区域测点<select required v-model="rule.companion"><option value="">请选择</option><option v-for="peer in peers" :value="peer.code" :key="peer.code">{{peer.code}} · {{peer.metric}}</option></select></label>
   <label><input type="checkbox" v-model="rule.enabled">启用自动关联与报修</label>
   <button :disabled="busy||!rule.companion">保存联合规则</button>
   <button type="button" v-if="saved" :disabled="busy" @click="run('test')">执行已保存规则</button>
  </form>
  <p role="status">{{msg}}</p>
 </details>
</template>
<style scoped>
.pair{border-bottom:1px solid #dce4ef;margin-bottom:15px;padding:0 0 14px}
summary{cursor:pointer;color:#1762a7;font-weight:600}
form,label{display:flex;gap:8px;flex-wrap:wrap;align-items:center}p{line-height:1.65}
</style>
