/* 通用界面基座：元素构建、图标、徽标、抽屉、对话框、提示、Markdown。 */
import { renderChart } from './chart.js';

let sequence = 0;

export function h(tag, props, ...children) {
  const el = document.createElement(tag);
  if (props) {
    for (const [key, value] of Object.entries(props)) {
      if (value === null || value === undefined || value === false) continue;
      switch (key) {
        case 'class': el.className = value; break;
        case 'text': el.textContent = value; break;
        case 'dataset': Object.assign(el.dataset, value); break;
        case 'style': Object.assign(el.style, value); break;
        case 'value': break;
        default:
          if (key.startsWith('on') && typeof value === 'function') el.addEventListener(key.slice(2).toLowerCase(), value);
          else if (key in el && typeof value !== 'string') el[key] = value;
          else el.setAttribute(key, value === true ? '' : value);
      }
    }
  }
  append(el, children);
  if (props && props.value !== undefined && props.value !== null) el.value = props.value;
  return el;
}

function append(el, children) {
  for (const child of children.flat(Infinity)) {
    if (child === null || child === undefined || child === false) continue;
    el.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
}

/* ---------- 图标 ---------- */
const PATHS = {
  runs: '<path d="M13 2 3 14h7l-1 8 10-12h-7l1-8z"/>',
  skills: '<path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20"/><path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2z"/>',
  agents: '<rect x="4" y="7" width="16" height="12" rx="3"/><path d="M12 3v4M9 13h.01M15 13h.01M9 16h6"/>',
  plug: '<path d="M9 7V3M15 7V3M7 7h10v4a5 5 0 0 1-10 0V7zM12 16v5"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  search: '<circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/>',
  chevronLeft: '<path d="m15 18-6-6 6-6"/>',
  chevronRight: '<path d="m9 18 6-6-6-6"/>',
  check: '<path d="M20 6 9 17l-5-5"/>',
  x: '<path d="M18 6 6 18M6 6l12 12"/>',
  alert: '<circle cx="12" cy="12" r="9"/><path d="M12 8v4M12 16h.01"/>',
  info: '<circle cx="12" cy="12" r="9"/><path d="M12 16v-4M12 8h.01"/>',
  copy: '<rect x="9" y="9" width="12" height="12" rx="2"/><path d="M5 15V5a2 2 0 0 1 2-2h10"/>',
  upload: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4M17 8l-5-5-5 5M12 3v12"/>',
  sparkles: '<path d="m12 3 1.8 4.6 4.2 1.8-4.2 1.8L12 16l-1.8-4.8L6 9.4l4.2-1.8L12 3z"/><path d="m19 15 .7 1.8 1.8.7-1.8.7L19 20l-.7-1.8-1.8-.7 1.8-.7L19 15z"/>',
  refresh: '<path d="M21 12a9 9 0 1 1-3-6.7"/><path d="M21 3v6h-6"/>',
  play: '<path d="M6 4l14 8-14 8V4z"/>',
  database: '<ellipse cx="12" cy="5" rx="8" ry="3"/><path d="M4 5v14c0 1.7 3.6 3 8 3s8-1.3 8-3V5M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/>',
  globe: '<circle cx="12" cy="12" r="9"/><path d="M3 12h18M12 3a14 14 0 0 1 0 18M12 3a14 14 0 0 0 0 18"/>',
  link: '<path d="M10 13a5 5 0 0 0 7 0l3-3a5 5 0 0 0-7-7l-1 1"/><path d="M14 11a5 5 0 0 0-7 0l-3 3a5 5 0 0 0 7 7l1-1"/>',
  file: '<path d="M14 2H7a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V7z"/><path d="M14 2v5h5"/>',
  fileText: '<path d="M14 2H7a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V7z"/><path d="M14 2v5h5M9 13h6M9 17h6"/>',
  inbox: '<path d="M22 12h-6l-2 3h-4l-2-3H2"/><path d="M5.5 5.5 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.5-6.5A2 2 0 0 0 16.8 4H7.2a2 2 0 0 0-1.7 1.5z"/>',
  save: '<path d="M19 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11l5 5v11a2 2 0 0 1-2 2z"/><path d="M17 21v-8H7v8M7 3v5h8"/>',
  publish: '<path d="M4 12h16M12 4v16"/>',
  clock: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>',
  list: '<path d="M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01"/>',
  loading: '<path d="M12 3v3M12 18v3M3 12h3M18 12h3M5.6 5.6l2.1 2.1M16.3 16.3l2.1 2.1M5.6 18.4l2.1-2.1M16.3 7.7l2.1-2.1"/>',
  evals: '<path d="M9 11l3 3L22 4"/><path d="M21 12v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11"/>',
  shield: '<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/>',
  trash: '<path d="M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6"/>',
  stop: '<rect x="6" y="6" width="12" height="12" rx="2"/>',
  chat: '<path d="M21 15a2 2 0 0 1-2 2H8l-4 4V5a2 2 0 0 1 2-2h13a2 2 0 0 1 2 2z"/>',
  send: '<path d="M22 2 11 13M22 2l-7 20-4-9-9-4 20-7z"/>',
  panelLeft: '<rect x="3" y="3" width="18" height="18" rx="2"/><path d="M9 3v18"/>',
  key: '<circle cx="7.5" cy="15.5" r="4.5"/><path d="m21 2-9.6 9.6M15.5 7.5l3 3"/>',
};

export function icon(name, size = 16) {
  const span = document.createElement('span');
  span.className = 'icon';
  span.setAttribute('aria-hidden', 'true');
  const path = PATHS[name] ?? PATHS.info;
  span.innerHTML = `<svg viewBox="0 0 24 24" width="${size}" height="${size}" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">${path}</svg>`;
  return span;
}

/* ---------- 状态与标签 ---------- */
const STATUS = {
  SUCCEEDED: ['ok', '已完成'], SUCCESS: ['ok', '成功'], COMPLETED: ['ok', '已完成'],
  FAILED: ['err', '失败'], ERROR: ['err', '失败'],
  RUNNING: ['info', '运行中', 'live'], QUEUED: ['neutral', '排队中'], PENDING: ['neutral', '待运行'],
  INTERRUPTED: ['warn', '已中断'], CANCELLED: ['warn', '已取消'], DENIED: ['warn', '已拒绝'], RETURNED: ['neutral', '已返回'],
  REGRESSED: ['err', '回归'], FIXED: ['ok', '修复'], STILL_PASS: ['ok', '稳定通过'], STILL_FAIL: ['warn', '持续失败'], NEW: ['info', '新增'],
};
const ACTIVE = new Set(['RUNNING', 'QUEUED']);
export const isActive = status => ACTIVE.has(status);

export function statusText(status) { return (STATUS[status] ?? [])[1] ?? status; }
export function statusTone(status) { return (STATUS[status] ?? ['neutral'])[0]; }
export function badge(status, label) {
  const [tone, text, live] = STATUS[status] ?? ['neutral', status];
  return h('span', { class: 'badge' + (live ? ' live' : ''), 'data-tone': tone }, label ?? text);
}
export function tag(text, tone = 'neutral') { return h('span', { class: 'badge', 'data-tone': tone }, text); }

const KIND = { JDBC: ['数据库', 'database'], HTTP: ['HTTP', 'globe'], MCP: ['MCP', 'link'] };
export function kindTag(kind) {
  const [label, glyph] = KIND[kind] ?? [kind, 'plug'];
  return h('span', { class: 'kind', 'data-kind': kind }, icon(glyph, 13), label);
}
export const kindLabel = kind => KIND[kind]?.[0] ?? kind;

const VISIBILITY = {
  PRIVATE: ['私有', 'neutral'],
  SHARED: ['团队共享', 'ok'],
  RESTRICTED: ['指定授权', 'info'],
};
export function visibilityTag(visibility) {
  const key = (visibility || 'SHARED').toUpperCase();
  const [label, tone] = VISIBILITY[key] ?? [key, 'neutral'];
  return tag(label, tone);
}

/* ---------- 时间 ---------- */
export function relativeTime(iso) {
  if (!iso) return '';
  const time = new Date(iso).getTime();
  if (Number.isNaN(time)) return iso;
  const minutes = Math.round((Date.now() - time) / 60000);
  if (minutes < 1) return '刚刚';
  if (minutes < 60) return `${minutes} 分钟前`;
  if (minutes < 60 * 24) return `${Math.round(minutes / 60)} 小时前`;
  return absoluteTime(iso, { year: false });
}
export function absoluteTime(iso, { year = true } = {}) {
  if (!iso) return '';
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return iso;
  return date.toLocaleString('zh-CN', {
    month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
    ...(year ? { year: 'numeric' } : {}),
  });
}

export function formatDuration(ms) {
  if (ms === null || ms === undefined || Number.isNaN(Number(ms))) return '—';
  const n = Number(ms);
  if (n < 1000) return `${Math.round(n)} ms`;
  if (n < 60000) return `${(n / 1000).toFixed(n < 10000 ? 2 : 1)} s`;
  const m = Math.floor(n / 60000);
  const s = ((n % 60000) / 1000).toFixed(0);
  return `${m}m ${s}s`;
}

export function formatTokens(n) {
  if (n === null || n === undefined || Number.isNaN(Number(n))) return '—';
  return Number(n).toLocaleString('zh-CN');
}

/* ---------- 提示 ---------- */
export function toast(message, tone = 'success') {
  const item = h('div', { class: 'toast', 'data-tone': tone, role: tone === 'error' ? 'alert' : 'status' },
    icon(tone === 'error' ? 'alert' : 'check'),
    h('div', { class: 'toast-text' }, message),
    h('button', { class: 'btn ghost', type: 'button', 'aria-label': '关闭', onclick: () => item.remove() }, icon('x', 14)));
  document.getElementById('toasts').append(item);
  setTimeout(() => item.remove(), 4500);
}

export async function copyText(text, message = '已复制到剪贴板') {
  try { await navigator.clipboard.writeText(text); toast(message); }
  catch { toast('复制失败，请手动选择文本', 'error'); }
}

/* ---------- 覆盖层：抽屉与对话框 ---------- */
let openCloser = null;
export function closeOverlay() { openCloser?.(); }

export function drawer({ title, description, content, submitText = '确定', cancelText = '取消', busyText = '处理中…', size = 'default', hideFooter = false, onSubmit }) {
  closeOverlay();
  const trigger = document.activeElement;
  const error = h('div', { class: 'form-error', role: 'alert', hidden: true });
  // 提交按钮在 form 元素之外，用 form 属性建立关联，否则点击不会触发表单提交。
  const formId = 'drawer-form-' + (++sequence);
  const submit = h('button', { class: 'btn primary', type: 'submit', form: formId }, submitText);
  const form = h('form', { class: 'form', id: formId }, content, error);
  const scrim = h('div', { class: 'scrim' });
  const panel = h('aside', { class: `drawer drawer-${size}`, role: 'dialog', 'aria-modal': 'true', 'aria-labelledby': 'drawer-title' },
    h('div', { class: 'drawer-head' },
      h('div', {}, h('h2', { id: 'drawer-title' }, title), description && h('p', {}, description)),
      h('button', { class: 'btn ghost', type: 'button', 'aria-label': '关闭', onclick: () => close() }, icon('x'))),
    h('div', { class: 'drawer-body' }, form),
    hideFooter ? null : h('div', { class: 'drawer-foot' },
      h('button', { class: 'btn secondary', type: 'button', onclick: () => close() }, cancelText), submit));
  let busy = false;
  function close() {
    if (!panel.isConnected) return;
    scrim.remove(); panel.remove();
    document.removeEventListener('keydown', onKey);
    if (openCloser === close) openCloser = null;
    if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus();
  }
  function onKey(event) { if (event.key === 'Escape') { event.stopPropagation(); close(); } }
  scrim.addEventListener('click', () => close());
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (busy) return;
    busy = true; error.hidden = true;
    submit.disabled = true;
    submit.replaceChildren(h('span', { class: 'spinner', style: { borderTopColor: '#fff' } }), busyText);
    try { await onSubmit(new FormData(form), form); close(); }
    catch (failure) { error.replaceChildren(icon('alert'), failure.message); error.hidden = false; }
    finally { busy = false; submit.disabled = false; submit.textContent = submitText; }
  });
  document.getElementById('overlay-root').append(scrim, panel);
  document.addEventListener('keydown', onKey);
  openCloser = close;
  setTimeout(() => form.querySelector('input:not([type=hidden]):not([readonly]), select, textarea')?.focus(), 40);
  return {
    close, form,
    setSubmitText(text) { submit.textContent = text; },
    setBusy(text) { submit.replaceChildren(h('span', { class: 'spinner', style: { borderTopColor: '#fff' } }), text); },
  };
}

