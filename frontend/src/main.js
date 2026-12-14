import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { installUi } from './components/ui'
import './styles.css'
import './monitor.css'
import './operations.css'
import './metabase-theme.css'
// 数据开发的画布与抽屉样式，必须最后加载才能覆盖上面的通用规则
import './styles/dev.css'
// 数据分析：看板网格与卡片
import './styles/bi.css'
// 智能体：会话列表、消息流与代码块
import './styles/agent.css'
import App from './App.vue'
import router from './router'
import { initializeTheme } from './theme'
import { permit } from './auth'
import DatabaseBrand from './components/DatabaseBrand.vue'

async function start() {
  initializeTheme()
  const app = createApp(App).use(createPinia()).use(router)
  installUi(app)
  app.component('DatabaseBrand',DatabaseBrand)
  app.directive('permit', permit)
  // 组件渲染/生命周期里没被捕获的异常：兜住并提示，不要整页白掉
  app.config.errorHandler = (error, instance, info) => {
    console.error('[app]', info, error)
    const message = error?.message || '页面渲染出错'
    window.dispatchEvent(new CustomEvent('cdc-fatal-error', { detail: { message } }))
  }
  app.mount('#app')
}

start()
