<script setup lang="ts">
import { ref } from 'vue'
import { Lock, Unlock } from '@element-plus/icons-vue'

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
      <span class="eyebrow"
        ><el-icon><Unlock /></el-icon>配置中心</span
      >
      <h2>管理网关配置的版本、发布与回滚</h2>
      <p>
        使用配置中心管理令牌登录。会话固定 15 分钟有效，只通过 HttpOnly Cookie
        传递；令牌不会写入浏览器存储。
      </p>
      <dl>
        <div>
          <dt>审计</dt>
          <dd>每次登录、保存草稿、发布与回滚都会留下记录，鉴权拒绝也会审计。</dd>
        </div>
        <div>
          <dt>保护</dt>
          <dd>发布与回滚携带期望修订号，冲突时中心会拒绝覆盖。</dd>
        </div>
      </dl>
    </div>
    <form class="login-card panel" @submit.prevent="submit">
      <div class="login-heading">
        <el-icon><Lock /></el-icon>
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
  grid-template-columns: minmax(0, 1.15fr) minmax(320px, 0.85fr);
  gap: 32px;
  align-items: center;
  min-height: 430px;
}
.login-intro {
  display: grid;
  gap: 14px;
  align-content: center;
  max-width: 620px;
}
.eyebrow {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  width: fit-content;
  color: var(--teal);
  font-weight: 700;
  font-size: 13px;
}
.login-intro h2 {
  font-size: 30px;
  line-height: 1.25;
  letter-spacing: -0.02em;
}
.login-intro p {
  margin: 0;
  color: var(--muted);
  max-width: 60ch;
}
.login-intro dl {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
  margin: 10px 0 0;
}
.login-intro dl div {
  padding: 12px 14px;
  border-left: 3px solid var(--accent);
  background: white;
  border-radius: 0 7px 7px 0;
  border-top: 1px solid var(--line);
  border-right: 1px solid var(--line);
  border-bottom: 1px solid var(--line);
}
.login-intro dt {
  margin-bottom: 4px;
  color: var(--ink);
  font-weight: 700;
}
.login-intro dd {
  margin: 0;
  font-size: 13px;
  color: var(--muted);
  line-height: 1.55;
}
.login-card {
  display: grid;
  gap: 16px;
  padding: 26px;
  box-shadow: 0 14px 40px #11273912;
}
.login-heading {
  display: flex;
  gap: 12px;
  align-items: center;
}
.login-heading > .el-icon {
  display: grid;
  place-items: center;
  width: 40px;
  height: 40px;
  border-radius: 9px;
  background: #e3f5f2;
  color: var(--teal);
  font-size: 20px;
}
.login-heading p {
  margin: 2px 0 0;
}
.field {
  display: grid;
  gap: 6px;
  font-weight: 600;
}
.field input {
  font: inherit;
  width: 100%;
  padding: 10px 12px;
  border: 1px solid var(--line);
  border-radius: 6px;
  color: var(--ink);
  background: white;
}
.field input:focus {
  outline: 3px solid #149eae40;
  border-color: var(--teal);
}
.primary {
  border-color: var(--teal);
  background: var(--teal);
  color: white;
  font-weight: 600;
}
.primary:hover:not(:disabled) {
  background: #065f56;
  color: white;
}
.login-submit {
  padding: 10px 16px;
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
  .login-intro h2 {
    font-size: 24px;
  }
}
@media (max-width: 560px) {
  .login-intro dl {
    grid-template-columns: 1fr;
  }
}
</style>