export function confirmDialog({ title, message, confirmText = '确认', danger = false }) {
  closeOverlay();
  return new Promise(resolve => {
    const done = value => {
      scrim.remove(); dialog.remove();
      document.removeEventListener('keydown', onKey);
      resolve(value);
    };
    const ok = h('button', { class: 'btn ' + (danger ? 'danger' : 'primary'), onclick: () => done(true) }, confirmText);
    const dialog = h('div', { class: 'dialog', role: 'alertdialog', 'aria-modal': 'true', 'aria-labelledby': 'dialog-title' },
      h('h2', { id: 'dialog-title' }, title),
      message && h('p', {}, message),
      h('div', { class: 'dialog-actions' },
        h('button', { class: 'btn secondary', onclick: () => done(false) }, '取消'), ok));
    const scrim = h('div', { class: 'scrim', onclick: () => done(false) });
    const onKey = event => {
      if (event.key === 'Escape') { event.stopPropagation(); done(false); }
      if (event.key === 'Enter') { event.preventDefault(); done(true); }
    };
    document.getElementById('overlay-root').append(scrim, dialog);
    document.addEventListener('keydown', onKey);
    ok.focus();
  });
}

/* ---------- 状态块 ---------- */
export function loading(text = '正在加载…') {
  return h('div', { class: 'loading' }, h('span', { class: 'spinner' }), text);
}
export function empty(glyph, title, description, action) {
  return h('div', { class: 'empty' },
    h('div', { class: 'empty-icon' }, icon(glyph, 22)),
    h('div', { class: 'empty-title' }, title),
    description && h('div', { class: 'empty-desc' }, description),
    action);
}
export function notFound(what, backHref, backLabel) {
  return h('div', { class: 'card' }, empty('search', `未找到${what}`, '记录可能已被删除，或者链接有误。',
    h('a', { class: 'btn secondary', href: backHref }, icon('chevronLeft'), `返回${backLabel}`)));
}
export function alert(tone, ...content) {
  return h('div', { class: 'alert', 'data-tone': tone, role: tone === 'err' ? 'alert' : 'status' },
    icon(tone === 'info' ? 'info' : 'alert'), h('div', {}, ...content));
}

