import {createApp} from 'vue'
import {createPinia} from 'pinia'
import {createRouter, createWebHashHistory} from 'vue-router'
import App from './App.vue'
import 'element-plus/theme-chalk/base.css'
import 'element-plus/theme-chalk/el-message.css'
import 'element-plus/theme-chalk/el-overlay.css'
import 'element-plus/theme-chalk/el-message-box.css'
import './style.css'

const router = createRouter({
  history:createWebHashHistory(),
  routes:[{path:'/:page?/:id?', component:()=>import('./Workspace.vue')}],
  scrollBehavior:(_to,_from,saved)=>saved||{top:0}
})
createApp(App).use(createPinia()).use(router).mount('#app')
