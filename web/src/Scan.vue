<script setup lang="ts">
import {ref,onBeforeUnmount} from 'vue'
import {ScanLine} from '@lucide/vue'
const emit=defineEmits<{code:[value:string]}>()
const video=ref<HTMLVideoElement>()
const message=ref(''), live=ref(false)
let frame=0,stream:MediaStream|undefined
function stop(){
 cancelAnimationFrame(frame)
 stream?.getTracks().forEach(t=>t.stop())
 live.value=false
}
onBeforeUnmount(stop)
async function start(){
 message.value='';live.value=true
 try{
  const jsQR=(await import('jsqr')).default
  stream=await navigator.mediaDevices.getUserMedia({video:{facingMode:'environment'}})
  if(!live.value||!video.value){stop();return}
  video.value.srcObject=stream
  await video.value.play()
  const canvas=document.createElement('canvas'),ctx=canvas.getContext('2d',{willReadFrequently:true})!
  function run(){
   const v=video.value
   if(!live.value||!v)return
   if(v.videoWidth){
    canvas.width=v.videoWidth;canvas.height=v.videoHeight
    ctx.drawImage(v,0,0)
    const result=jsQR(ctx.getImageData(0,0,canvas.width,canvas.height).data,canvas.width,canvas.height)
    if(result){emit('code',result.data);stop();return}
   }
   frame=requestAnimationFrame(run)
  }
  run()
 }catch{message.value='无法使用相机，请手动输入设备编码。';stop()}
}
</script>
<template>
 <button type="button" @click="live?stop():start()"><ScanLine/>{{live?'停止扫码':'扫码核验'}}</button>
 <video ref="video" v-show="live" playsinline muted style="width:100%"></video>
 <span v-if="message" role="status">{{message}}</span>
</template>