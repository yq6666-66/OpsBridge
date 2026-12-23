<script setup lang="ts">
import {computed, ref, onMounted, onBeforeUnmount} from 'vue'
import {useRouter,useRoute} from 'vue-router'
import {Bell, Boxes, CheckSquare, ChevronDown, ChevronRight, ClipboardCheck, ClipboardList, FileSpreadsheet, LayoutGrid, LogOut, MapPin, Menu, Package, RefreshCw, Settings2, History,ShieldCheck, Users, X, Truck} from '@lucide/vue'
import Brand from './Brand.vue'
import {ElMessage} from 'element-plus'
import {feedback,useOps,roles,stamp} from './store'

const s=useOps(), route=useRoute(), router=useRouter()
const page=computed(()=>String(route.params.page||'home'))
const username=ref(''),password=ref(''),switcher=ref(false),menu=ref(false)
const activeTime=ref(''),now=()=>activeTime.value=stamp(new Date().toISOString()).slice(11,19)
const ticker=setInterval(now,1000)
const groups=[
 {name:'日常运维',items:[
  {id:'home',text:'我的工作台',icon:LayoutGrid},
  {id:'tasks',text:'巡检任务',icon:ClipboardCheck,allow:['CHIEF','PATROL']},
  {id:'orders',text:'工单中心',icon:ClipboardList,allow:['PATROL','TECH','CHIEF','QA','STORE']},
  {id:'accept',text:'待我验收',icon:CheckSquare,allow:['QA']},
  {id:'inbox',text:'消息中心',icon:Bell}]},
 {name:'设备与仓储',items:[
  {id:'devices',text:'设备台账',icon:Package},
  {id:'picks',text:'领料管理',icon:Truck,allow:['CHIEF','TECH','STORE']},
  {id:'stock',text:'库存与流水',icon:Boxes,allow:['STORE','ADMIN','CHIEF']}]},
 {name:'系统管理',items:[
  {id:'imports',text:'导入导出',icon:FileSpreadsheet,allow:['ADMIN']},
  {id:'users',text:'员工与账号',icon:Users,allow:['ADMIN']},
  {id:'audit',text:'操作日志',icon:History,allow:['ADMIN']},
  {id:'dict',text:'数据字典',icon:Settings2,allow:['ADMIN']}]}
]
const nav=computed(()=>groups.map(g=>({...g,items:g.items.filter(i=>!i.allow||i.allow.includes(s.role))})).filter(g=>g.items.length))
const current=computed(()=>nav.value.flatMap(g=>g.items).find(i=>i.id===page.value))
const accounts={...roles,tech2:['TECH','维修员 02']}
const roleTitle=computed(()=>accounts[s.user?.username as keyof typeof accounts]?.[1]||Object.values(roles).find(r=>r[0]===s.role)?.[1]||s.role)
async function enter(name?:string,pass=''){
 switcher.value=menu.value=false
 ElMessage.closeAll()
 await router.replace('/')
 if(name)await s.boot(name,pass)
 else await s.logout()
 password.value=''
}
const replacement=ref('')
async function changePassword(){
 if(s.busy)return
 s.busy=true
 try{
  await s.call('/password',{current:password.value,replacement:replacement.value})
  s.session.user=null;replacement.value=password.value=s.error=''
  ElMessage.success('口令已更新，请重新登录')
 }catch(e){s.error=feedback(e)}finally{s.busy=false}
}
function close(){switcher.value=menu.value=false}
function escape(e:KeyboardEvent){if(e.key==='Escape')close()}
onMounted(()=>{now();s.boot(undefined,'',true);window.addEventListener('keydown',escape)})
onBeforeUnmount(()=>{clearInterval(ticker);window.removeEventListener('keydown',escape)})
</script>