/* ---------- 表单控件 ---------- */
export function field(label, control, { hint, optional, warn = false } = {}) {
  if (!control.id) control.id = 'field-' + (++sequence);
  const labelEl = h('label', { class: 'field-label', for: control.id },
    h('span', {}, label), optional && h('span', { class: 'opt' }, optional));
  const wrap = h('div', { class: 'field' }, labelEl, control);
  if (hint) wrap.append(h('div', { class: 'field-hint' + (warn ? ' warn' : '') }, hint));
  return wrap;
}
export function select(name, options, value, { required = true, disabled = false, id } = {}) {
  const el = h('select', { class: 'input', name, required, disabled, id },
    options.map(([optionValue, label]) => h('option', { value: optionValue }, label)));
  if (value !== undefined) el.value = value;
  return h('div', { class: 'select' }, el);
}
export function textarea(name, value = '', { rows = 4, maxlength, placeholder, required = true, id, oninput } = {}) {
  return h('textarea', { class: 'input', name, rows, maxlength, placeholder, required, id, oninput }, value);
}
export function input(name, { value = '', placeholder, required = true, maxlength, pattern, readonly = false, id, type = 'text', title, oninput } = {}) {
  return h('input', { class: 'input', name, value, placeholder, required, maxlength, pattern, id, type, title, oninput,
    ...(readonly ? { readOnly: true } : {}) });
}

