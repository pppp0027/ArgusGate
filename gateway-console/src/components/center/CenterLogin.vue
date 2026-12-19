<script setup lang="ts">
import { ref } from 'vue'
import { Lock } from '@element-plus/icons-vue'

import { useCenterStore } from '@/stores/center'

const store = useCenterStore()
const token = ref('')
const submitting = ref(false)
const localError = ref('')

async function submit() {
  if (!token.value.trim()) {
    localError.value = '请输入配置中心管理令牌'
    return
  }
  localError.value = ''
  submitting.value = true
  const value = token.value
  token.value = ''
  try {
    await store.login(value)
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <section class="login-shell">
    <div class="login-intro">
      <h2>管理网关配置的版本、发布与回滚</h2>
      <p>
        使用配置中心管理令牌登录。会话固定 15 分钟有效，只通过 HttpOnly Cookie
        传递；令牌不会写入浏览器存储。
      </p>
      <dl>
        <div>
          <dt>全链路审计</dt>
          <dd>每次登录、保存草稿、发布与回滚都会留下记录，鉴权拒绝也会审计。</dd>
        </div>
        <div>
          <dt>修订号并发保护</dt>
          <dd>发布与回滚携带期望修订号，冲突时中心会拒绝覆盖。</dd>
        </div>
      </dl>
    </div>
    <form class="login-card panel" @submit.prevent="submit">
      <div class="login-heading">
        <span class="login-icon" aria-hidden="true">
          <el-icon><Lock /></el-icon>
        </span>
        <div>
          <h2>登录配置中心</h2>
          <p class="muted">输入部署时配置的管理令牌</p>
        </div>
      </div>
      <div v-if="store.expiredMessage" class="notice" role="status">
        {{ store.expiredMessage }}
      </div>
      <div v-if="localError || store.authError" class="notice danger" role="alert">
        {{ localError || store.authError }}
      </div>
      <label class="field">
        <span>管理令牌</span>
        <input
          v-model="token"
          type="password"
          name="admin-token"
          autocomplete="off"
          spellcheck="false"
          placeholder="粘贴管理令牌"
          :disabled="submitting"
        />
      </label>
      <button type="submit" class="primary login-submit" :disabled="submitting">
        {{ submitting ? '正在验证…' : '登录' }}
      </button>
      <p class="muted footnote">
        令牌连续失败 5 次后登录会暂时限速。会话过期后当前页面会自动返回登录页。
      </p>
    </form>
  </section>
</template>

<style scoped>
.login-shell {
  display: grid;
  grid-template-columns: minmax(0, 1.1fr) minmax(340px, 0.9fr);
  gap: 32px;
  align-items: center;
  min-height: 400px;
  padding: 12px 0;
}
.login-intro {
  display: grid;
  gap: 14px;
  align-content: center;
  max-width: 580px;
}
.login-intro h2 {
  font-size: 24px;
  font-weight: 650;
  line-height: 1.3;
  letter-spacing: -0.025em;
}
.login-intro p {
  margin: 0;
  color: var(--muted);
  font-size: 14px;
  line-height: 1.65;
}
.login-intro dl {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
  margin: 6px 0 0;
}
.login-intro dl div {
  padding: 14px 16px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-md);
  box-shadow: var(--shadow-card);
}
.login-intro dt {
  margin-bottom: 4px;
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
}
.login-intro dd {
  margin: 0;
  font-size: 12.5px;
  font-weight: 400;
  color: var(--muted);
  line-height: 1.55;
  letter-spacing: 0;
}
.login-card {
  display: grid;
  gap: 16px;
  padding: 24px;
  border-radius: var(--radius-lg);
}
.login-heading {
  display: flex;
  gap: 12px;
  align-items: center;
}
.login-icon {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--line);
  color: var(--ink);
  font-size: 17px;
  flex-shrink: 0;
}
.login-heading p {
  margin: 2px 0 0;
}
.field {
  display: grid;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.field input {
  font: inherit;
  font-size: 13.5px;
  width: 100%;
  height: 36px;
  padding: 0 12px;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-sm);
  color: var(--ink);
  background: var(--surface);
  transition:
    border-color 140ms ease,
    box-shadow 140ms ease;
}
.field input:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--focus-ring);
}
.login-submit {
  height: 36px;
  width: 100%;
  font-size: 13.5px;
}
.footnote {
  margin: 0;
  line-height: 1.55;
}
@media (max-width: 900px) {
  .login-shell {
    grid-template-columns: 1fr;
    min-height: 0;
  }
}
@media (max-width: 560px) {
  .login-intro dl {
    grid-template-columns: 1fr;
  }
}
</style>
