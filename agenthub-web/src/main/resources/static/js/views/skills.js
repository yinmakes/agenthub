/* 技能：列表、详情工作台（含 queries/ 在线编辑与删草稿/删版本）与新建抽屉。 */
import { api } from '../api.js';
import {
  h, icon, tag, visibilityTag, relativeTime, absoluteTime, drawer, confirmDialog, field, input, select, textarea, toast, empty, notFound,
  alert, loading, copyText,
} from '../ui.js';

const NAME_PATTERN = '[a-z0-9]+(-[a-z0-9]+)*';
const NEW_SKILL = name => `---\nname: ${name}\ndescription: 描述这个技能要完成什么任务。\n---\n\n# 执行步骤\n\n1. \n`;
const SKILL_MD = 'SKILL.md';
const QUERIES_YAML_TEMPLATE = `queries:
  sample_query:
    description: 示例查询说明
    params:
      keyword:
        description: 查询关键字
        pattern: "[\\\\p{L}\\\\p{N}_-]{1,64}"
        type: text
`;
const SQL_TEMPLATE = `SELECT 1 AS ok
WHERE '1' = :keyword
`;
const PYTHON_TEMPLATE = `#!/usr/bin/env python3
"""技能脚本示例：在智能体启用 Docker 容器沙箱后，可通过 execute 工具运行。"""
import sys


def main() -> None:
    args = sys.argv[1:]
    print("Hello from AgentHub Docker Sandbox", args)


if __name__ == "__main__":
    main()
`;

