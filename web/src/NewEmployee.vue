<script setup lang="ts">
import {ref} from 'vue'
import {CirclePlus} from '@lucide/vue'
import {useOps, feedback} from './store'
const dialog = ref<HTMLDialogElement>()
const busy = ref(false), error = ref('')
const store = useOps()
async function save(e:SubmitEvent) {
  if(busy.value) return
  busy.value = true
  error.value = ''
  try {
    const form = e.currentTarget as HTMLFormElement
    await store.commit('/users',Object.fromEntries(new FormData(form)))
    dialog.value?.close()
  } catch(err) { error.value = feedback(err) }
  finally { busy.value = false }
}
</script>
<template>
  <button class="primary" @click="dialog?.showModal()"><CirclePlus/>新增员工</button>
  <dialog ref="dialog" @close="error='';dialog?.querySelector('form')?.reset()" aria-label="新增员工">
    <form @submit.prevent="save">
      <h2>新增员工</h2>
      <label>姓名<input name="name" maxlength="60" required></label>
      <label>账号<input name="username" pattern="[a-z][a-z0-9_\-]{2,31}" required placeholder="3 至 32 位，以小写字母开头"></label>
      <label>部门<input name="department" required maxlength="50"></label>
      <label>岗位<select name="role"><option value="PATROL">巡检员</option><option value="TECH">维修员</option><option value="CHIEF">运维主管</option><option value="STORE">仓管员</option><option value="QA">验收员</option><option value="LEAD">运维负责人</option><option value="IMPLEMENTER">实施人员</option><option value="SUMMARY">汇总查看</option></select></label>
      <label>临时口令<input type="password" name="password" autocomplete="new-password" required minlength="12" placeholder="至少 12 位，首次登录须修改"></label>
      <p v-if="error" role="alert">{{error}}</p>
      <footer><button type="button" @click="dialog?.close()">取消</button><button type="submit" class="primary" :disabled="busy">创建账号</button></footer>
    </form>
  </dialog>
</template>
<style scoped>
form{display:grid;padding:24px;gap:14px;width:min(430px,88vw)}
label{display:grid;gap:6px;font-size:14px}
input,select{padding:10px;border:1px solid #dce4ef;border-radius:8px}
footer{display:flex;justify-content:flex-end;gap:16px}
p{color:#b93238}
</style>