<template>
<div v-if="!s.ready" role="status" class="splash"><Brand/>正在连接工作区…</div>
<div v-else-if="!s.user" class="splash">
 <div class="auth"><Brand/><h1>登录运维工作台</h1>
  <p v-if="s.error" class="error" role="alert">{{s.error}} <button class="link" @click="s.boot()">重新连接</button></p>
  <div v-if="s.session.demo" class="grid2">
    <button v-for="(r,k) in accounts" :key="k" :disabled="s.busy" @click="enter(k)">{{r[1]}}</button>
  </div>
  <form v-else @submit.prevent="enter(username,password)">
   <label>账号<input v-model.trim="username" required autocomplete="username"></label>
   <label>密码<input v-model="password" type="password" required autocomplete="current-password"></label>
   <button class="primary" :disabled="s.busy">登录</button>
  </form>
  <small>{{s.session.demo?'本地演示 · 选择岗位进入':'澜湾海洋馆 · 设备运维与工单管理'}}</small>
 </div>
</div>
<div v-else-if="s.user.mustChange" class="splash">
 <div class="auth">
  <Brand/><h1>更换初始密码</h1><p v-if="s.error" class="error" role="alert">{{s.error}}</p>
  <form @submit.prevent="changePassword">
    <label>初始密码<input type="password" v-model="password" required autocomplete="current-password"></label>
    <label>新密码（至少 12 位，最多 72 字节）<input type="password" v-model="replacement" minlength="12" required autocomplete="new-password"></label>
    <button class="primary" :disabled="s.busy">更新密码并重新登录</button>
  </form>
 </div>
</div>
<div v-else class="shell"  @click="switcher=false">
 <div v-if="menu" class="backdrop" @click="menu=false"></div>
 <aside :class="{show:menu}">
  <div class="brandRow"><Brand/><button class="icon mobile" aria-label="关闭导航" @click="menu=false"><X/></button></div>
  <nav aria-label="功能导航">
   <section v-for="g in nav" :key="g.name">
    <small>{{g.name}}</small>
    <RouterLink v-for="i in g.items" :key="i.id" :to="'/'+i.id" @click="menu=false" :class="{chosen:page===i.id}">
     <component :is="i.icon"/><span>{{i.text}}</span><b v-if="i.id==='inbox'&&s.unread">{{s.unread}}</b>
    </RouterLink>
   </section>
  </nav>
  <div class="location"><MapPin/><div>澜湾海洋馆<small>默认园区 · {{s.session.demo?'模拟环境':'运维中心'}}</small></div></div>
 </aside>
 <div class="main">
  <header>
   <button class="icon mobile" aria-label="打开导航" @click.stop="menu=true"><Menu/></button>
   <span class="crumb"><span class="wide">运维管理<ChevronRight/></span><strong>{{current?.text||'工作台'}}</strong></span>
   <div class="right">
    <span class="wide">{{activeTime}}</span>
    <span v-if="s.session.demo" class="tag gray desktop">本地演示</span>
    <button class="icon" :class="{spinning:s.loading}" aria-label="刷新工作区" title="刷新工作区" :disabled="s.loading" @click="s.refresh"><RefreshCw/></button>
    <RouterLink class="icon bell desktop" to="/inbox" aria-label="消息中心"><Bell/><em v-if="s.unread"></em></RouterLink>
    <button class="account" :aria-expanded="switcher" @click.stop="switcher=!switcher"><b>{{s.user.name.slice(0,1)}}</b><span class="desktop">{{s.user.name}} · </span>{{roleTitle}}<ChevronDown/></button>
   </div>
   <div v-if="switcher" class="switcher card" @click.stop>
    <small><ShieldCheck/>{{s.session.demo?'切换演示岗位':'当前账号'}} · {{s.user.username}}</small>
    <template v-if="s.session.demo">
     <button v-for="(r,k) in accounts" :key="k" :disabled="s.busy||k===s.user.username" @click="enter(k)">{{r[1]}}<small>{{k}}</small></button>
    </template>
    <button @click="enter()">退出登录<LogOut/></button>
   </div>
  </header>
  <main>
   <div v-if="s.error" class="error" role="alert">{{s.error}} <button class="link" @click="s.refresh">重试</button></div>
   <RouterView v-if="current" :key="s.user.username"/>
   <div v-else class="card blank">该岗位没有此入口。<RouterLink to="/">返回工作台</RouterLink></div>
  </main>
 </div>
</div>
</template>