/* ---------- Markdown ---------- */
const ENTITY = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' };
const escapeHtml = text => String(text).replace(/[&<>"]/g, ch => ENTITY[ch]);

function inline(source) {
  const codes = [];
  let text = source.replace(/`([^`]+)`/g, (_, code) => { codes.push(`<code>${code}</code>`); return `\x00${codes.length - 1}\x00`; });
  text = text.replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>');
  text = text.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
  text = text.replace(/(^|[\s(])\*([^*\s][^*\n]*)\*/g, '$1<em>$2</em>');
  return text.replace(/\x00(\d+)\x00/g, (_, index) => codes[index]);
}

export function markdown(text) {
  const lines = String(text ?? '').replace(/\r\n?/g, '\n').split('\n');
  const out = [];
  const charts = [];
  let paragraph = [];
  let index = 0;
  const flush = () => {
    if (!paragraph.length) return;
    out.push(`<p>${inline(paragraph.map(escapeHtml).join('<br>'))}</p>`);
    paragraph = [];
  };
  const row = line => line.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map(cell => cell.trim());
  while (index < lines.length) {
    const line = lines[index];
    const trimmed = line.trim();
    if (trimmed.startsWith('```')) {
      flush();
      const lang = trimmed.slice(3).trim().toLowerCase();
      const buffer = [];
      index++;
      while (index < lines.length && !lines[index].trim().startsWith('```')) buffer.push(lines[index++]);
      index++;
      if (lang === 'chart') {
        charts.push(buffer.join('\n'));
        out.push(`<div class="chart-slot" data-chart-index="${charts.length - 1}"></div>`);
      } else {
        out.push(`<pre><code>${escapeHtml(buffer.join('\n'))}</code></pre>`);
      }
      continue;
    }
    if (!trimmed) { flush(); index++; continue; }
    const heading = /^(#{1,6})\s+(.*)$/.exec(trimmed);
    if (heading) {
      flush();
      out.push(`<h${Math.min(heading[1].length + 1, 4)}>${inline(escapeHtml(heading[2]))}</h${Math.min(heading[1].length + 1, 4)}>`);
      index++;
      continue;
    }
    if (/^(-{3,}|\*{3,})$/.test(trimmed)) { flush(); out.push('<hr>'); index++; continue; }
    if (trimmed.startsWith('>')) {
      flush();
      const buffer = [];
      while (index < lines.length && lines[index].trim().startsWith('>')) buffer.push(lines[index++].trim().replace(/^>\s?/, ''));
      out.push(`<blockquote>${inline(escapeHtml(buffer.join(' ')))}</blockquote>`);
      continue;
    }
    const bullet = /^[-*+]\s+(.*)$/.exec(trimmed);
    const numbered = /^\d+[.)]\s+(.*)$/.exec(trimmed);
    if (bullet || numbered) {
      flush();
      const items = [];
      const pattern = bullet ? /^[-*+]\s+(.*)$/ : /^\d+[.)]\s+(.*)$/;
      while (index < lines.length) {
        const item = pattern.exec(lines[index].trim());
        if (!item) break;
        items.push(`<li>${inline(escapeHtml(item[1]))}</li>`);
        index++;
      }
      out.push(bullet ? `<ul>${items.join('')}</ul>` : `<ol>${items.join('')}</ol>`);
      continue;
    }
    if (trimmed.includes('|') && index + 1 < lines.length && /^\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?$/.test(lines[index + 1].trim())) {
      flush();
      const head = row(line);
      index += 2;
      const body = [];
      while (index < lines.length && lines[index].trim() && lines[index].trim().includes('|')) body.push(row(lines[index++]));
      out.push(`<table><thead><tr>${head.map(cell => `<th>${inline(escapeHtml(cell))}</th>`).join('')}</tr></thead>`
        + `<tbody>${body.map(cells => `<tr>${head.map((_, column) => `<td>${inline(escapeHtml(cells[column] ?? ''))}</td>`).join('')}</tr>`).join('')}</tbody></table>`);
      continue;
    }
    paragraph.push(line);
    index++;
  }
  flush();
  const el = document.createElement('div');
  el.className = 'md';
  el.innerHTML = out.join('\n');
  if (charts.length) {
    el.querySelectorAll('.chart-slot').forEach(slot => {
      const chartIndex = Number(slot.dataset.chartIndex);
      slot.replaceWith(renderChart(charts[chartIndex]));
    });
  }
  return el;
}
