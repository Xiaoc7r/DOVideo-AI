import { computed, ref, shallowRef, watch } from 'vue'
import { apiRequest, captureAuthSession } from './api.js'

const PAGE_SIZE = 24
export function useMediaLibrary(currentUser, demo = false) {
  const list = shallowRef([])
  const listLoading = ref(false)
  const listError = ref('')
  const searchQuery = ref('')
  const hasMore = ref(false)
  const query = computed(() => searchQuery.value.trim())
  const visibleList = computed(() => {
    if (!demo || !query.value) return list.value
    const filter = query.value.toLocaleLowerCase()
    return list.value.filter((item) => item.filename.toLocaleLowerCase().includes(filter))
  })
  let timer, controller
  let nextPage = false
  function cancel() {
    clearTimeout(timer)
    controller?.abort()
    controller = null
    listLoading.value = false
  }
  function resetLibrary() {
    searchQuery.value = ''
    cancel()
    list.value = []
    listError.value = ''
    hasMore.value = false
    nextPage = false
  }
  watch(
    query,
    () => {
      if (demo) return
      cancel()
      list.value = []
      hasMore.value = false
      listError.value = ''
      if (!currentUser.value) return
      listLoading.value = true
      timer = setTimeout(() => fetchList(), 250)
    },
    { flush: 'sync' },
  )

  async function fetchList({ more = false } = {}) {
    if (demo) return list.value
    if (!currentUser.value) {
      resetLibrary()
      return []
    }
    if (more && (!hasMore.value || listLoading.value || !list.value.length)) return
    cancel()
    const request = new AbortController()
    controller = request
    const session = captureAuthSession()
    const active = () => controller === request && session()
    listLoading.value = true
    listError.value = ''
    nextPage = more
    const params = new URLSearchParams({ limit: String(PAGE_SIZE), query: query.value })
    if (more) params.set('before', String(list.value.at(-1).id))
    try {
      const response = await apiRequest('/media/list?' + params, {
        signal: request.signal,
        cache: 'no-store',
      })
      if (!response.ok) throw new Error('加载视频资料库失败')
      const items = await response.json()
      if (!active()) return
      if (!Array.isArray(items)) throw new Error('资料库数据格式异常')
      hasMore.value = items.length === PAGE_SIZE
      list.value = more ? [...list.value, ...items] : items
      return list.value
    } catch (error) {
      if (active()) listError.value = error.message || '加载视频资料库失败'
    } finally {
      if (controller === request) {
        listLoading.value = false
        controller = null
      }
    }
  }
  function removeMedia(id) {
    const interrupted = listLoading.value
    cancel()
    list.value = list.value.filter((item) => item.id !== id)
    if (!demo && (interrupted || (!list.value.length && hasMore.value))) void fetchList()
  }
  return {
    list,
    listLoading,
    listError,
    searchQuery,
    hasMore,
    visibleList,
    fetchList,
    removeMedia,
    resetLibrary,
    retryList: () => fetchList({ more: nextPage && list.value.length > 0 }),
  }
}
