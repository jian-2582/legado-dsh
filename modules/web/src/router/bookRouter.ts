import { createWebHashHistory, createRouter } from 'vue-router'

export const bookRoutes = [
  {
    path: '/notebook',
    name: 'notebook',
    component: () => import('../views/BookNotebook.vue'),
  },
  {
    path: '/sourceSearch',
    name: 'sourceSearch',
    component: () => import('../views/SourceSearch.vue'),
  },
  {
    path: '/explore',
    name: 'explore',
    component: () => import('../views/BookExplore.vue'),
  },
  {
    path: '/',
    name: 'shelf',
    component: () => import('../views/BookShelf.vue'),
  },
  {
    path: '/chapter',
    name: 'chapter',
    component: () => import('../views/BookChapter.vue'),
  },
]

const router = createRouter({
  // mode: "history",
  history: createWebHashHistory(),
  routes: bookRoutes,
})

export default router
