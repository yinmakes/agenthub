/* 登录页与管理员用户/审计视图。 */
import { api } from '../api.js';
import { h, icon, tag, absoluteTime, drawer, field, input, select, toast, empty } from '../ui.js';

const ROLE_LABEL = { ADMIN: '管理员', BUILDER: '构建者', VIEWER: '使用者' };
const ROLE_TONE = { ADMIN: 'info', BUILDER: 'ok', VIEWER: 'neutral' };

export function renderLogin(container, onSuccess) {
  const userInput = input('username', { placeholder: '用户名', maxlength: 64 });
  const passInput = input('password', { type: 'password', placeholder: '密码', maxlength: 128 });
  const errorBox = h('div', { class: 'form-error', role: 'alert', hidden: true });
  const submit = h('button', { class: 'btn primary', type: 'submit', style: { width: '100%', justifyContent: 'center' } }, '登录');

  const form = h('form', { class: 'form' },
    field('用户名', userInput),
    field('密码', passInput),
    errorBox,
    submit);
  form.addEventListener('submit', async event => {
    event.preventDefault();
    errorBox.hidden = true;
    submit.disabled = true;
    try {
      const status = await api('/auth/login', {
        method: 'POST',
        body: { username: userInput.value.trim(), password: passInput.value },
      });
      await onSuccess(status);
    } catch (failure) {
      errorBox.replaceChildren(icon('alert'), failure.message);
      errorBox.hidden = false;
    } finally {
      submit.disabled = false;
    }
  });

  container.replaceChildren(h('div', { class: 'login-page' },
    h('div', { class: 'card login-card' },
      h('div', { class: 'login-head' },
        h('h1', {}, 'AgentHub'),
        h('p', { class: 'muted' }, '请登录以访问智能体工作台')),
      form)));
  setTimeout(() => userInput.focus(), 40);
}

export function openChangePasswordDrawer() {
  drawer({
    title: '修改密码',
    description: '修改成功后，当前会话保持有效，其他设备上的登录会话将自动下线。',
    submitText: '确认修改',
    content: h('div', { class: 'form' },
      field('当前密码', input('currentPassword', { type: 'password', autocomplete: 'current-password', maxlength: 128, placeholder: '输入当前密码' })),
      field('新密码', input('newPassword', { type: 'password', autocomplete: 'new-password', maxlength: 128, placeholder: '至少 8 位' })),
      field('确认新密码', input('confirmPassword', { type: 'password', autocomplete: 'new-password', maxlength: 128, placeholder: '再次输入新密码' }))),
    async onSubmit(form) {
      const currentPassword = form.get('currentPassword') ?? '';
      const newPassword = form.get('newPassword') ?? '';
      const confirmPassword = form.get('confirmPassword') ?? '';
      if (newPassword.length < 8) throw new Error('新密码长度须为 8 至 128 位');
      if (newPassword === currentPassword) throw new Error('新密码不能与当前密码相同');
      if (newPassword !== confirmPassword) throw new Error('两次输入的新密码不一致');
      await api('/auth/password', {
        method: 'POST',
        body: { currentPassword, newPassword },
      });
      toast('密码已修改，其他会话已下线');
    },
  });
}

function openUserDrawer(existing, onSaved) {
  const editing = Boolean(existing);
  const roleSelect = select('role', [
    ['ADMIN', '管理员（ADMIN）'],
    ['BUILDER', '构建者（BUILDER）'],
    ['VIEWER', '使用者（VIEWER）'],
  ], existing?.role ?? 'BUILDER');
  drawer({
    title: editing ? `编辑用户：${existing.username}` : '新建用户',
    description: editing ? '密码留空则不修改。' : '新用户至少需要 8 位密码。',
    submitText: editing ? '保存' : '创建用户',
    content: h('div', { class: 'form' },
      !editing && field('用户名', input('username', { maxlength: 64, placeholder: 'alice' })),
      field('显示名称', input('displayName', { value: existing?.displayName ?? '', maxlength: 120, required: false, placeholder: '张三' }), { optional: '可选' }),
      field('角色', roleSelect),
      field(editing ? '重置密码' : '初始密码', input('password', { type: 'password', required: !editing, maxlength: 128, placeholder: '至少 8 位' }), editing ? { optional: '可选' } : {})),
    async onSubmit(form) {
      if (editing) {
        await api('/users/' + encodeURIComponent(existing.id), {
          method: 'PUT',
          body: {
            displayName: form.get('displayName') ?? '',
            role: form.get('role'),
            enabled: existing.enabled,
            password: form.get('password') ?? '',
          },
        });
        toast('用户已更新');
      } else {
        await api('/users', {
          method: 'POST',
          body: {
            username: form.get('username').trim(),
            displayName: (form.get('displayName') ?? '').trim(),
            role: form.get('role'),
            password: form.get('password'),
          },
        });
        toast('用户已创建');
      }
      await onSaved();
    },
  });
}

