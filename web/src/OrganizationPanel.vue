<script setup lang="ts">
import {computed,onMounted,reactive,ref,watch} from 'vue'
import {feedback,useOps,stamp} from './store'
import {Building2,UserRoundCog} from '@lucide/vue'

type Scope = {
  role_code:string,site_code:string,area_scope:string,warehouse_scope:string,
  extra_site:string|null,price_access:boolean,department:string,name:string
}
type Employee = Scope & {username:string,auth_version:number,post_id:number|null,enabled:boolean,import_until:string|null}
type Post = Scope & {id:number}
type Directory = {staff:Employee[],posts:Post[],departments:string[]}
type Task = {id:number,kind:string,device_code:string,reference_code:string,status:string}
const roles:Record<string,string> = {
  PATROL:'巡检员',TECH:'维修员',CHIEF:'运维主管',STORE:'仓管员',
  QA:'验收员',LEAD:'运维负责人',IMPLEMENTER:'实施人员',SUMMARY:'汇总查看'
}
const categories:Record<string,string>={TASK:'巡检',ORDER:'维修',REPORT:'报修',COUNT:'盘点',HELP:'协作'}
const emit=defineEmits<{saved:[]}>()
const ops=useOps(),route='/enterprise/organization'
const state=ref<Directory>({staff:[],departments:[],posts:[]})
const editing=ref(false),busy=ref(false),error=ref(''),loading=ref(false)
const department=ref(''),chosen=ref(''),postId=ref<number>(),pending=ref<Task[]>([])
const employee=computed(()=>state.value.staff.find(u=>u.username===chosen.value))
const post=computed(()=>state.value.posts.find(p=>p.id===postId.value))
const receivers=ref<Record<string,string>>({})
const form=reactive({department:'',name:'',role:'PATROL',site:'MAIN',area:'*',warehouse:'NONE',price:false,multi:false,minutes:0})
const canPrice=computed(()=>['STORE','CHIEF'].includes(form.role))
const warehouses=computed(()=>[
  ...((form.site==='MAIN'||form.multi)?['WH01','WH02']:[]),
  ...((form.site==='EAST'||form.multi)?['WH03']:[])
])
function description(p:Scope){
  return [roles[p.role_code],p.site_code==='MAIN'?'默认园区':'东园区',p.area_scope==='*'?'全部区域':p.area_scope,
    p.warehouse_scope==='*'?'授权园区所有仓库':p.warehouse_scope==='NONE'?'无仓库':p.warehouse_scope,
    p.extra_site?'可切换园区':'',p.price_access?'可看价格':''].filter(Boolean).join(' · ')
}
let revision=0, taskRevision=0
async function refresh(){
  const rev=++revision
  loading.value=true
  try{
    const result=await ops.call<Directory>(route)
    if(rev!==revision)return
    state.value=result
    form.department ||= result.departments[0]||''
    error.value=''
  }catch(e){if(rev===revision)error.value=feedback(e)}
  finally{if(rev===revision)loading.value=false}
}
watch([employee,editing],async ([user,create])=>{
  const rev=++taskRevision
  pending.value=[]
  receivers.value={}
  postId.value=undefined
  error.value=''
  if(create){
    Object.assign(form,{name:'',role:'PATROL',site:'MAIN',area:'*',warehouse:'NONE',price:false,multi:false,minutes:0})
    return
  }
  if(!user)return
  Object.assign(form,{role:user.role_code,site:user.site_code,area:user.area_scope,warehouse:user.warehouse_scope,
    price:!!user.price_access,multi:!!user.extra_site,minutes:0})
  try{
    const result=await ops.call<Task[]>(route+'/pending?username='+encodeURIComponent(user.username))
    if(rev===taskRevision)pending.value=result
  }catch(e){if(rev===taskRevision)error.value=feedback(e)}
})
watch(warehouses,list=>{
  if(!['NONE','*',...list].includes(form.warehouse))form.warehouse='NONE'
})
watch(()=>form.role,role=>{
  if(!canPrice.value)form.price=false
  if(editing.value&&role==='IMPLEMENTER')Object.assign(form,{site:'MAIN',area:'*',warehouse:'WH01',multi:false})
})
async function save(action:string,body:unknown){
  if(busy.value||loading.value)return
  busy.value=true
  error.value=''
  try{
    await ops.commit(action==='scope'?'/enterprise/scope':route+'/'+action,body)
    if(action==='departments'){form.department=department.value;department.value=''}
    if(action==='posts')form.name=''
    await refresh()
    emit('saved')
  }catch(e){error.value=feedback(e)}
  finally{busy.value=false}
}
function changePost(){
  const user=employee.value,target=post.value
  if(!user||!target)return
  if(confirm('将 '+user.name+' 调整为 '+target.department+' / '+target.name+'？原会话和临时导入授权将失效。'))
    save('assign',{username:user.username,postId:target.id,version:user.auth_version})
}
function updateScope(){
  if(editing.value){save('posts',{...form});return}
  const user=employee.value
  if(!user)return
  const {site,area,warehouse,price,multi,minutes}=form
  save('scope',{username:user.username,version:user.auth_version,site,area,warehouse,price,multi,minutes})
}
const taskKey=(t:Task)=>t.kind+'-'+t.id
function handover(t:Task){
  const to=receivers.value[taskKey(t)]
  if(to&&confirm('将 '+t.reference_code+' 交给 '+ops.name(to)+'？'))
    save('handover',{username:chosen.value,to,kind:t.kind,id:t.id})
}
onMounted(refresh)
defineExpose({refresh})
</script>
<template>
  <article class="card organization" :aria-busy="loading||busy">
    <div class="row between">
      <h2>组织与岗位</h2>
      <div class="row">
        <button :aria-pressed="!editing" @click="editing=false"><UserRoundCog/>员工授权</button>
        <button :aria-pressed="editing" @click="editing=true"><Building2/>部门与岗位</button>
      </div>
    </div>
    <p v-if="error" role="alert" class="error">{{error}}</p>
    <fieldset :disabled="busy||loading">
      <form v-if="editing" class="row bottom" @submit.prevent="save('departments',{department})">
        <label>部门名称<input v-model.trim="department" maxlength="50" required placeholder="例如 东园物资部"></label>
        <button>新增部门</button>
      </form>
      <template v-else>
        <div class="grid">
          <label>员工<select v-model="chosen" required>
            <option value="" disabled>选择员工</option>
            <option v-for="u in state.staff" :key="u.username" :value="u.username">{{u.name}} · {{u.username}}{{u.enabled?'':'（停用）'}}</option>
          </select></label>
          <label v-if="employee">调整岗位<select v-model="postId">
            <option :value="undefined" disabled>{{state.posts.length?'选择已登记岗位':'请先在「部门与岗位」登记'}}</option>
            <option v-for="p in state.posts" :key="p.id" :value="p.id">{{p.department}} / {{p.name}}</option>
          </select></label>
        </div>
        <div v-if="employee" class="summary">
          <strong>{{employee.department}} / {{state.posts.find(p=>p.id===employee?.post_id)?.name||'单独授权'}}</strong>
          <small>{{description(employee)}}</small>
          <small v-if="employee.import_until">导入授权到期时间 {{stamp(employee.import_until)}}</small>
          <div v-if="post" class="row between proposal">
            <div><strong>调整后 · {{post.department}} / {{post.name}}</strong><small>{{description(post)}}</small></div>
            <button type="button" class="primary" @click="changePost">确认调岗</button>
          </div>
        </div>
        <p v-else>选择员工查看当前权限与在办单据，或进入「部门与岗位」建立授权模板。</p>
        <div v-if="pending.length">
          <h3>在办单据 · {{pending.length}}</h3>
          <p>待巡检和待接单可转交给同岗位人员。其余在办单据请先结清。</p>
          <div v-for="t in pending" :key="taskKey(t)" class="entry row">
            <div class="grow">{{categories[t.kind]}} · {{t.device_code}} · {{t.reference_code}}<small>{{t.status}}</small></div>
            <template v-if="t.kind==='TASK'||t.kind==='ORDER'&&t.status==='待接单'">
              <select v-model="receivers[taskKey(t)]" :aria-label="'接手人 '+t.reference_code">
                <option :value="undefined" disabled>选择接手人</option>
                <option v-for="u in state.staff.filter(u=>u.enabled&&u.username!==chosen&&u.role_code===(t.kind==='TASK'?'PATROL':'TECH'))"
                  :key="u.username" :value="u.username">{{u.name}} · {{u.username}}</option>
              </select>
              <button :disabled="!receivers[taskKey(t)]" @click="handover(t)">交接</button>
            </template>
          </div>
        </div>
      </template>
      <form v-if="editing||employee" @submit.prevent="updateScope">
        <h3>{{editing?'登记岗位':'员工业务范围'}}</h3>
        <p>{{editing?'按基础角色限定动作，岗位指定数据范围。新增岗位不会自动修改员工权限。':'保存单独授权后将解除岗位模板关联，保留基础角色，原会话失效。'}}</p>
        <div class="grid">
          <template v-if="editing">
            <label>所属部门<select v-model="form.department" required><option v-for="d in state.departments" :key="d">{{d}}</option></select></label>
            <label>岗位名称<input v-model.trim="form.name" maxlength="50" required placeholder="例如 东园收货员"></label>
            <label>基础角色<select v-model="form.role"><option v-for="(label,code) in roles" :key="code" :value="code">{{label}}</option></select></label>
          </template>
          <label>所在园区<select v-model="form.site"><option value="MAIN">默认园区</option><option value="EAST">东园区</option></select></label>
          <label>设备区域<select v-model="form.area"><option value="*">全部区域</option><option>A区</option><option>B区</option><option>设备间</option></select></label>
          <label>仓库<select v-model="form.warehouse">
            <option v-for="w in warehouses" :key="w">{{w}}</option>
            <option value="*">授权园区所有仓库</option><option value="NONE">无</option>
          </select></label>
          <label v-if="!editing&&form.role==='IMPLEMENTER'">导入授权分钟，0 表示撤销<input v-model.number="form.minutes" required type="number" min="0" max="480"></label>
        </div>
        <div class="row between">
          <div class="row">
            <label v-if="canPrice"><input type="checkbox" v-model="form.price"> 查看价格</label>
            <label><input type="checkbox" v-model="form.multi"> 可切换两个园区</label>
          </div>
          <button class="primary">{{editing?'新增岗位':'保存授权'}}</button>
        </div>
      </form>
      <template v-if="editing&&state.posts.length">
        <h3>已登记岗位 · {{state.posts.length}}</h3>
        <div class="entry" v-for="p in state.posts" :key="p.id">
          <div><strong>{{p.department}} / {{p.name}}</strong><small>{{description(p)}}</small></div>
        </div>
      </template>
    </fieldset>
  </article>
</template>
<style scoped>
.organization{padding:20px;min-width:0}
fieldset{margin:0;padding:0;border:none;min-width:0}
.bottom{margin-top:16px;align-items:end}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(180px,100%),1fr));gap:12px;margin:16px 0}
.grid label,.bottom label{display:grid;gap:6px;min-width:0}
button[aria-pressed=true]{color:var(--brand);background:#edf4ff;border-color:var(--brand)}
.summary{background:#f3f7fd;border-radius:8px;padding:14px}
.proposal{border-top:1px solid var(--rule);padding-top:12px;margin-top:12px}
h3{font-size:15px;margin:20px 0 6px}
.entry select{max-width:170px}
.entry .grow{min-width:120px}
.row input[type=checkbox]{width:16px;min-height:0;height:16px;vertical-align:middle}
</style>
