/* 技能：列表、详情工作台与新建抽屉。 */
import { api } from '../api.js';
import {
  h, icon, tag, relativeTime, absoluteTime, drawer, confirmDialog, field, input, textarea, toast, empty, notFound,
  alert, loading, copyText,
} from '../ui.js';
import { openRunDrawer } from './runs.js';

const NAME_PATTERN = '[a-z0-9]+(-[a-z0-9]+)*';
const NEW_SKILL = name => `---\nname: ${name}\ndescription: 描述这个技能要完成什么任务。\n---\n\n# 执行步骤\n\n1. \n`;
const SKILL_MD = 'SKILL.md';

function descriptionOf(markdown) {
  const match = /^---\n([\s\S]*?)\n---/.exec(markdown ?? '');
  const line = match && /^description:\s*(.+)$/m.exec(match[1]);
  return line ? line[1].trim().replace(/^["']|["']$/g, '') : '';
}
const queryCount = pack => Object.keys(pack?.resources ?? {}).filter(path => path.endsWith('.sql')).length;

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
  const labels = { blank: ['空白技能', '创建草稿'], ai: ['AI 生成', ctx.data.mode === 'DEMO' ? '从模板生成' : '生成草稿'], zip: ['导入 ZIP', '导入'] };
  let mode = 'blank';
  const tabs = h('div', { class: 'tabs', role: 'tablist' });
  const layer = drawer({
    title: '新建技能',
    description: '技能以草稿形式创建，编辑完成后发布版本。',
    submitText: labels.blank[1],
    content: h('div', { class: 'form' }, tabs, panels.blank, panels.ai, panels.zip),
    onSubmit: async form => {
      let draft;
      if (mode === 'blank') {
        const name = form.get('blankName').trim();
        if (!name) throw new Error('请填写技能名称');
        draft = await api('/skills', { method: 'POST', body: { markdown: NEW_SKILL(name) } });
      } else if (mode === 'ai') {
        if (!form.get('aiName').trim()) throw new Error('请填写技能名称');
        if (!form.get('request').trim()) throw new Error('请填写技能目标');
        layer.setBusy('正在生成，通常需要几十秒…');
        draft = await api('/skills/generate', { method: 'POST', body: { name: form.get('aiName').trim(), request: form.get('request').trim() } });
      } else {
        const file = form.get('file');
        if (!file || !file.name) throw new Error('请选择 ZIP 文件');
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

export function SkillsList(el, ctx) {
  ctx.setActions(h('button', { class: 'btn primary', onclick: () => openCreate(ctx) }, icon('plus'), '新建技能'));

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
        const description = row.draft ? descriptionOf(row.draft.pack.markdown) : row.release?.description ?? '';
        return !query || row.name.includes(query) || description.toLowerCase().includes(query);
      });

    if (!names.length) {
      cardBody.replaceChildren(empty('skills', '还没有技能', '技能包用 SKILL.md 描述任务步骤，可附带查询定义；发布后可绑定到智能体。',
        h('button', { class: 'btn primary', onclick: () => openCreate(ctx) }, icon('plus'), '新建技能')));
      return;
    }
    const table = h('table', { class: 'table skill-table' },
      h('thead', {}, h('tr', {}, h('th', {}, '技能'), h('th', {}, '状态'), h('th', { class: 'num' }, '查询'), h('th', {}, '最近发布'))),
      h('tbody', {}, rows.map(row => {
        const description = row.draft ? descriptionOf(row.draft.pack.markdown) : row.release?.description ?? '';
        return h('tr', {},
          h('td', {}, h('a', { class: 'cell-main truncate', href: '#/skills/' + encodeURIComponent(row.name), title: row.name }, row.name),
            description && h('div', { class: 'cell-sub truncate', title: description }, description)),
          h('td', {}, h('div', { class: 'item-title' },
            row.release ? tag(`已发布 ${ctx.data.releases.filter(release => release.name === row.name).length} 个版本`, 'accent') : tag('尚未发布', 'neutral'),
            row.draft && tag('草稿', 'neutral'))),
          h('td', { class: 'num muted' }, String(row.draft ? queryCount(row.draft.pack) : row.release?.queries ?? 0)),
          h('td', {}, row.release
            ? h('span', { class: 'cell-time', title: absoluteTime(row.release.publishedAt) }, relativeTime(row.release.publishedAt))
            : h('span', { class: 'muted' }, '尚未发布')));
      })));
    cardBody.replaceChildren(h('div', { class: 'table-wrap' }, table));
  }
  paint();
}

export async function SkillDetail(el, ctx, [name]) {
  const draft = ctx.data.drafts.find(item => item.name === name);
  const releases = ctx.data.releases.filter(item => item.name === name)
    .sort((a, b) => b.publishedAt.localeCompare(a.publishedAt));
  if (!draft && !releases.length) { el.append(notFound('这个技能', '#/skills', '技能列表')); return; }
  ctx.setTitle('技能详情', name);

  let view = { type: 'draft' };
  let currentFile = SKILL_MD;
  let baseline = draft?.pack.markdown ?? '';
  let dirty = false;
  const releasePacks = new Map();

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

  function paintStatus() {
    statusRow.replaceChildren(...[
      draft ? tag('草稿', 'neutral') : tag('仅发布版本', 'neutral'),
      releases.length ? tag(`已发布 ${releases.length} 个版本`, 'accent') : tag('尚未发布', 'neutral'),
      dirty && tag('有未保存的修改', 'warn')].filter(Boolean));
    detailActions.replaceChildren(...[
      h('button', {
        class: 'btn secondary', disabled: !ctx.data.agents.length, title: ctx.data.agents.length ? '' : '请先创建智能体',
        onclick: () => ctx.openRunDrawer(draft
          ? { draftName: name, agentId: ctx.data.agents[0]?.id }
          : { agentId: ctx.data.agents[0]?.id }),
      }, icon('play'), draft ? '试运行草稿' : '运行'),
      draft && h('button', {
        class: 'btn secondary', disabled: !dirty, title: dirty ? '' : '没有需要保存的修改',
        onclick: async event => {
          const button = event.currentTarget;
          button.disabled = true;
          try {
            const saved = await api('/skills/' + encodeURIComponent(name), { method: 'PUT', body: { markdown: editorPane.querySelector('textarea').value } });
            baseline = saved.pack.markdown; dirty = false;
            await ctx.load();
            paintStatus(); paintFiles();
            toast('草稿已保存');
          } catch (failure) { toast(failure.message, 'error'); button.disabled = false; }
        },
      }, icon('save'), '保存草稿'),
      draft && h('button', {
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
      }, icon('publish'), '发布版本')].filter(Boolean));
  }

  function paintFiles() {
    const current = pack();
    const resources = Object.keys(current?.resources ?? {}).sort();
    if (currentFile !== SKILL_MD && !resources.includes(currentFile)) currentFile = SKILL_MD;
    const button = (path, glyph, group) => h('button', {
      class: 'file', type: 'button', 'aria-current': path === currentFile ? 'true' : 'false',
      onclick: () => { currentFile = path; paintFiles(); paintEditor(); },
    }, icon(glyph, 15), h('span', { class: 'file-name', title: path }, path.replace(/^queries\//, '')));
    fileNav.replaceChildren(button(SKILL_MD, 'fileText'));
    if (resources.length) {
      fileNav.append(h('div', { class: 'files-title' }, '附带文件'));
      for (const path of resources) fileNav.append(button(path, path.endsWith('.sql') ? 'database' : 'file'));
    }
  }

  function paintEditor() {
    const current = pack();
    const editable = view.type === 'draft' && !!draft && currentFile === SKILL_MD;
    const content = currentFile === SKILL_MD
      ? current.markdown
      : new TextDecoder().decode(new Uint8Array(current.resources[currentFile]));
    editorBar.replaceChildren(...[
      h('span', { class: 'path' }, view.type === 'release' ? `${currentFile} @ ${view.id.slice(0, 8)}` : currentFile),
      tag(editable ? '可编辑' : '只读', editable ? 'accent' : 'neutral'),
      view.type === 'release' && draft && h('button', { class: 'btn sm secondary', type: 'button', onclick: () => { view = { type: 'draft' }; paintFiles(); paintEditor(); paintVersions(); } }, '返回草稿')].filter(Boolean));
    editorPane.replaceChildren();
    if (view.type === 'release') editorPane.append(alert('info', '正在查看已发布版本的内容，修改请回到草稿。'));
    if (!editable && currentFile !== SKILL_MD) editorPane.append(alert('neutral', '附带文件随技能包 ZIP 导入，暂不支持在线编辑。'));
    if (editable) {
      const area = h('textarea', { class: 'code', spellcheck: 'false', 'aria-label': '编辑 SKILL.md' }, content);
      area.addEventListener('input', () => { dirty = area.value !== baseline; paintStatus(); });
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
      versions.append(h('div', { class: 'trace-empty' }, '还没有发布版本'));
      return;
    }
    versions.replaceChildren(...releases.map(release => {
      const viewing = view.type === 'release' && view.id === release.id;
      return h('div', { class: 'version', 'aria-current': viewing ? 'true' : 'false' },
        h('div', { class: 'version-top' },
          h('span', { class: 'version-id' }, release.id.slice(0, 8),
            h('button', { class: 'btn ghost', type: 'button', style: { width: '22px', height: '22px', padding: '0', marginLeft: '4px' }, 'aria-label': '复制版本标识', title: '复制版本标识', onclick: () => copyText(release.id, '版本标识已复制') }, icon('copy', 12))),
          viewing ? tag('查看中', 'accent') : h('button', {
            class: 'btn sm ghost', type: 'button',
            onclick: async event => {
              const button = event.currentTarget;
              button.disabled = true;
              editorPane.replaceChildren(loading('正在加载版本…'));
              if (!releasePacks.has(release.id)) releasePacks.set(release.id, (await api('/releases/' + release.id)).pack);
              view = { type: 'release', id: release.id, pack: releasePacks.get(release.id) };
              currentFile = SKILL_MD;
              paintFiles(); paintEditor(); paintVersions();
            },
          }, '查看')),
        h('div', { class: 'version-time', title: absoluteTime(release.publishedAt) }, '发布于 ', relativeTime(release.publishedAt)),
        h('div', { class: 'item-desc' }, release.queries ? `${release.queries} 个查询定义` : '无附带查询'));
    }));
  }

  paintStatus(); paintFiles(); paintEditor(); paintVersions();
}