export async function AdminView(el, ctx) {
  ctx.setActions(h('button', {
    class: 'btn primary',
    onclick: () => openUserDrawer(null, () => ctx.rerender()),
  }, icon('plus'), '新建用户'));

  const [users, logs] = await Promise.all([api('/users'), api('/audit-logs?limit=50')]);

  const usersCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '用户管理', h('span', { class: 'count' }, users.length))),
    h('div', { class: 'card-body flush' }, users.length
      ? h('div', { class: 'table-wrap' }, h('table', { class: 'table' },
        h('thead', {}, h('tr', {}, h('th', {}, '用户名'), h('th', {}, '显示名称'), h('th', {}, '角色'), h('th', {}, '状态'), h('th', {}, '创建时间'), h('th', {}, '操作'))),
        h('tbody', {}, users.map(u => h('tr', {},
          h('td', { class: 'mono' }, u.username),
          h('td', {}, u.displayName),
          h('td', {}, tag(ROLE_LABEL[u.role] ?? u.role, ROLE_TONE[u.role] ?? 'neutral')),
          h('td', {}, tag(u.enabled ? '启用' : '停用', u.enabled ? 'ok' : 'warn')),
          h('td', { class: 'cell-time' }, absoluteTime(u.createdAt)),
          h('td', {}, h('div', { class: 'detail-actions' },
            h('button', { class: 'btn secondary', onclick: () => openUserDrawer(u, () => ctx.rerender()) }, '编辑'),
            h('button', {
              class: 'btn ghost',
              onclick: async () => {
                try {
                  await api('/users/' + encodeURIComponent(u.id), {
                    method: 'PUT',
                    body: { displayName: u.displayName, role: u.role, enabled: !u.enabled, password: '' },
                  });
                  toast(u.enabled ? '已停用账号' : '已启用账号');
                  ctx.rerender();
                } catch (failure) { toast(failure.message, 'error'); }
              },
            }, u.enabled ? '停用' : '启用'))))))))
      : empty('shield', '暂无用户', '点击右上角创建团队成员账号。')));

  const logsCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '操作审计（最近 50 条）')),
    h('div', { class: 'card-body flush' }, logs.length
      ? h('div', { class: 'table-wrap' }, h('table', { class: 'table' },
        h('thead', {}, h('tr', {}, h('th', {}, '时间'), h('th', {}, '操作人'), h('th', {}, '动作'), h('th', {}, '结果'), h('th', {}, '说明'))),
        h('tbody', {}, logs.map(entry => h('tr', {},
          h('td', { class: 'cell-time' }, absoluteTime(entry.createdAt)),
          h('td', { class: 'mono' }, entry.actorName ?? '—'),
          h('td', { class: 'mono' }, entry.action),
          h('td', {}, tag(entry.outcome, entry.outcome === 'SUCCESS' ? 'ok' : (entry.outcome === 'DENIED' ? 'warn' : 'err'))),
          h('td', { class: 'muted' }, entry.detail ?? '—'))))))
      : empty('list', '暂无审计记录', '开启登录后，登录、配置修改与越权拒绝会自动记录于此。')));

  el.append(h('div', { class: 'stack' }, usersCard, logsCard));
}
