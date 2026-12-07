import { createWebHashHistory, createRouter } from 'vue-router'
import { bookRoutes } from './bookRouter'
import { sourceRoutes } from './sourceRouter'

const router = createRouter({
  //   history: createWebHistory(process.env.BASE_URL),
  history: createWebHashHistory(),
  routes: [bookRoutes, sourceRoutes].flat(),
})

router.afterEach(to => {
  if (to.name == 'shelf') document.title = '书架'
  if (to.name == 'explore') document.title = '发现'
  if (to.name == 'notebook') document.title = '笔记本'
  if (to.name == 'sourceSearch') document.title = '源内搜索'
})

export default router