function descriptionOf(markdown) {
  const match = /^---\n([\s\S]*?)\n---/.exec(markdown ?? '');
  const line = match && /^description:\s*(.+)$/m.exec(match[1]);
  return line ? line[1].trim().replace(/^["']|["']$/g, '') : '';
}
const queryCount = pack => Object.keys(pack?.resources ?? {}).filter(path => path.endsWith('.sql')).length;

function decodeResource(raw) {
  if (raw === null || raw === undefined) return { text: '', binary: false, size: 0 };
  let bytes;
  if (typeof raw === 'string') {
    const bin = atob(raw);
    bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i += 1) bytes[i] = bin.charCodeAt(i);
  } else if (Array.isArray(raw)) {
    bytes = new Uint8Array(raw);
  } else {
    return { text: String(raw), binary: false, size: 0 };
  }
  for (let i = 0; i < Math.min(bytes.length, 4096); i += 1) {
    if (bytes[i] === 0) return { text: '', binary: true, size: bytes.length };
  }
  return { text: new TextDecoder('utf-8', { fatal: false }).decode(bytes), binary: false, size: bytes.length };
}

function openCreate(ctx) {
  const blankName = input('blankName', { placeholder: 'report-review', maxlength: 64, pattern: NAME_PATTERN, title: '小写字母、数字和单连字符' });
  const aiName = input('aiName', { placeholder: 'report-review', maxlength: 64, pattern: NAME_PATTERN });
  const aiRequest = textarea('request', '', { rows: 5, maxlength: 3000, placeholder: '例如：核对指定采油站的日产量，数据缺失时明确说明缺失项' });
  const zipFile = h('input', { type: 'file', name: 'file', accept: '.zip' });
  const aiHint = ctx.data.mode === 'DEMO'
    ? '当前未配置模型，将按内置模板生成草稿。'
    : `由 ${ctx.data.model} 根据“技能目标”生成 SKILL.md 草稿，生成后可继续编辑。`;

  const panels = {
    blank: h('div', { class: 'form' },
      field('技能名称', blankName, { hint: '创建后进入编辑器，补齐技能说明与执行步骤。' })),
    ai: h('div', { class: 'form' },
      field('技能名称', aiName),
      field('技能目标', aiRequest, { hint: aiHint })),
    zip: h('div', { class: 'form' },
      field('技能包 ZIP', zipFile, { hint: 'ZIP 根目录需包含 SKILL.md；可附带 queries/ 等资源文件。' })),
  };
  const authEnabled = ctx.authEnabled();
  const visWrap = select('visibility', [
    ['PRIVATE', '私有（仅自己与管理员可见）'],
    ['SHARED', '团队共享（所有成员可读）'],
  ], authEnabled ? 'PRIVATE' : 'SHARED', { required: false });
  const labels = { blank: ['空白技能', '创建草稿'], ai: ['AI 生成', ctx.data.mode === 'DEMO' ? '从模板生成' : '生成草稿'], zip: ['导入 ZIP', '导入'] };
  let mode = 'blank';
  const tabs = h('div', { class: 'tabs', role: 'tablist' });
  const layer = drawer({
    title: '新建技能',
    description: '技能以草稿形式创建，编辑完成后发布版本。',
    submitText: labels.blank[1],
    content: h('div', { class: 'form' }, tabs, panels.blank, panels.ai, panels.zip,
      authEnabled ? field('可见范围', visWrap, { hint: '发布后的版本会同步继承此可见范围。' }) : null),
    onSubmit: async form => {
      const visibility = authEnabled ? (form.get('visibility') || 'PRIVATE') : undefined;
      let draft;
      if (mode === 'blank') {
        const name = form.get('blankName').trim();
        if (!name) throw new Error('请填写技能名称');
        draft = await api('/skills', { method: 'POST', body: { markdown: NEW_SKILL(name), ...(authEnabled ? { visibility } : {}) } });
      } else if (mode === 'ai') {
        if (!form.get('aiName').trim()) throw new Error('请填写技能名称');
        if (!form.get('request').trim()) throw new Error('请填写技能目标');
        layer.setBusy('正在生成，通常需要几十秒…');
        draft = await api('/skills/generate', { method: 'POST', body: { name: form.get('aiName').trim(), request: form.get('request').trim(), ...(authEnabled ? { visibility } : {}) } });
      } else {
        const file = form.get('file');
        if (!file || !file.name) throw new Error('请选择 ZIP 文件');
        if (authEnabled) form.set('visibility', visibility);
        draft = await api('/skills/import', { method: 'POST', body: form });
      }
      await ctx.load();
      ctx.navigate('/skills/' + encodeURIComponent(draft.name));
      toast('技能草稿已创建');
    },
  });
  function show(next) {
    mode = next;
    for (const [key, panel] of Object.entries(panels)) {
      panel.hidden = key !== next;
      panel.querySelectorAll('input, textarea').forEach(control => { control.required = key === next; });
    }
    for (const tab of tabs.children) tab.setAttribute('aria-selected', tab.dataset.mode === next ? 'true' : 'false');
    layer.setSubmitText(labels[next][1]);
  }
  for (const [key, [label]] of Object.entries(labels)) {
    tabs.append(h('button', { type: 'button', role: 'tab', dataset: { mode: key }, onclick: () => show(key) },
      icon(key === 'ai' ? 'sparkles' : key === 'zip' ? 'upload' : 'file'), label));
  }
  show('blank');
}

function openNewFileDrawer(existingPaths, onCreate) {
  const kind = select('kind', [
    ['sql', '查询 SQL（queries/<name>.sql）'],
    ['manifest', '查询清单（queries/queries.yaml）'],
    ['python', 'Python 脚本（scripts/<name>.py）'],
    ['custom', '自定义文本文件'],
  ], 'sql');
  const pathInput = input('path', { value: 'queries/sample_query.sql', maxlength: 200, placeholder: 'queries/by_station.sql' });
  const kindSelect = kind.querySelector('select');
  kindSelect.addEventListener('change', () => {
    if (kindSelect.value === 'manifest') {
      pathInput.value = 'queries/queries.yaml';
      pathInput.readOnly = true;
    } else if (kindSelect.value === 'sql') {
      pathInput.readOnly = false;
      if (pathInput.value === 'queries/queries.yaml' || pathInput.value.startsWith('scripts/')) {
        pathInput.value = 'queries/sample_query.sql';
      }
    } else if (kindSelect.value === 'python') {
      pathInput.readOnly = false;
      if (!pathInput.value.startsWith('scripts/') || !pathInput.value.endsWith('.py')) {
        pathInput.value = 'scripts/main.py';
      }
    } else {
      pathInput.readOnly = false;
      pathInput.value = '';
    }
  });

  drawer({
    title: '新建附带文件',
    description: '文件会暂存在当前草稿编辑器中，点击「保存草稿」后统一校验并落库。',
    submitText: '创建文件',
    content: h('div', { class: 'form' },
      field('文件类型', kind),
      field('相对路径', pathInput, { hint: '例如 queries/queries.yaml、queries/report_by_name.sql 或 scripts/main.py。' })),
    async onSubmit(form) {
      const path = form.get('path').trim();
      if (!path) throw new Error('请填写文件路径');
      if (path.toLowerCase() === SKILL_MD.toLowerCase()) throw new Error('SKILL.md 已存在');
      if (existingPaths.has(path)) throw new Error('该文件已存在');
      const content = path === 'queries/queries.yaml'
        ? QUERIES_YAML_TEMPLATE
        : (path.endsWith('.sql') ? SQL_TEMPLATE : (path.endsWith('.py') ? PYTHON_TEMPLATE : ''));
      onCreate(path, content);
    },
  });
}

export function SkillsList(el, ctx) {
  if (ctx.can('build')) {
    ctx.setActions(h('button', { class: 'btn primary', onclick: () => openCreate(ctx) }, icon('plus'), '新建技能'));
  }

  const state = { query: '' };
  const search = h('input', {
    class: 'input', type: 'search', placeholder: '搜索技能', 'aria-label': '搜索技能',
    oninput: () => { state.query = search.value; paint(); },
  });
  const cardBody = h('div', { class: 'card-body flush' });
  el.append(h('div', { class: 'toolbar' }, h('div', { class: 'toolbar-group' }, h('div', { class: 'search' }, icon('search'), search))),
    h('section', { class: 'card' }, cardBody));

  function paint() {
    const { drafts, releases } = ctx.data;
    const latest = name => releases.filter(release => release.name === name)
      .sort((a, b) => b.publishedAt.localeCompare(a.publishedAt))[0];
    const names = [...new Set([...drafts.map(draft => draft.name), ...releases.map(release => release.name)])].sort();
    const query = state.query.trim().toLowerCase();
    const rows = names.map(name => ({ name, draft: drafts.find(draft => draft.name === name), release: latest(name) }))
      .filter(row => {
        const description = row.draft ? (row.draft.description ?? descriptionOf(row.draft.pack?.markdown)) : row.release?.description ?? '';
        return !query || row.name.includes(query) || description.toLowerCase().includes(query);
      });

    if (!names.length) {
      cardBody.replaceChildren(empty('skills', '还没有技能', '技能包用 SKILL.md 描述任务步骤，可附带查询定义；发布后可绑定到智能体。',
        ctx.can('build') ? h('button', { class: 'btn primary', onclick: () => openCreate(ctx) }, icon('plus'), '新建技能') : null));
      return;
    }
    const table = h('table', { class: 'table skill-table' },
      h('thead', {}, h('tr', {}, h('th', {}, '技能'), h('th', {}, '状态'), h('th', { class: 'num' }, '查询'), h('th', {}, '最近发布'))),
      h('tbody', {}, rows.map(row => {
        const description = row.draft ? (row.draft.description ?? descriptionOf(row.draft.pack?.markdown)) : row.release?.description ?? '';
        const queries = row.draft ? (row.draft.queries ?? queryCount(row.draft.pack)) : row.release?.queries ?? 0;
        const meta = row.draft ?? row.release;
        return h('tr', {},
          h('td', {},
            h('div', { class: 'item-title' },
              h('a', { class: 'cell-main truncate', href: '#/skills/' + encodeURIComponent(row.name), title: row.name }, row.name),
              ctx.authEnabled() && meta ? visibilityTag(meta.visibility) : null),
            (description || ctx.authEnabled()) && h('div', { class: 'cell-sub truncate', title: description },
              (ctx.authEnabled() && meta ? `${ctx.ownerLabel(meta.ownerId)} · ` : '') + (description || '—'))),
          h('td', {}, h('div', { class: 'item-title' },
            row.release ? tag(`已发布 ${ctx.data.releases.filter(release => release.name === row.name).length} 个版本`, 'accent') : tag('尚未发布', 'neutral'),
            row.draft && tag('草稿', 'neutral'))),
          h('td', { class: 'num muted' }, String(queries)),
          h('td', {}, row.release
            ? h('span', { class: 'cell-time', title: absoluteTime(row.release.publishedAt) }, relativeTime(row.release.publishedAt))
            : h('span', { class: 'muted' }, '尚未发布')));
      })));
    cardBody.replaceChildren(h('div', { class: 'table-wrap' }, table));
  }
  paint();
}

export async function SkillDetail(el, ctx, [name]) {
  const hasDraft = ctx.data.drafts.some(item => item.name === name);
  const releases = ctx.data.releases.filter(item => item.name === name)
    .sort((a, b) => b.publishedAt.localeCompare(a.publishedAt));
  if (!hasDraft && !releases.length) { el.append(notFound('这个技能', '#/skills', '技能列表')); return; }

  let draft = null;
  if (hasDraft) {
    try { draft = await api('/skills/' + encodeURIComponent(name)); }
    catch { draft = null; }
  }
  if (!draft && !releases.length) { el.append(notFound('这个技能', '#/skills', '技能列表')); return; }
  ctx.setTitle('技能详情', name);

  let view = draft ? { type: 'draft' } : { type: 'release', id: releases[0].id, pack: null };
  let currentFile = SKILL_MD;
  let baseline = draft?.pack.markdown ?? '';
  let draftText = baseline;
  let baselineVis = draft?.visibility ?? 'SHARED';
  let draftVis = baselineVis;
  const baselineFiles = new Map();
  const draftFiles = new Map();
  const binaryFiles = new Set();
  const binarySizes = new Map();
  const removedFiles = new Set();
  const releasePacks = new Map();
  const canManageDraft = Boolean(draft && ctx.canManage(draft));
  const authEnabled = ctx.authEnabled();
  const visWrap = select('skillVisibility', [
    ['PRIVATE', '私有'],
    ['SHARED', '团队共享'],
  ], draftVis, { required: false });
  const visSelect = visWrap.querySelector('select');
  visSelect.addEventListener('change', () => {
    draftVis = visSelect.value;
    paintStatus();
  });

  function loadDraftIntoEditor(nextDraft) {
    draft = nextDraft;
    baseline = nextDraft?.pack.markdown ?? '';
    draftText = baseline;
    baselineVis = nextDraft?.visibility ?? 'SHARED';
    draftVis = baselineVis;
    visSelect.value = draftVis;
    baselineFiles.clear();
    draftFiles.clear();
    binaryFiles.clear();
    binarySizes.clear();
    removedFiles.clear();
    for (const [path, raw] of Object.entries(nextDraft?.pack.resources ?? {})) {
      const decoded = decodeResource(raw);
      if (decoded.binary) {
        binaryFiles.add(path);
        binarySizes.set(path, decoded.size);
      } else {
        baselineFiles.set(path, decoded.text);
        draftFiles.set(path, decoded.text);
      }
    }
  }
  if (draft) loadDraftIntoEditor(draft);

  if (!draft && releases.length) {
    const firstPack = (await api('/releases/' + releases[0].id)).pack;
    releasePacks.set(releases[0].id, firstPack);
    view.pack = firstPack;
  }

  function isDirty() {
    if (!draft) return false;
    if (draftText !== baseline) return true;
    if (draftVis !== baselineVis) return true;
    if (removedFiles.size > 0) return true;
    if (draftFiles.size !== baselineFiles.size) return true;
    for (const [path, text] of draftFiles.entries()) {
      if (!baselineFiles.has(path) || baselineFiles.get(path) !== text) return true;
    }
    return false;
  }

  const statusRow = h('div', { class: 'item-title' });
  const detailActions = h('div', { class: 'detail-actions' });
  const fileNav = h('nav', { class: 'files', 'aria-label': '技能文件' });
  const editorBar = h('div', { class: 'editor-bar' });
  const editorPane = h('div', {});
  const versions = h('div', { class: 'versions' });
  const editor = h('section', { class: 'card editor' }, editorBar, editorPane);

  el.append(h('div', { class: 'detail' },
    h('a', { class: 'back', href: '#/skills' }, icon('chevronLeft'), '技能'),
    h('div', { class: 'detail-title-row' },
      h('div', {}, statusRow, h('h2', { class: 'detail-title mono' }, name)),
      detailActions),
    h('div', { class: 'workbench' },
      h('nav', { class: 'card' }, h('div', { class: 'files-title' }, '文件'), fileNav),
      editor,
      h('aside', { class: 'card' }, h('div', { class: 'files-title' }, '发布版本'), versions))));

  const pack = () => view.type === 'release' ? view.pack : draft?.pack;

  function draftResourcePaths() {
    const paths = new Set([...draftFiles.keys(), ...binaryFiles]);
    for (const path of removedFiles) paths.delete(path);
    return [...paths].sort();
  }

  function paintStatus() {
    const dirty = isDirty();
    statusRow.replaceChildren(...[
      draft ? tag('草稿', 'neutral') : tag('仅发布版本', 'neutral'),
      releases.length ? tag(`已发布 ${releases.length} 个版本`, 'accent') : tag('尚未发布', 'neutral'),
      authEnabled && (draft || releases[0]) ? visibilityTag((draft || releases[0]).visibility) : null,
      authEnabled && (draft || releases[0]) ? h('span', { class: 'muted', style: { fontSize: '12px' } }, `归属：${ctx.ownerLabel((draft || releases[0]).ownerId)}`) : null,
      dirty && tag('有未保存的修改', 'warn')].filter(Boolean));
    detailActions.replaceChildren(...[
      authEnabled && canManageDraft && draft ? h('div', { style: { width: '116px' } }, visWrap) : null,
      h('button', {
        class: 'btn secondary', disabled: !ctx.data.agents.length, title: ctx.data.agents.length ? '' : '请先创建智能体',
        onclick: () => {
          const hasScript = draft
            ? draftResourcePaths().some(p => p.endsWith('.py') || p.endsWith('.sh'))
            : Object.keys(pack()?.resources ?? {}).some(p => p.endsWith('.py') || p.endsWith('.sh'));
          const preferredAgent = (hasScript ? ctx.data.agents.find(a => a.sandboxEnabled) : null) ?? ctx.data.agents[0];
          ctx.openRunDrawer(draft && ctx.can('build')
            ? { draftName: name, agentId: preferredAgent?.id }
            : { agentId: preferredAgent?.id });
        },
      }, icon('play'), draft && ctx.can('build') ? '试运行草稿' : '运行'),
      draft && canManageDraft && h('button', {
        class: 'btn secondary', disabled: !dirty, title: dirty ? '' : '没有需要保存的修改',
        onclick: async event => {
          const button = event.currentTarget;
          button.disabled = true;
          try {
            const saved = await api('/skills/' + encodeURIComponent(name), {
              method: 'PUT',
              body: {
                markdown: draftText,
                files: Object.fromEntries(draftFiles),
                removeFiles: [...removedFiles],
                ...(authEnabled ? { visibility: draftVis } : {}),
              },
            });
            loadDraftIntoEditor(saved);
            await ctx.load();
            paintStatus(); paintFiles(); paintEditor();
            toast('草稿已保存');
          } catch (failure) { toast(failure.message, 'error'); button.disabled = false; }
        },
      }, icon('save'), '保存草稿'),
      draft && canManageDraft && h('button', {
        class: 'btn primary', disabled: dirty,
        title: dirty ? '请先保存修改' : '把当前草稿发布为新版本',
        onclick: async () => {
          if (!(await confirmDialog({ title: '发布新版本', message: `将「${name}」的当前草稿发布为新版本。已绑定旧版本的智能体不受影响，可随后切换。`, confirmText: '发布' }))) return;
          try {
            await api('/skills/' + encodeURIComponent(name) + '/publish', { method: 'POST' });
            await ctx.load();
            ctx.rerender();
            toast('已发布新版本，可在智能体中绑定');
          } catch (failure) { toast(failure.message, 'error'); }
        },
      }, icon('publish'), '发布版本'),
      draft && canManageDraft && h('button', {
        class: 'btn ghost', title: '删除草稿（不影响已发布版本）',
        onclick: async () => {
          if (!(await confirmDialog({ title: '删除草稿', message: `确认删除「${name}」的草稿？已发布版本不受影响。`, confirmText: '删除', danger: true }))) return;
          try {
            await api('/skills/' + encodeURIComponent(name), { method: 'DELETE' });
            await ctx.load();
            toast('草稿已删除');
            if (releases.length) ctx.rerender(); else ctx.navigate('/skills');
          } catch (failure) { toast(failure.message, 'error'); }
        },
      }, icon('trash', 14), '删除草稿')].filter(Boolean));
  }

  function paintFiles() {
    const resources = view.type === 'draft' && draft
      ? draftResourcePaths()
      : Object.keys(pack()?.resources ?? {}).sort();
    if (currentFile !== SKILL_MD && !resources.includes(currentFile)) currentFile = SKILL_MD;
    const button = (path, glyph) => h('button', {
      class: 'file', type: 'button', 'aria-current': path === currentFile ? 'true' : 'false',
      onclick: () => { currentFile = path; paintFiles(); paintEditor(); },
    }, icon(glyph, 15), h('span', { class: 'file-name', title: path }, path.replace(/^queries\//, '')));
    fileNav.replaceChildren(button(SKILL_MD, 'fileText'));
    if (resources.length) {
      fileNav.append(h('div', { class: 'files-title' }, '附带文件'));
      for (const path of resources) fileNav.append(button(path, path.endsWith('.sql') ? 'database' : 'file'));
    }
    if (canManageDraft && view.type === 'draft' && draft) {
      fileNav.append(h('div', { style: { padding: '8px 6px 2px' } },
        h('button', {
          class: 'btn sm secondary', type: 'button', style: { width: '100%', justifyContent: 'center' },
          onclick: () => openNewFileDrawer(new Set([SKILL_MD, ...draftResourcePaths()]), (path, content) => {
            removedFiles.delete(path);
            draftFiles.set(path, content);
            currentFile = path;
            paintStatus(); paintFiles(); paintEditor();
          }),
        }, icon('plus', 13), '新建文件')));
    }
  }

  function paintEditor() {
    const current = pack();
    const isDraft = view.type === 'draft' && !!draft;
    const isSkillMd = currentFile === SKILL_MD;
    const isBinary = isDraft ? binaryFiles.has(currentFile) : (!isSkillMd && decodeResource(current.resources[currentFile]).binary);
    const editable = canManageDraft && isDraft && !isBinary;
    const content = isSkillMd
      ? (isDraft ? draftText : current.markdown)
      : (isDraft ? (draftFiles.get(currentFile) ?? '') : decodeResource(current.resources[currentFile]).text);

    editorBar.replaceChildren(...[
      h('span', { class: 'path' }, view.type === 'release' ? `${currentFile} @ ${view.id.slice(0, 8)}` : currentFile),
      tag(editable ? '可编辑' : '只读', editable ? 'accent' : 'neutral'),
      editable && !isSkillMd && h('button', {
        class: 'btn sm ghost', type: 'button',
        onclick: async () => {
          if (!(await confirmDialog({ title: '移除附带文件', message: `从当前草稿移除「${currentFile}」？保存草稿后生效。`, confirmText: '移除', danger: true }))) return;
          draftFiles.delete(currentFile);
          binaryFiles.delete(currentFile);
          if (baselineFiles.has(currentFile)) removedFiles.add(currentFile);
          currentFile = SKILL_MD;
          paintStatus(); paintFiles(); paintEditor();
        },
      }, icon('trash', 13), '移除文件'),
      view.type === 'release' && draft && h('button', { class: 'btn sm secondary', type: 'button', onclick: () => { view = { type: 'draft' }; currentFile = SKILL_MD; paintFiles(); paintEditor(); paintVersions(); } }, '返回草稿')].filter(Boolean));

    editorPane.replaceChildren();
    if (view.type === 'release') editorPane.append(alert('info', '正在查看已发布版本的内容，修改请回到草稿。'));
    if (isBinary) {
      const size = isDraft ? (binarySizes.get(currentFile) ?? 0) : decodeResource(current.resources[currentFile]).size;
      editorPane.append(h('div', { class: 'trace-empty' }, `二进制文件（${size} 字节），暂不支持文本预览。`));
      return;
    }
    if (editable) {
      const area = h('textarea', { class: 'code', spellcheck: 'false', 'aria-label': `编辑 ${currentFile}` }, content);
      area.addEventListener('input', () => {
        if (isSkillMd) draftText = area.value;
        else draftFiles.set(currentFile, area.value);
        paintStatus();
      });
      area.addEventListener('keydown', event => {
        if (event.key === 'Tab') {
          event.preventDefault();
          area.setRangeText('  ', area.selectionStart, area.selectionEnd, 'end');
          area.dispatchEvent(new Event('input'));
        }
      });
      editorPane.append(area);
    } else {
      editorPane.append(h('pre', { class: 'code' }, content));
    }
  }

  function paintVersions() {
    if (!releases.length) {
      versions.replaceChildren(h('div', { class: 'trace-empty' }, '还没有发布版本'));
      return;
    }
    versions.replaceChildren(...releases.map(release => {
      const viewing = view.type === 'release' && view.id === release.id;
      return h('div', { class: 'version', 'aria-current': viewing ? 'true' : 'false' },
        h('div', { class: 'version-top' },
          h('span', { class: 'version-id' }, release.id.slice(0, 8),
            h('button', { class: 'btn ghost', type: 'button', style: { width: '22px', height: '22px', padding: '0', marginLeft: '4px' }, 'aria-label': '复制版本标识', title: '复制版本标识', onclick: () => copyText(release.id, '版本标识已复制') }, icon('copy', 12))),
          h('div', { style: { display: 'flex', gap: '4px', alignItems: 'center' } },
            viewing ? tag('查看中', 'accent') : h('button', {
              class: 'btn sm ghost', type: 'button',
              onclick: async event => {
                const button = event.currentTarget;
                button.disabled = true;
                editorPane.replaceChildren(loading('正在加载版本…'));
                try {
                  if (!releasePacks.has(release.id)) releasePacks.set(release.id, (await api('/releases/' + release.id)).pack);
                  view = { type: 'release', id: release.id, pack: releasePacks.get(release.id) };
                  currentFile = SKILL_MD;
                  paintFiles(); paintEditor(); paintVersions();
                } catch (failure) {
                  toast(failure.message, 'error');
                  button.disabled = false;
                  paintEditor();
                }
              },
            }, '查看'),
            ctx.canManage(release) && h('button', {
              class: 'btn sm ghost', type: 'button', title: '删除版本',
              onclick: async () => {
                if (!(await confirmDialog({ title: '删除发布版本', message: `确认删除版本 ${release.id.slice(0, 8)}？仍被智能体引用时会被拒绝。`, confirmText: '删除', danger: true }))) return;
                try {
                  await api('/releases/' + encodeURIComponent(release.id), { method: 'DELETE' });
                  await ctx.load();
                  toast('版本已删除');
                  ctx.rerender();
                } catch (failure) { toast(failure.message, 'error'); }
              },
            }, '删除'))),
        h('div', { class: 'version-time', title: absoluteTime(release.publishedAt) }, '发布于 ', relativeTime(release.publishedAt)),
        h('div', { class: 'item-desc' }, release.queries ? `${release.queries} 个查询定义` : '无附带查询'));
    }));
  }

  paintStatus(); paintFiles(); paintEditor(); paintVersions();
}
