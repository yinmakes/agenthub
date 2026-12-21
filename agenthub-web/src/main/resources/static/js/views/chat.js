/* 多轮对话工作台：左侧会话列表 + 右侧实时流式对话流、图表展示与轨迹折叠。 */
import { api } from '../api.js';
import {
  h, icon, badge, tag, statusText, statusTone, isActive, relativeTime, absoluteTime,
  formatDuration, formatTokens, markdown, alert, copyText, toast,
} from '../ui.js';

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const SHORT = id => (id ? id.slice(0, 8) : '');

const COORDINATOR_STARTERS = [
  '统计各采油站近 7 天总产量画柱状图，并顺便查看 ST-001 报表预览结构',
  '展示近 7 天全厂日产量变化趋势折线图，并给出分析结论',
  '按片区统计产量占比画饼图，并汇总各站运行情况',
];

const DATA_QA_STARTERS = [
  '统计各采油站近 7 天总产量并画柱状图',
  '展示近 7 天日产量变化趋势折线图',
  '按片区统计产量占比画饼图',
  '哪个站点达成率最高、停机时间最长？',
];

const DEFAULT_STARTERS = [
  '介绍一下你可以帮我完成什么任务',
  '结合你绑定的能力做一次快速查询示例',
];

function isCoordinatorAgent(agent) {
  return Boolean(agent && agent.subAgentIds?.length);
}

function displayToolName(agents, toolName) {
  if (!toolName || !toolName.startsWith('delegate_')) return toolName;
  const slug = toolName.slice('delegate_'.length);
  const found = (agents ?? []).find(a => {
    const normalized = (a.id ?? '').replace(/[^a-zA-Z0-9_]+/g, '_').replace(/^_+|_+$/g, '');
    return normalized === slug || normalized.startsWith(slug);
  });
  return found ? `委派 · ${found.name}` : `委派 · ${slug}`;
}

function isDataQaAgent(agent) {
  if (!agent) return false;
  return agent.id === 'data-qa-charts-demo'
    || (agent.name && (agent.name.includes('问数') || agent.name.includes('图表')))
    || (agent.builtinTools && agent.builtinTools.includes('export'));
}

function modelLabelForAgent(ctx, agent) {
  if (!agent) return ctx.data?.modelLabel || ctx.data?.model || '默认模型';
  if (agent.modelProfileId) {
    const profile = (ctx.data?.modelProfiles ?? []).find(p => p.id === agent.modelProfileId);
    if (profile) return profile.name;
  }
  return `全局默认 · ${ctx.data?.modelLabel || ctx.data?.model || 'DEMO'}`;
}

