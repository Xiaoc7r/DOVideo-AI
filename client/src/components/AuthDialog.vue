<script setup>
import { ref, onMounted } from 'vue'
const authPanel = ref(null)
onMounted(() => authPanel.value?.querySelector('#auth-username')?.focus())
const authForm = defineModel({ type: Object, required: true })
defineProps({
  authMode: String,
  pendingName: String,
  authError: Boolean,
  authMessage: String,
  authLoading: Boolean,
  trapPanelFocus: Function,
})
const emit = defineEmits(['close', 'submit', 'switch'])
const closeAuthModal = () => emit('close')
const handleAuth = () => emit('submit')
const switchAuthMode = () => emit('switch')
</script>
<template>
  <div class="auth-backdrop" @click.self="closeAuthModal">
    <div
      ref="authPanel"
      class="auth-panel"
      role="dialog"
      aria-modal="true"
      aria-labelledby="auth-title"
      @keydown="trapPanelFocus($event, authPanel)"
    >
      <div class="auth-header">
        <h2 id="auth-title" class="auth-title">
          {{ authMode === 'login' ? '用户登录' : '新用户注册' }}
        </h2>
        <button class="close-btn" @click="closeAuthModal" aria-label="关闭登录窗口">
          <svg
            viewBox="0 0 24 24"
            width="20"
            height="20"
            fill="none"
            stroke="currentColor"
            stroke-width="2"
          >
            <path d="M5 5l14 14M5 19L19 5" />
          </svg>
        </button>
      </div>
      <p v-if="pendingName" class="auth-note">已选 {{ pendingName }}，登录后确认上传。</p>
      <form class="auth-body" @submit.prevent="handleAuth">
        <div class="input-group">
          <label for="auth-username">用户名</label>
          <input
            id="auth-username"
            v-model="authForm.username"
            type="text"
            placeholder="输入账号"
            autocomplete="username"
            autofocus
          />
        </div>
        <div class="input-group">
          <label for="auth-password">密码</label>
          <input
            id="auth-password"
            v-model="authForm.password"
            type="password"
            placeholder="输入密码"
            :autocomplete="authMode === 'login' ? 'current-password' : 'new-password'"
          />
        </div>
        <div class="input-group" v-if="authMode === 'register'">
          <label for="auth-nickname">昵称</label>
          <input
            id="auth-nickname"
            v-model="authForm.nickname"
            type="text"
            placeholder="设置一个好听的名字"
            autocomplete="nickname"
          />
        </div>
        <div class="auth-action">
          <button type="submit" class="cyber-btn" :disabled="authLoading">
            <span v-if="!authLoading">{{ authMode === 'login' ? '立即登录' : '提交注册' }}</span>
            <span v-else>请求处理中...</span>
          </button>
        </div>
        <div class="auth-toggle">
          <span class="toggle-text">{{ authMode === 'login' ? '没有账号?' : '已有账号?' }}</span>
          <button
            type="button"
            class="toggle-link"
            :disabled="authLoading"
            @click="switchAuthMode()"
          >
            {{ authMode === 'login' ? '去注册' : '去登录' }}
          </button>
        </div>
        <p
          v-if="authMessage"
          class="auth-msg"
          :class="{ error: authError }"
          :role="authError ? 'alert' : 'status'"
          aria-live="polite"
        >
          {{ authMessage }}
        </p>
      </form>
    </div>
  </div>
</template>