export async function ChatWorkbench(el, ctx, [routeConvId] = []) {
  const agents = ctx.data?.agents ?? [];
  let alive = true;
  let conversations = [];
  let currentConv = null;
  let turns = [];
  let activeRunId = null;
  let selectedAgentId = pickDefaultAgent(agents);
  let streamReplyId = null;
  let streamBuffer = '';
  let streamDirty = false;
  let rafId = null;
  let source = null;
  let polling = false;
  let sending = false;
  let seenTraceKeys = new Set();
  let deleteTimers = [];

  function pickDefaultAgent(list) {
    if (!list.length) return '';
    const qa = list.find(isDataQaAgent);
    return (qa ?? list[0]).id;
  }

  function clearDeleteTimers() {
    deleteTimers.forEach(id => clearTimeout(id));
    deleteTimers = [];
  }

  function closeStream() {
    if (source) {
      source.close();
      source = null;
    }
    if (rafId !== null) {
      cancelAnimationFrame(rafId);
      rafId = null;
    }
    streamDirty = false;
  }

  // ---------- 布局骨架 ----------
  const convList = h('div', { class: 'chat-conv-list' });
  const sidebar = h('aside', { class: 'chat-sidebar' },
    h('div', { class: 'chat-sidebar-head' },
      h('button', {
        class: 'btn primary chat-new-btn',
        type: 'button',
        onclick: () => startNewChat(),
      }, icon('plus', 15), '新建对话')),
    convList);

  const headerInfo = h('div', { class: 'chat-header-info' });
  const headerActions = h('div', { class: 'chat-header-actions' });
  const header = h('div', { class: 'chat-header' }, headerInfo, headerActions);

  const messages = h('div', { class: 'chat-messages', role: 'log', 'aria-live': 'polite' });

  const composerInput = h('textarea', {
    class: 'chat-input',
    rows: 1,
    maxlength: 4000,
    placeholder: agents.length ? '输入问题，例如：统计各采油站近 7 天总产量并画柱状图' : '请先在「智能体」页面创建一个智能体',
    disabled: !agents.length,
    oninput: () => autoResizeComposer(),
    onkeydown: event => {
      if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
        event.preventDefault();
        submitMessage();
      }
    },
  });

  const sendBtn = h('button', {
    class: 'btn primary chat-send-btn',
    type: 'button',
    disabled: !agents.length,
    onclick: () => submitMessage(),
  }, icon('send', 14), '发送');

  const stopBtn = h('button', {
    class: 'btn secondary chat-stop-btn',
    type: 'button',
    hidden: true,
    onclick: () => stopGeneration(),
  }, icon('stop', 13), '停止生成');

  const composer = h('div', { class: 'chat-composer-wrap' },
    h('div', { class: 'chat-composer' },
      composerInput,
      h('div', { class: 'chat-composer-actions' }, stopBtn, sendBtn)),
    h('div', { class: 'chat-composer-hint' }, 'Enter 发送 · Shift + Enter 换行 · 自动携带最近 6 轮上下文'));

  const mainPane = h('section', { class: 'chat-main' }, header, messages, composer);
  const root = h('div', { class: 'chat-shell' }, sidebar, mainPane);
  el.append(root);

  function autoResizeComposer() {
    composerInput.style.height = 'auto';
    composerInput.style.height = Math.min(composerInput.scrollHeight, 160) + 'px';
  }

  function isNearBottom() {
    return messages.scrollHeight - messages.scrollTop - messages.clientHeight < 140;
  }

  function scrollToBottom(force = false) {
    if (force || isNearBottom()) {
      messages.scrollTop = messages.scrollHeight;
    }
  }

  function syncComposerState() {
    const busy = Boolean(activeRunId) || sending;
    composerInput.disabled = !agents.length || sending;
    sendBtn.hidden = Boolean(activeRunId);
    sendBtn.disabled = !agents.length || sending;
    stopBtn.hidden = !activeRunId;
    stopBtn.disabled = false;
    composerInput.placeholder = !agents.length
      ? '请先在「智能体」页面创建一个智能体'
      : (activeRunId ? '正在生成回复，可点击「停止生成」中断…' : '输入问题继续追问，按 Enter 发送…');
    if (busy && sending) {
      sendBtn.textContent = '发送中…';
    } else {
      sendBtn.replaceChildren(icon('send', 14), '发送');
    }
  }

  // ---------- 左侧会话列表 ----------
  async function loadConversations() {
    try {
      conversations = await api('/conversations');
      if (!alive) return;
      renderConvList();
    } catch (failure) {
      if (alive) toast(failure.message, 'error');
    }
  }

  function renderConvList() {
    clearDeleteTimers();
    if (!conversations.length) {
      convList.replaceChildren(h('div', { class: 'chat-conv-empty' },
        h('p', {}, '暂无对话记录'),
        h('small', {}, '在右侧发送第一条消息即可开启多轮问答。')));
      return;
    }
    convList.replaceChildren(...conversations.map(conv => {
      const selected = currentConv && currentConv.id === conv.id;
      let armed = false;
      let timer = null;
      const delBtn = h('button', {
        class: 'chat-conv-del',
        type: 'button',
        title: '删除对话',
        'aria-label': `删除对话 ${conv.title}`,
      }, icon('trash', 13));
      const resetDel = () => {
        armed = false;
        delBtn.classList.remove('armed');
        delBtn.replaceChildren(icon('trash', 13));
        delBtn.title = '删除对话';
        if (timer) { clearTimeout(timer); timer = null; }
      };
      delBtn.addEventListener('click', async event => {
        event.stopPropagation();
        if (!armed) {
          armed = true;
          delBtn.classList.add('armed');
          delBtn.textContent = '确认';
          delBtn.title = '再次点击确认删除';
          timer = setTimeout(resetDel, 3200);
          deleteTimers.push(timer);
          return;
        }
        if (timer) { clearTimeout(timer); timer = null; }
        delBtn.disabled = true;
        try {
          await api(`/conversations/${encodeURIComponent(conv.id)}`, { method: 'DELETE' });
          if (currentConv && currentConv.id === conv.id) {
            closeStream();
            currentConv = null;
            turns = [];
            activeRunId = null;
            streamBuffer = '';
            syncComposerState();
            history.replaceState(null, '', '#/chat');
            renderHeader();
            renderMessages(true);
          }
          await loadConversations();
          toast('已删除对话（历史运行记录仍保留）');
        } catch (failure) {
          toast(failure.message, 'error');
          delBtn.disabled = false;
          resetDel();
        }
      });

      const item = h('div', {
        class: 'chat-conv-item',
        'data-active': selected ? 'true' : 'false',
        role: 'button',
        tabindex: 0,
        onclick: () => openConversation(conv.id),
        onkeydown: event => {
          if (event.key === 'Enter' || event.key === ' ') {
            event.preventDefault();
            openConversation(conv.id);
          }
        },
      },
      h('div', { class: 'chat-conv-main' },
        h('div', { class: 'chat-conv-title truncate', title: conv.title }, conv.title || '新对话'),
        h('div', { class: 'chat-conv-meta' },
          h('span', { class: 'truncate' }, conv.agentName || '智能体'),
          h('span', { class: 'chat-conv-dot' }, '·'),
          h('span', {}, conv.turnCount ? `${conv.turnCount} 轮` : '未开始'),
          h('span', { class: 'chat-conv-time', title: absoluteTime(conv.updatedAt) }, relativeTime(conv.updatedAt)))),
      delBtn);
      return item;
    }));
  }

  // ---------- 顶部栏 ----------
  function renderHeader() {
    if (currentConv) {
      const agent = agents.find(a => a.id === currentConv.agentId);
      headerInfo.replaceChildren(...[
        h('strong', { class: 'chat-header-title truncate', title: currentConv.title }, currentConv.title || '新对话'),
        tag(currentConv.agentName || agent?.name || '智能体', 'info'),
        isCoordinatorAgent(agent) ? tag(`总控 · ${agent.subAgentIds.length} 位专家`, 'accent') : null,
        h('span', { class: 'chat-header-model muted' }, modelLabelForAgent(ctx, agent)),
        turns.length ? h('span', { class: 'chat-header-turns muted' }, `${turns.length} 轮对话`) : null,
      ].filter(Boolean));
      headerActions.replaceChildren(...[
        agent ? h('a', { class: 'btn sm ghost', href: '#/agents/' + encodeURIComponent(agent.id) }, '智能体配置') : null,
      ].filter(Boolean));
      return;
    }

    if (!agents.length) {
      headerInfo.replaceChildren(h('span', { class: 'muted' }, '当前还没有可用智能体'));
      headerActions.replaceChildren(h('a', { class: 'btn sm primary', href: '#/agents' }, '去创建智能体'));
      return;
    }

    const selectEl = h('select', {
      class: 'input',
      'aria-label': '选择智能体',
      onchange: () => {
        selectedAgentId = selectEl.value;
        renderHeader();
        renderMessages(false);
      },
    }, agents.map(agent => h('option', { value: agent.id, selected: agent.id === selectedAgentId }, agent.name)));
    const selectWrap = h('div', { class: 'select chat-agent-select' }, selectEl);

    const selectedAgent = agents.find(a => a.id === selectedAgentId) ?? agents[0];
    headerInfo.replaceChildren(...[
      h('span', { class: 'chat-header-label' }, '智能体'),
      selectWrap,
      isCoordinatorAgent(selectedAgent) ? tag(`总控 · ${selectedAgent.subAgentIds.length} 位专家`, 'accent') : null,
      h('span', { class: 'chat-header-model muted' }, modelLabelForAgent(ctx, selectedAgent)),
    ].filter(Boolean));
    headerActions.replaceChildren();
  }

  // ---------- 消息区 ----------
  function renderWelcome() {
    if (!agents.length) {
      return h('div', { class: 'chat-welcome' },
        h('div', { class: 'chat-welcome-icon' }, icon('agents', 26)),
        h('h2', {}, '先创建一个智能体'),
        h('p', {}, '配置技能版本与能力连接后，即可在这里进行多轮实时问答与图表分析。'),
        h('a', { class: 'btn primary', href: '#/agents' }, icon('plus', 15), '前往创建智能体'));
    }
    const agent = currentConv
      ? agents.find(a => a.id === currentConv.agentId)
      : agents.find(a => a.id === selectedAgentId) ?? agents[0];
    const starters = isCoordinatorAgent(agent)
      ? COORDINATOR_STARTERS
      : (isDataQaAgent(agent) ? DATA_QA_STARTERS : DEFAULT_STARTERS);
    const desc = agent?.description || (agent?.instructions ?? '').replace(/\s+/g, ' ').trim();
    return h('div', { class: 'chat-welcome' },
      h('div', { class: 'chat-welcome-icon' }, icon('chat', 24)),
      h('h2', {}, agent ? `与「${agent.name}」开始对话` : '开始多轮对话'),
      desc ? h('p', { class: 'chat-welcome-desc' }, desc.length > 140 ? desc.slice(0, 140) + '…' : desc) : null,
      h('div', { class: 'chat-starters' }, starters.map(prompt => h('button', {
        type: 'button',
        class: 'chat-starter-chip',
        onclick: () => submitMessage(prompt),
      }, icon('sparkles', 13), h('span', {}, prompt)))));
  }

  function renderTraceSummary(turn) {
    const events = turn.trace ?? [];
    const modelCalls = events.filter(e => e.kind === 'MODEL').length;
    const toolCalls = events.filter(e => (e.kind ?? 'TOOL') === 'TOOL').length;
    const parts = [];
    if (modelCalls || toolCalls) parts.push(`${modelCalls} 模型 / ${toolCalls} 工具`);
    if (turn.durationMs !== null && turn.durationMs !== undefined) parts.push(formatDuration(turn.durationMs));
    if (turn.totalTokens !== null && turn.totalTokens !== undefined) parts.push(`${formatTokens(turn.totalTokens)} tok`);
    const summaryLabel = parts.length ? `执行轨迹 · ${parts.join(' · ')}` : '执行轨迹';

    const list = events.length
      ? h('ol', { class: 'chat-trace-list' }, events.map(ev => {
        const isModel = ev.kind === 'MODEL';
        const isDelegate = !isModel && typeof ev.tool === 'string' && ev.tool.startsWith('delegate_');
        const tone = statusTone(ev.status);
        const stepMeta = [];
        if (ev.durationMs !== null && ev.durationMs !== undefined) stepMeta.push(formatDuration(ev.durationMs));
        if (isModel && ev.totalTokens !== null && ev.totalTokens !== undefined) stepMeta.push(`${formatTokens(ev.totalTokens)} tok`);
        return h('li', { class: 'chat-trace-item', 'data-tone': tone },
          tag(isModel ? '模型' : (isDelegate ? '专家' : '工具'), (isModel || isDelegate) ? 'info' : 'neutral'),
          h('span', { class: isDelegate ? 'truncate' : 'mono truncate' }, displayToolName(agents, ev.tool)),
          stepMeta.length ? h('span', { class: 'muted mono' }, stepMeta.join(' · ')) : null,
          h('span', { class: 'chat-trace-status' }, statusText(ev.status)));
      }))
      : h('div', { class: 'muted' }, '暂无轨迹事件');

    const childRuns = turn.childRuns ?? [];
    const childBar = childRuns.length
      ? h('div', { class: 'chat-child-links' }, childRuns.map(child => h('a', {
        class: 'chat-child-chip',
        href: '#/runs/' + encodeURIComponent(child.id),
        title: `查看子专家「${child.agentName || child.agentId}」完整运行详情`,
      },
      icon('agents', 12),
      h('span', {}, child.agentName || child.agentId || '专家'),
      child.model ? h('span', { class: 'muted mono' }, child.model) : null,
      h('span', { class: 'muted mono' }, formatDuration(child.durationMs)),
      child.totalTokens !== null && child.totalTokens !== undefined
        ? h('span', { class: 'muted mono' }, `${formatTokens(child.totalTokens)} tok`)
        : null)))
      : null;

    return h('details', { class: 'chat-trace' },
      h('summary', {}, icon('list', 13), summaryLabel),
      list,
      childBar);
  }

  function renderTurnNode(turn, live) {
    const userNode = h('div', { class: 'chat-msg chat-msg-user' },
      h('div', { class: 'chat-bubble chat-bubble-user', title: absoluteTime(turn.createdAt) }, turn.task));

    const contentBox = h('div', { class: 'chat-answer-body' });
    if (turn.error) {
      contentBox.append(alert('err', turn.error));
    }

    if (live) {
      const toolEvents = (turn.trace ?? []).filter(e => (e.kind ?? 'TOOL') === 'TOOL');
      if (toolEvents.length) {
        contentBox.append(h('div', { class: 'chat-live-steps' },
          toolEvents.slice(-5).map(ev => {
            const isDelegate = typeof ev.tool === 'string' && ev.tool.startsWith('delegate_');
            return h('span', {
              class: 'chat-live-pill',
              'data-tone': statusTone(ev.status),
              'data-delegate': isDelegate ? 'true' : 'false',
            }, icon(ev.status === 'SUCCESS' ? 'check' : (statusTone(ev.status) === 'err' ? 'x' : (isDelegate ? 'agents' : 'loading')), 12),
            h('span', { class: isDelegate ? '' : 'mono' }, displayToolName(agents, ev.tool)));
          })));
      }
      if (streamBuffer) {
        const streamDiv = h('div', { class: 'output-body chat-streaming' }, markdown(streamBuffer));
        streamDiv.append(h('span', { class: 'chat-cursor', 'aria-hidden': 'true' }));
        contentBox.append(streamDiv);
      } else {
        contentBox.append(h('div', { class: 'pending chat-pending' },
          h('span', { class: 'spinner' }),
          toolEvents.length ? '工具已返回，正在生成回复…' : '正在思考并调用工具…'));
      }
    } else if (turn.output) {
      contentBox.append(h('div', { class: 'output-body' }, markdown(turn.output)));
    } else if (!turn.error) {
      contentBox.append(h('div', { class: 'muted' }, '本次回复没有文本输出。'));
    }

    const canRetry = !live && ['FAILED', 'INTERRUPTED', 'CANCELLED'].includes(turn.status);
    const footer = live
      ? h('div', { class: 'chat-msg-foot' }, badge(turn.status))
      : h('div', { class: 'chat-msg-foot' },
        h('div', { class: 'chat-foot-left' },
          turn.status !== 'SUCCEEDED' ? badge(turn.status) : null,
          renderTraceSummary(turn)),
        h('div', { class: 'chat-foot-actions' },
          turn.output ? h('button', {
            type: 'button',
            class: 'btn sm ghost',
            onclick: () => copyText(turn.output, '回复已复制'),
          }, icon('copy', 12), '复制') : null,
          canRetry ? h('button', {
            type: 'button',
            class: 'btn sm ghost',
            onclick: () => submitMessage(turn.task),
          }, icon('refresh', 12), '重试') : null,
          h('a', {
            class: 'btn sm ghost',
            href: '#/runs/' + encodeURIComponent(turn.id),
            title: '查看完整执行轨迹与参数详情',
          }, '完整轨迹')));

    const assistantNode = h('div', { class: 'chat-msg chat-msg-assistant', dataset: { runId: turn.id } },
      h('div', { class: 'chat-avatar', 'aria-hidden': 'true' }, icon('agents', 15)),
      h('div', { class: 'chat-bubble chat-bubble-assistant' }, contentBox, footer));

    return h('div', { class: 'chat-turn' }, userNode, assistantNode);
  }

  function renderMessages(forceScroll = false) {
    if (!turns.length) {
      messages.replaceChildren(renderWelcome());
      return;
    }
    messages.replaceChildren(...turns.map(turn => renderTurnNode(turn, turn.id === activeRunId && isActive(turn.status))));
    scrollToBottom(forceScroll);
  }

  function scheduleStreamRender() {
    if (rafId !== null) return;
    streamDirty = true;
    rafId = requestAnimationFrame(() => {
      rafId = null;
      if (!alive || !streamDirty) return;
      streamDirty = false;
      const shouldStick = isNearBottom();
      const idx = turns.findIndex(t => t.id === activeRunId);
      if (idx >= 0) {
        const node = messages.children[idx];
        if (node) {
          const replacement = renderTurnNode(turns[idx], isActive(turns[idx].status));
          node.replaceWith(replacement);
        } else {
          renderMessages(shouldStick);
        }
      }
      if (shouldStick) scrollToBottom(true);
    });
  }

  // ---------- SSE 流式订阅 ----------
  function subscribeRun(runId) {
    closeStream();
    activeRunId = runId;
    streamReplyId = null;
    streamBuffer = '';
    const existingTurn = turns.find(t => t.id === runId);
    seenTraceKeys = new Set((existingTurn?.trace ?? []).map(traceKey));
    syncComposerState();

    const updateTurn = patchFn => {
      const idx = turns.findIndex(t => t.id === runId);
      if (idx < 0) return null;
      turns[idx] = patchFn(turns[idx]);
      return turns[idx];
    };

    const finishTurn = finalRun => {
      closeStream();
      updateTurn(() => finalRun);
      activeRunId = null;
      streamBuffer = '';
      syncComposerState();
      renderHeader();
      renderMessages(isNearBottom());
      loadConversations();
      ctx.load().catch(() => {});
    };

    if (typeof EventSource === 'undefined') {
      fallbackPoll(runId, finishTurn, updateTurn);
      return;
    }

    source = new EventSource('/api/runs/' + encodeURIComponent(runId) + '/stream');
    source.addEventListener('snapshot', event => {
      if (!alive) return;
      const snap = JSON.parse(event.data);
      seenTraceKeys = new Set((snap.trace ?? []).map(traceKey));
      updateTurn(() => snap);
      scheduleStreamRender();
    });
    source.addEventListener('status', event => {
      if (!alive) return;
      const data = JSON.parse(event.data);
      updateTurn(t => ({ ...t, status: data.status }));
      scheduleStreamRender();
    });
    source.addEventListener('trace', event => {
      if (!alive) return;
      const ev = JSON.parse(event.data);
      const key = traceKey(ev);
      if (!seenTraceKeys.has(key)) {
        seenTraceKeys.add(key);
        updateTurn(t => ({ ...t, trace: [...(t.trace ?? []), ev] }));
        scheduleStreamRender();
      }
    });
    source.addEventListener('delta', event => {
      if (!alive) return;
      const data = JSON.parse(event.data);
      if (data.replyId && data.replyId !== streamReplyId) {
        streamReplyId = data.replyId;
        streamBuffer = '';
      }
      streamBuffer += data.text ?? '';
      scheduleStreamRender();
    });
    source.addEventListener('done', event => {
      if (!alive) return;
      finishTurn(JSON.parse(event.data));
    });
    source.onerror = () => {
      if (!alive) return;
      closeStream();
      if (activeRunId === runId) {
        fallbackPoll(runId, finishTurn, updateTurn);
      }
    };
  }

  async function fallbackPoll(runId, finishTurn, updateTurn) {
    if (polling) return;
    polling = true;
    try {
      while (alive && activeRunId === runId) {
        await sleep(1200);
        if (!alive || activeRunId !== runId) return;
        const latest = await api('/runs/' + encodeURIComponent(runId));
        if (!alive || activeRunId !== runId) return;
        if (!isActive(latest.status)) {
          finishTurn(latest);
          return;
        }
        updateTurn(() => latest);
        scheduleStreamRender();
      }
    } catch (failure) {
      if (alive) toast(failure.message, 'error');
    } finally {
      polling = false;
    }
  }

  function traceKey(ev) {
    return `${ev.kind ?? 'TOOL'}|${ev.callId ?? ''}|${ev.createdAt ?? ''}|${ev.tool}`;
  }

  // ---------- 交互动作 ----------
  function startNewChat() {
    closeStream();
    currentConv = null;
    turns = [];
    activeRunId = null;
    streamBuffer = '';
    if (!selectedAgentId) selectedAgentId = pickDefaultAgent(agents);
    history.replaceState(null, '', '#/chat');
    renderConvList();
    renderHeader();
    renderMessages(true);
    syncComposerState();
    setTimeout(() => composerInput.focus(), 20);
  }

  async function openConversation(id) {
    closeStream();
    activeRunId = null;
    streamBuffer = '';
    try {
      const detail = await api(`/conversations/${encodeURIComponent(id)}`);
      if (!alive) return;
      currentConv = detail.conversation;
      selectedAgentId = currentConv.agentId;
      turns = detail.turns ?? [];
      history.replaceState(null, '', '#/chat/' + encodeURIComponent(id));
      renderConvList();
      renderHeader();
      renderMessages(true);
      const lastActive = [...turns].reverse().find(t => isActive(t.status));
      if (lastActive) {
        subscribeRun(lastActive.id);
      } else {
        syncComposerState();
      }
    } catch (failure) {
      toast(failure.message, 'error');
      startNewChat();
    }
  }

  async function submitMessage(overrideText) {
    if (sending) return;
    if (activeRunId) {
      toast('正在生成回复，请等待完成或先停止生成', 'error');
      return;
    }
    const text = (overrideText ?? composerInput.value).trim();
    if (!text) return;
    if (!agents.length) {
      toast('请先创建智能体', 'error');
      return;
    }

    sending = true;
    syncComposerState();
    try {
      if (!currentConv) {
        const agentId = selectedAgentId || pickDefaultAgent(agents);
        const created = await api('/conversations', { method: 'POST', body: { agentId } });
        if (!alive) return;
        currentConv = created;
        history.replaceState(null, '', '#/chat/' + encodeURIComponent(created.id));
      }
      if (overrideText === undefined) {
        composerInput.value = '';
        autoResizeComposer();
      }
      const queued = await api(`/conversations/${encodeURIComponent(currentConv.id)}/messages`, {
        method: 'POST',
        body: { message: text },
      });
      if (!alive) return;
      if (!currentConv.title || currentConv.title === '新对话') {
        currentConv = { ...currentConv, title: text.length > 36 ? text.slice(0, 36) + '…' : text };
      }
      turns = [...turns, queued];
      renderHeader();
      renderMessages(true);
      subscribeRun(queued.id);
      loadConversations();
    } catch (failure) {
      if (alive) toast(failure.message, 'error');
    } finally {
      sending = false;
      syncComposerState();
      if (alive) composerInput.focus();
    }
  }

  async function stopGeneration() {
    if (!activeRunId) return;
    stopBtn.disabled = true;
    const targetId = activeRunId;
    try {
      const cancelled = await api(`/runs/${encodeURIComponent(targetId)}/cancel`, { method: 'POST' });
      if (!alive) return;
      closeStream();
      const idx = turns.findIndex(t => t.id === targetId);
      if (idx >= 0) turns[idx] = cancelled;
      activeRunId = null;
      streamBuffer = '';
      syncComposerState();
      renderMessages(false);
      loadConversations();
      toast('已停止生成');
    } catch (failure) {
      toast(failure.message, 'error');
      stopBtn.disabled = false;
    }
  }

  // ---------- 初始化 ----------
  renderHeader();
  renderMessages(false);
  syncComposerState();
  await loadConversations();
  if (!alive) return;
  if (routeConvId) {
    await openConversation(routeConvId);
  } else {
    setTimeout(() => composerInput.focus(), 30);
  }

  return () => {
    alive = false;
    clearDeleteTimers();
    closeStream();
  };
}
