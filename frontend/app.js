/* Knowledge Assistant UI — vanilla JS, no build step. All text is inserted with textContent (no HTML injection). */
(function () {
  'use strict';

  const API = (window.CHATBOT_API_BASE || '').replace(/\/$/, '');
  // Requests carry the HttpOnly session cookie set by /api/auth/login or /signup; the page never sees the token.
  const CREDENTIALS = API ? 'include' : 'same-origin';
  const LEGACY_USER_KEY = 'kb-assistant-user-id';   // the pre-account anonymous id; no longer used or sent
  const SVG_NS = 'http://www.w3.org/2000/svg';

  const state = {
    account: null,
    authMode: 'login',
    config: null,
    conversations: [],
    currentId: null,
    messages: [],
    responses: new Map(), // requestId -> full ChatResponse (available for answers produced in this session)
    selectedRequestId: null,
    sending: false,
    usageScope: 'me',
    selectedDoc: null,
  };

  const EXAMPLES = [
    'How many annual leave days do I get?',
    'Can I work from home three days every week?',
    'What is the domestic hotel reimbursement limit?',
    'How quickly does IT acknowledge a standard ticket?',
  ];

  // ---------- helpers ----------
  function $(id) { return document.getElementById(id); }

  function el(tag, attrs, children) {
    const node = document.createElement(tag);
    if (attrs) {
      for (const [k, v] of Object.entries(attrs)) {
        if (v === undefined || v === null || v === false) continue;
        if (k === 'class') node.className = v;
        else if (k === 'text') node.textContent = v;
        else if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
        else node.setAttribute(k, v === true ? '' : v);
      }
    }
    appendChildren(node, children);
    return node;
  }

  function svg(tag, attrs, children) {
    const node = document.createElementNS(SVG_NS, tag);
    for (const [k, v] of Object.entries(attrs || {})) {
      if (k === 'text') node.textContent = v; else node.setAttribute(k, v);
    }
    appendChildren(node, children);
    return node;
  }

  function appendChildren(node, children) {
    if (children === undefined || children === null) return;
    (Array.isArray(children) ? children : [children]).forEach(c => {
      if (c === null || c === undefined || c === false) return;
      node.appendChild(typeof c === 'string' || typeof c === 'number' ? document.createTextNode(String(c)) : c);
    });
  }

  function clear(node) { while (node.firstChild) node.removeChild(node.firstChild); return node; }

  const nf = new Intl.NumberFormat();
  function fmtInt(n) { return nf.format(Math.round(n || 0)); }
  function fmtDec(n, d) { return (n || 0).toLocaleString(undefined, { maximumFractionDigits: d === undefined ? 1 : d }); }
  function currency() { return (state.config && state.config.pricing && state.config.pricing.currency) || 'USD'; }
  function fmtCost(n) {
    const v = n || 0;
    const digits = v === 0 ? 2 : (v < 0.01 ? 6 : 4);
    return v.toFixed(digits) + ' ' + currency();
  }
  function fmtCostNum(n) {
    const v = n || 0;
    return v.toFixed(v === 0 ? 2 : (v < 0.01 ? 6 : 4));
  }
  function fmtTime(iso) {
    if (!iso) return '';
    const d = new Date(iso);
    const today = new Date();
    const sameDay = d.toDateString() === today.toDateString();
    return sameDay ? d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
      : d.toLocaleString([], { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });
  }
  function pct(a, b) { return b > 0 ? Math.min(100, (a / b) * 100) : 0; }

  let toastTimer;
  function toast(msg, isError) {
    const t = $('toast');
    t.textContent = msg;
    t.classList.toggle('error', !!isError);
    t.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => t.classList.add('hidden'), 4000);
  }

  async function api(path, options) {
    const opts = Object.assign({ method: 'GET' }, options || {});
    const headers = Object.assign({}, opts.headers || {});
    if (opts.body !== undefined && typeof opts.body !== 'string') {
      headers['Content-Type'] = 'application/json';
      opts.body = JSON.stringify(opts.body);
    }
    opts.headers = headers;
    opts.credentials = CREDENTIALS;
    let res;
    try {
      res = await fetch(API + path, opts);
    } catch (e) {
      const err = new Error('Cannot reach the server. Is the backend running?');
      err.status = 0;
      throw err;
    }
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
    if (!res.ok) {
      const err = new Error((data && data.message) || ('Request failed (HTTP ' + res.status + ')'));
      err.status = res.status;
      err.data = data;
      err.retryAfter = Number(res.headers.get('Retry-After')) || (data && data.retryAfterSeconds) || null;
      // the session ended (expired, signed out elsewhere): back to the sign-in screen
      if (res.status === 401 && data && data.error === 'AUTH_REQUIRED' && state.account && !path.startsWith('/api/auth/')) {
        signedOut('Your session has ended. Please sign in again.');
      }
      throw err;
    }
    return data;
  }

  // ---------- accounts ----------
  function setAuthMode(mode) {
    state.authMode = mode;
    const signup = mode === 'signup';
    $('auth-title').textContent = signup ? 'Create an account' : 'Sign in';
    $('auth-submit').textContent = signup ? 'Create account' : 'Sign in';
    $('auth-switch-text').textContent = signup ? 'Already have an account?' : 'No account yet?';
    $('auth-switch').textContent = signup ? 'Sign in' : 'Create one';
    $('auth-password').setAttribute('autocomplete', signup ? 'new-password' : 'current-password');
    const minLen = (state.config && state.config.auth && state.config.auth.minPasswordLength) || 8;
    $('auth-hint').textContent = signup ? `At least ${minLen} characters. Your conversations and usage are private to your account.` : '';
    const signupAllowed = !(state.config && state.config.auth && state.config.auth.signupEnabled === false);
    $('auth-switch').parentElement.classList.toggle('hidden', !signupAllowed && !signup);
    $('auth-error').classList.add('hidden');
  }

  function showAuth(message) {
    $('app').classList.add('hidden');
    $('auth-screen').classList.remove('hidden');
    setAuthMode(state.authMode);
    if (message) {
      $('auth-error').textContent = message;
      $('auth-error').classList.remove('hidden');
    }
    $('auth-email').focus();
  }

  function signedIn(account) {
    state.account = account;
    try { localStorage.removeItem(LEGACY_USER_KEY); } catch (e) { /* ignore */ }
    $('account-email').textContent = account.email;
    $('account-email').title = account.email;
    $('auth-screen').classList.add('hidden');
    $('app').classList.remove('hidden');
    $('auth-password').value = '';
    resetSession();
    loadBudget();
    loadConversations();
    showView('chat');
  }

  function signedOut(message) {
    state.account = null;
    resetSession();
    showAuth(message);
  }

  /** Forget everything shown for the previous account. */
  function resetSession() {
    state.conversations = [];
    state.currentId = null;
    state.messages = [];
    state.responses = new Map();
    state.selectedRequestId = null;
    renderConversationList();
    renderMessages();
    $('chat-title').textContent = 'New conversation';
    $('clear-conversation').disabled = true;
    $('delete-conversation').disabled = true;
  }

  async function submitAuth(ev) {
    ev.preventDefault();
    const email = $('auth-email').value.trim();
    const password = $('auth-password').value;
    const errorBox = $('auth-error');
    errorBox.classList.add('hidden');
    if (!email || !password) {
      errorBox.textContent = 'Enter your e-mail address and password.';
      errorBox.classList.remove('hidden');
      return;
    }
    $('auth-submit').disabled = true;
    try {
      const path = state.authMode === 'signup' ? '/api/auth/signup' : '/api/auth/login';
      signedIn(await api(path, { method: 'POST', body: { email, password } }));
    } catch (e) {
      let msg = e.message;
      if (e.status === 429 && e.retryAfter) msg += ` Try again in ${e.retryAfter} s.`;
      errorBox.textContent = msg;
      errorBox.classList.remove('hidden');
    } finally {
      $('auth-submit').disabled = false;
    }
  }

  async function logout() {
    try { await api('/api/auth/logout', { method: 'POST' }); } catch (e) { /* the session is gone either way */ }
    signedOut();
  }

  async function restoreSession() {
    try {
      signedIn(await api('/api/auth/me'));
    } catch (e) {
      if (e.status === 401) showAuth();
      else showAuth(e.message);
    }
  }

  function adminHeaders() {
    const token = $('admin-token').value;
    return token ? { 'X-Admin-Token': token } : {};
  }

  // ---------- navigation ----------
  function showView(name) {
    document.querySelectorAll('.nav-item').forEach(b => b.classList.toggle('active', b.dataset.view === name));
    document.querySelectorAll('.view').forEach(v => v.classList.toggle('active', v.id === 'view-' + name));
    if (name === 'analytics') loadUsage();
    if (name === 'kb') loadKnowledgeBase();
    if (name === 'experiment') loadLatestExperiment();
    if (name === 'evaluation') loadEvaluation();
  }

  // ---------- config & budget ----------
  async function loadConfig() {
    try {
      state.config = await api('/api/config');
      const c = state.config;
      $('llm-dot').className = 'dot ' + (c.llmReady ? 'ok' : 'bad');
      $('llm-label').textContent = c.llmReady ? (c.provider === 'local' ? 'Offline extractive mode' : 'LLM connected') : 'LLM not configured';
      $('llm-meta').textContent = c.llmReady
        ? `${c.provider} · ${c.model} · ${c.rateLimit.requestsPerMinute} req/min per user`
        : c.llmProblem;
      $('mode-select').value = c.defaultMode || 'OPTIMIZED';
      $('admin-token').classList.toggle('hidden', !c.adminTokenRequired);
    } catch (e) {
      $('llm-dot').className = 'dot bad';
      $('llm-label').textContent = 'Backend unreachable';
      $('llm-meta').textContent = e.message;
    }
  }

  async function loadBudget() {
    try {
      const b = await api('/api/usage/budget');
      renderBudget(b.tokensUsedToday, b.maxDailyTokens, b.costUsedToday, b.maxDailyCost);
    } catch (e) { /* non-critical */ }
  }

  function renderBudget(tokensUsed, maxTokens, costUsed, maxCost) {
    const tokenPct = pct(tokensUsed, maxTokens);
    const costPct = pct(costUsed, maxCost);
    const p = Math.max(tokenPct, costPct);
    const fill = $('budget-meter');
    fill.style.width = p.toFixed(1) + '%';
    fill.className = 'meter-fill' + (p >= 100 ? ' full' : p >= 80 ? ' warn' : '');
    $('budget-meter-wrap').setAttribute('aria-valuenow', p.toFixed(0));
    $('budget-pct').textContent = p.toFixed(0) + '%';
    $('budget-meta').textContent = `${fmtInt(tokensUsed)} / ${fmtInt(maxTokens)} tokens · ${fmtCostNum(costUsed)} / ${fmtDec(maxCost, 4)} ${currency()}`;
  }

  // ---------- conversations ----------
  async function loadConversations() {
    try {
      state.conversations = await api('/api/conversations');
    } catch (e) {
      state.conversations = [];
      toast(e.message, true);
    }
    renderConversationList();
  }

  function renderConversationList() {
    const list = clear($('conversation-list'));
    if (!state.conversations.length) {
      list.appendChild(el('li', { class: 'list-empty', text: 'No conversations yet. Ask a question to start one.' }));
      return;
    }
    state.conversations.forEach(c => {
      const btn = el('button', {
        type: 'button',
        class: 'conversation-item' + (c.id === state.currentId ? ' active' : ''),
        onclick: () => openConversation(c.id),
      }, [
        el('div', { class: 't', text: c.title || 'New conversation' }),
        el('div', { class: 'm', text: `${c.messageCount} messages · ${fmtTime(c.updatedAt)}` }),
      ]);
      list.appendChild(el('li', null, btn));
    });
  }

  async function openConversation(id) {
    try {
      const detail = await api('/api/conversations/' + encodeURIComponent(id));
      state.currentId = detail.id;
      state.messages = detail.messages;
      state.selectedRequestId = null;
      renderHeader(detail);
      renderMessages();
      renderConversationList();
      renderInspector(null);
    } catch (e) {
      toast(e.message, true);
      if (e.status === 404) { newConversation(); loadConversations(); }
    }
  }

  function newConversation() {
    state.currentId = null;
    state.messages = [];
    state.selectedRequestId = null;
    renderHeader(null);
    renderMessages();
    renderConversationList();
    renderInspector(null);
    $('message-input').focus();
  }

  function renderHeader(detail) {
    $('chat-title').textContent = detail ? (detail.title || 'New conversation') : 'New conversation';
    if (detail && detail.usage && detail.usage.requests) {
      $('chat-sub').textContent = `${detail.usage.requests} requests · ${fmtInt(detail.usage.totalTokens)} tokens · ${fmtCost(detail.usage.estimatedCost)}`
        + (detail.memorySummary ? ' · older turns summarised' : '');
    } else {
      $('chat-sub').textContent = 'Ask a question about company policies';
    }
    $('clear-conversation').disabled = !detail;
    $('delete-conversation').disabled = !detail;
  }

  async function clearConversation() {
    if (!state.currentId) return;
    if (!confirm('Clear all messages in this conversation?')) return;
    try {
      const detail = await api('/api/conversations/' + encodeURIComponent(state.currentId) + '/clear', { method: 'POST' });
      state.messages = [];
      renderHeader(detail);
      renderMessages();
      renderInspector(null);
      loadConversations();
      toast('Conversation cleared');
    } catch (e) { toast(e.message, true); }
  }

  async function deleteConversation() {
    if (!state.currentId) return;
    if (!confirm('Delete this conversation permanently?')) return;
    try {
      await api('/api/conversations/' + encodeURIComponent(state.currentId), { method: 'DELETE' });
      newConversation();
      loadConversations();
      toast('Conversation deleted');
    } catch (e) { toast(e.message, true); }
  }

  // ---------- messages ----------
  function renderMessages() {
    const box = clear($('messages'));
    if (!state.messages.length) {
      box.appendChild(el('div', { class: 'empty-chat' }, [
        el('h2', { text: 'Ask the policy knowledge base' }),
        el('p', { text: 'Answers come only from the indexed company documents, with sources, token usage and cost for every request.' }),
        el('div', { class: 'examples' }, EXAMPLES.map(q => el('button', {
          type: 'button', class: 'example', text: q, onclick: () => { $('message-input').value = q; sendMessage(); },
        }))),
      ]));
      return;
    }
    state.messages.forEach(m => box.appendChild(renderMessage(m)));
    box.scrollTop = box.scrollHeight;
  }

  function renderMessage(m) {
    if (m.role === 'USER') {
      return el('div', { class: 'msg user' }, [
        el('div', { class: 'bubble', text: m.content }),
        el('div', { class: 'msg-meta' }, [el('span', { text: fmtTime(m.createdAt) })]),
      ]);
    }
    const cls = ['msg', 'assistant'];
    if (m.status === 'NOT_FOUND') cls.push('notfound');
    if (m.status === 'BUDGET_EXCEEDED') cls.push('blocked');
    if (m.status === 'ERROR') cls.push('error');
    if (m.requestId) cls.push('selectable');
    if (m.requestId && m.requestId === state.selectedRequestId) cls.push('selected');

    const meta = [el('span', { text: fmtTime(m.createdAt) })];
    if (m.status === 'NOT_FOUND') meta.push(el('span', { class: 'badge neutral', text: 'Not in knowledge base' }));
    if (m.status === 'BUDGET_EXCEEDED') meta.push(el('span', { class: 'badge warn', text: 'Budget reached' }));
    if (m.status === 'ERROR') meta.push(el('span', { class: 'badge bad', text: 'Error' }));
    const vb = verificationBadge(m.verification);
    if (vb) meta.push(vb);
    if (m.totalTokens !== null && m.totalTokens !== undefined && m.status !== 'ERROR') {
      meta.push(el('span', { class: 'num', text: `${fmtInt(m.inputTokens)} in · ${fmtInt(m.outputTokens)} out · ${fmtCost(m.estimatedCost)}` }));
    }
    const children = [el('div', { class: 'bubble', text: m.content })];
    if (m.sources && m.sources.length) {
      children.push(el('div', { class: 'chips', 'aria-label': 'Sources' }, m.sources.map(s => el('span', { class: 'chip', text: s }))));
    }
    children.push(el('div', { class: 'msg-meta' }, meta));
    const node = el('div', { class: cls.join(' ') }, children);
    if (m.requestId) {
      node.querySelector('.bubble').addEventListener('click', () => selectMessage(m));
    }
    return node;
  }

  // ---------- claim verification ----------
  const VERIFICATION_LABEL = {
    VERIFIED: ['Claims supported by sources', 'ok'], PARTIALLY_VERIFIED: ['Partly verified', 'warn'],
    UNVERIFIED: ['Not verified', 'warn'], CONTRADICTED: ['Conflicts with sources', 'bad'], ERROR: ['Check unavailable', 'neutral'],
  };
  const OUTCOME_LABEL = {
    SUPPORTED: ['Supported', 'ok'], PARTIALLY_SUPPORTED: ['Partly supported', 'warn'], CONTRADICTED: ['Contradicted', 'bad'],
    UNSUPPORTED: ['Unsupported', 'bad'], UNVERIFIABLE: ['Not checkable', 'neutral'],
  };

  function verificationBadge(v) {
    if (!v || v.status === 'NOT_APPLICABLE') return null;
    if (v.action === 'WITHHELD') return el('span', { class: 'badge bad', text: 'Answer withheld: conflicted with sources' });
    const [text, cls] = VERIFICATION_LABEL[v.status] || [v.status, 'neutral'];
    return el('span', { class: 'badge ' + cls, title: 'Automatic lexical check of each statement against the retrieved passages', text });
  }

  function verificationSection(v) {
    const wrap = el('div', { class: 'claims' });
    if (v.status === 'ERROR') {
      wrap.appendChild(el('p', { class: 'muted', text: 'The automatic check failed for this answer; it is shown unverified.' }));
      return section('Claim verification', wrap);
    }
    const c = v.counts || {};
    const summary = ['SUPPORTED', 'PARTIALLY_SUPPORTED', 'CONTRADICTED', 'UNSUPPORTED', 'UNVERIFIABLE']
      .filter(k => c[k]).map(k => `${c[k]} ${OUTCOME_LABEL[k][0].toLowerCase()}`).join(' · ') || 'no factual statements';
    wrap.appendChild(el('p', { class: 'claims-summary' }, [verificationBadge(v) || badge('No factual claims', 'neutral'), ' ', summary,
      v.action === 'QUALIFIED' ? ' · a verification note was added to the answer' : '',
      v.action === 'WITHHELD' ? ' · the drafted answer was withheld' : '']));
    (v.claims || []).forEach(cl => {
      const [label, cls] = OUTCOME_LABEL[cl.outcome] || [cl.outcome, 'neutral'];
      const item = el('div', { class: 'claim' }, [
        el('div', { class: 'claim-head' }, [badge(label, cls),
          el('span', { class: 'num muted', text: `strength ${fmtDec(cl.strength, 2)} · ${String(cl.confidence || '').toLowerCase()} confidence` })]),
        el('p', { class: 'claim-text', text: cl.text }),
        cl.explanation ? el('p', { class: 'claim-expl muted', text: cl.explanation }) : null,
      ]);
      (cl.evidence || []).forEach(e => item.appendChild(el('div', { class: 'claim-evidence ' + String(e.relation).toLowerCase() }, [
        el('div', { class: 'citation-head' }, [el('span', { text: `${e.source}${e.section ? ' · ' + e.section : ''}` }),
          el('span', { text: { SUPPORTS: 'supports', CONTRADICTS: 'contradicts', RELATED: 'closest passage' }[e.relation] || e.relation })]),
        el('p', { text: e.excerpt }),
      ])));
      if (cl.citedSource === false) item.appendChild(el('p', { class: 'claim-expl muted', text: 'The supporting document was not among the cited sources.' }));
      wrap.appendChild(item);
    });
    const a = v.citations;
    if (a && a.citedWithoutSupport && a.citedWithoutSupport.length) {
      wrap.appendChild(el('p', { class: 'muted', text: 'Cited but supporting no statement: ' + a.citedWithoutSupport.join(', ') }));
    }
    if (a && a.inferred) wrap.appendChild(el('p', { class: 'muted', text: 'The model cited no sources; they were inferred from the retrieved passages.' }));
    wrap.appendChild(el('p', { class: 'claims-method muted', text: 'Method: ' + v.method + '. Statements are matched to the retrieved passages by wording, numbers and negation; paraphrases may show as unsupported.' }));
    return section('Claim verification', wrap);
  }

  function selectMessage(m) {
    state.selectedRequestId = m.requestId;
    document.querySelector('.chat-layout').classList.add('show-inspector');
    renderMessages();
    renderInspector(state.responses.get(m.requestId) || m);
  }

  function showTyping() {
    const box = $('messages');
    const empty = box.querySelector('.empty-chat');
    if (empty) clear(box);
    const t = el('div', { class: 'msg assistant', id: 'typing' }, el('div', { class: 'bubble' },
      el('span', { class: 'typing', 'aria-label': 'Assistant is thinking' }, [el('span'), el('span'), el('span')])));
    box.appendChild(t);
    box.scrollTop = box.scrollHeight;
  }

  async function sendMessage() {
    const input = $('message-input');
    const text = input.value.trim();
    if (!text || state.sending) return;
    state.sending = true;
    $('send-button').disabled = true;
    input.value = '';
    autoGrow();

    const pendingUser = { role: 'USER', content: text, createdAt: new Date().toISOString() };
    state.messages.push(pendingUser);
    renderMessages();
    showTyping();

    try {
      const res = await api('/api/chat', {
        method: 'POST',
        body: { conversationId: state.currentId, message: text, mode: $('mode-select').value },
      });
      state.responses.set(res.requestId, res);
      const wasNew = !state.currentId;
      state.currentId = res.conversationId;
      const assistant = {
        role: 'ASSISTANT', content: res.answer, status: res.status, sources: res.sources, requestId: res.requestId,
        inputTokens: res.usage.inputTokens, outputTokens: res.usage.outputTokens, totalTokens: res.usage.totalTokens,
        estimatedCost: res.usage.estimatedCost, createdAt: res.timestamp, verification: res.verification,
      };
      state.messages.push(assistant);
      state.selectedRequestId = res.requestId;
      renderMessages();
      renderInspector(res);
      if (res.budget) renderBudget(res.budget.tokensUsedToday, res.budget.maxDailyTokens, res.budget.costUsedToday, res.budget.maxDailyCost);
      await loadConversations();
      const detail = state.conversations.find(c => c.id === state.currentId);
      if (detail) $('chat-title').textContent = detail.title;
      $('clear-conversation').disabled = false;
      $('delete-conversation').disabled = false;
      if (wasNew) renderConversationList();
    } catch (e) {
      let msg = e.message;
      if (e.status === 429) msg = 'Rate limit reached: ' + e.message + (e.retryAfter ? ` Try again in ${e.retryAfter} s.` : '');
      else if (e.status === 503 && e.data && e.data.error === 'LLM_OVERLOADED') msg = e.message;
      if (e.status === 401) msg = 'Please sign in again.';
      state.messages.push({ role: 'ASSISTANT', content: msg, status: 'ERROR', createdAt: new Date().toISOString() });
      renderMessages();
      if (e.status === 404) { state.currentId = null; loadConversations(); }
    } finally {
      const typing = $('typing');
      if (typing) typing.remove();
      state.sending = false;
      $('send-button').disabled = false;
      input.focus();
    }
  }

  // ---------- inspector ----------
  function kv(rows) {
    const dl = el('dl', { class: 'kv' });
    rows.forEach(([k, v]) => { dl.appendChild(el('dt', { text: k })); dl.appendChild(el('dd', { text: v })); });
    return dl;
  }

  function section(title, content) {
    return el('div', null, [el('div', { class: 'section-title', text: title }), content]);
  }

  function renderInspector(r) {
    const body = clear($('inspector-body'));
    if (!r) {
      body.appendChild(el('p', { class: 'muted', text: 'Select an answer to see its token usage, cost, retrieval and memory details.' }));
      return;
    }
    if (!r.usage) {
      // persisted message from an earlier session: only stored totals are available
      body.appendChild(section('Usage', kv([
        ['Input tokens', fmtInt(r.inputTokens)], ['Output tokens', fmtInt(r.outputTokens)],
        ['Total tokens', fmtInt(r.totalTokens)], ['Estimated cost', fmtCost(r.estimatedCost)],
        ['Outcome', r.status || '–'],
      ])));
      body.appendChild(section('Sources', r.sources && r.sources.length
        ? el('div', { class: 'chips' }, r.sources.map(s => el('span', { class: 'chip', text: s })))
        : el('p', { class: 'muted', text: 'No sources cited.' })));
      if (r.verification) body.appendChild(verificationSection(r.verification));
      body.appendChild(el('p', { class: 'muted', text: 'Retrieval and memory details are shown for answers generated in this browser session. Full records are in Usage analytics.' }));
      return;
    }
    const u = r.usage;
    const b = u.breakdown;
    const srcLabel = { ACTUAL: 'Reported by provider', ESTIMATED: 'Estimated (local tokenizer)', NONE: 'LLM not called' }[u.usageSource] || u.usageSource;
    body.appendChild(section('Token usage', kv([
      ['Input tokens', fmtInt(u.inputTokens)], ['Output tokens', fmtInt(u.outputTokens)],
      u.reasoningTokens != null ? ['— of which reasoning', fmtInt(u.reasoningTokens)] : null,
      ['Total tokens', fmtInt(u.totalTokens)], ['Estimated cost', fmtCost(u.estimatedCost)],
      ['Usage source', srcLabel], ['Output limit', fmtInt(u.maxOutputTokens)],
    ].filter(Boolean))));
    if (b && b.estimatedInputTokens > 0) {
      const parts = [
        ['System prompt', b.systemPromptTokens], ['Question', b.questionTokens],
        ['History', b.historyTokens], ['Retrieved context', b.contextTokens],
      ];
      body.appendChild(section('Input breakdown (estimate)', stackedBar(parts, b.estimatedInputTokens)));
    }
    if (r.retrieval) {
      const rt = r.retrieval;
      body.appendChild(section('Retrieval', kv([
        ['Candidates (top-K)', fmtInt(rt.candidates)], ['Below similarity threshold', fmtInt(rt.belowThreshold)],
        ['Duplicates removed', fmtInt(rt.duplicatesRemoved)], ['Over chunk cap', fmtInt(rt.droppedOverChunkCap)],
        ['Dropped for token budget', fmtInt(rt.droppedForTokenBudget)], ['Chunks sent to LLM', fmtInt(rt.chunksUsed)],
        ['Best similarity', fmtDec(rt.bestScore, 3)],
      ])));
    }
    if (r.memory) {
      const m = r.memory;
      body.appendChild(section('Conversation memory', kv([
        ['Messages in conversation', fmtInt(m.totalMessages)], ['Recent messages sent', fmtInt(m.recentMessagesUsed)],
        ['Summarised older messages', fmtInt(m.summarizedMessages)], ['Dropped for history budget', fmtInt(m.droppedMessages)],
        ['Summary used', m.summaryUsed ? 'Yes' : 'No'],
      ])));
    }
    if (r.verification) body.appendChild(verificationSection(r.verification));
    if (r.citations && r.citations.length) {
      body.appendChild(section('Cited passages', el('div', null, r.citations.map(c => el('div', { class: 'citation' }, [
        el('div', { class: 'citation-head' }, [el('span', { text: c.source }), el('span', { text: 'similarity ' + fmtDec(c.score, 3) })]),
        el('p', { text: c.excerpt }),
      ])))));
    }
    if (r.budget) {
      body.appendChild(section('Daily budget', kv([
        ['Tokens used today', `${fmtInt(r.budget.tokensUsedToday)} / ${fmtInt(r.budget.maxDailyTokens)}`],
        ['Cost used today', `${fmtCost(r.budget.costUsedToday)} / ${fmtDec(r.budget.maxDailyCost, 4)}`],
      ])));
    }
    body.appendChild(section('Request', kv([
      ['Mode', r.mode], ['Provider / model', `${r.provider} / ${r.model}`], ['Latency', fmtInt(r.latencyMs) + ' ms'],
      ['Request ID', (r.requestId || '').slice(0, 8)],
    ])));
  }

  /** Horizontal stacked bar with legend + values (labels and table-like legend give non-colour identity). */
  function stackedBar(parts, total) {
    const wrap = el('div');
    const bar = el('div', { class: 'stack', role: 'img', 'aria-label': parts.map(p => `${p[0]} ${p[1]} tokens`).join(', ') });
    parts.forEach((p, i) => {
      if (p[1] <= 0) return;
      const seg = el('div', { class: 'stack-seg sw-' + (i + 1), title: `${p[0]}: ${fmtInt(p[1])} tokens` });
      seg.style.flex = String(p[1]);
      bar.appendChild(seg);
    });
    wrap.appendChild(bar);
    const legend = el('div', { class: 'legend' });
    parts.forEach((p, i) => {
      legend.appendChild(el('span', { class: 'swatch sw-' + (i + 1) }));
      legend.appendChild(el('span', { text: p[0] }));
      legend.appendChild(el('span', { class: 'num', text: fmtInt(p[1]) }));
      legend.appendChild(el('span', { class: 'num muted', text: total > 0 ? fmtDec(p[1] / total * 100, 0) + '%' : '–' }));
    });
    wrap.appendChild(legend);
    return wrap;
  }

  // ---------- analytics ----------
  async function loadUsage() {
    try {
      // All-users analytics contain other users' data: the server requires the admin token for them.
      const opts = state.usageScope === 'all' ? { headers: adminHeaders() } : undefined;
      const [s, records] = await Promise.all([
        api('/api/usage?scope=' + state.usageScope, opts),
        api('/api/usage/records?limit=50&scope=' + state.usageScope, opts),
      ]);
      renderUsage(s, records);
    } catch (e) {
      if (e.status === 403 && state.usageScope === 'all') {
        // ANALYTICS_REQUIRE_ADMIN_TOKEN: no token is configured, so the token field is hidden; say only that.
        // FORBIDDEN: a token is configured (the field is shown) but the one entered is missing or wrong.
        const configured = !(e.data && e.data.error === 'ANALYTICS_REQUIRE_ADMIN_TOKEN');
        toast(configured ? 'All-users analytics need a valid admin token: enter it on the Optimization experiment page. Showing your own usage.'
                         : e.message + '. Showing your own usage.', true);
        // Never leave the "All users" view showing the caller's own (or stale) numbers: switch back and reload.
        setUsageScope('me');
        return loadUsage();
      }
      toast(e.message, true);
    }
  }

  function setUsageScope(scope) {
    state.usageScope = scope;
    document.querySelectorAll('.seg').forEach(x => x.classList.toggle('active', x.dataset.scope === scope));
  }

  function kpi(label, value, sub, cls) {
    return el('div', { class: 'kpi' }, [
      el('div', { class: 'kpi-label', text: label }),
      el('div', { class: 'kpi-value' + (cls ? ' ' + cls : ''), text: value }),
      sub ? el('div', { class: 'kpi-sub', text: sub }) : null,
    ]);
  }

  function table(headers, rows, opts) {
    if (!rows.length) return el('p', { class: 'muted', text: (opts && opts.empty) || 'No data yet.' });
    const right = (opts && opts.right) || [];
    return el('table', null, [
      el('thead', null, el('tr', null, headers.map((h, i) => el('th', { class: right.includes(i) ? 'r' : null, text: h })))),
      el('tbody', null, rows.map(r => {
        const tr = el('tr', { class: r.onclick ? 'clickable' + (r.active ? ' active' : '') : null, onclick: r.onclick });
        (r.cells || r).forEach((c, i) => tr.appendChild(el('td', { class: [right.includes(i) ? 'r' : '', opts && opts.wrap && opts.wrap.includes(i) ? 'cell-wrap' : ''].join(' ').trim() || null }, c)));
        return tr;
      })),
    ]);
  }

  const STATUS_LABEL = {
    SUCCESS: 'LLM answered', NO_CONTEXT: 'No relevant context (LLM skipped)', BLOCKED_BUDGET: 'Blocked by daily budget',
    RATE_LIMITED: 'Rate limited (HTTP 429)', ERROR: 'Failed',
  };
  const STATUS_BADGE = { SUCCESS: 'ok', NO_CONTEXT: 'neutral', BLOCKED_BUDGET: 'warn', RATE_LIMITED: 'warn', ERROR: 'bad' };

  function renderUsage(s, records) {
    const a = s.averages;
    const k = clear($('kpis'));
    k.appendChild(kpi('Total requests', fmtInt(s.requests), `${fmtInt(s.requestsByStatus.SUCCESS)} reached the LLM`));
    k.appendChild(kpi('Input tokens', fmtInt(s.inputTokens), `avg ${fmtDec(a.inputTokensPerRequest)} / LLM call`));
    k.appendChild(kpi('Output tokens', fmtInt(s.outputTokens), `avg ${fmtDec(a.outputTokensPerRequest)} / LLM call`));
    k.appendChild(kpi('Total tokens', fmtInt(s.totalTokens), `avg ${fmtDec(a.totalTokensPerRequest)} / LLM call`));
    k.appendChild(kpi(`Estimated cost (${currency()})`, fmtCostNum(s.estimatedCost), `avg ${fmtCostNum(a.costPerRequest)} / LLM call`));
    k.appendChild(kpi('Blocked / limited', fmtInt(s.requestsByStatus.BLOCKED_BUDGET + s.requestsByStatus.RATE_LIMITED),
      `${fmtInt(s.requestsByStatus.BLOCKED_BUDGET)} budget · ${fmtInt(s.requestsByStatus.RATE_LIMITED)} rate limit`));
    k.appendChild(kpi('Usage data quality', s.actualUsageRequests ? 'Provider-reported' : (s.estimatedUsageRequests ? 'Estimated' : '–'),
      `${fmtInt(s.actualUsageRequests)} actual · ${fmtInt(s.estimatedUsageRequests)} estimated`));
    k.appendChild(kpi('Avg latency', fmtInt(a.latencyMs) + ' ms', 'per LLM call'));

    const br = s.breakdown;
    const parts = [['System prompt', br.systemPromptTokens], ['Question', br.questionTokens], ['History', br.historyTokens],
      ['Retrieved context', br.contextTokens], ['Output', br.outputTokens]];
    const totalParts = parts.reduce((x, p) => x + p[1], 0);
    clear($('breakdown-chart')).appendChild(totalParts > 0 ? stackedBar(parts, totalParts) : el('p', { class: 'muted', text: 'No LLM calls yet.' }));

    renderDailyChart($('daily-chart'), s.daily);

    const groupRows = g => g.map(x => [x.key, fmtInt(x.requests), fmtInt(x.inputTokens), fmtInt(x.outputTokens), fmtInt(x.totalTokens), fmtCost(x.estimatedCost)]);
    const gh = ['Key', 'Requests', 'Input', 'Output', 'Total', 'Cost'];
    clear($('by-mode')).appendChild(table(['Mode', ...gh.slice(1)], groupRows(s.byMode), { right: [1, 2, 3, 4, 5] }));
    clear($('by-model')).appendChild(table(['Model', ...gh.slice(1)], groupRows(s.byModel), { right: [1, 2, 3, 4, 5] }));
    clear($('by-status')).appendChild(table(['Outcome', 'Requests'],
      Object.entries(s.requestsByStatus).map(([st, n]) => [el('span', { class: 'badge ' + STATUS_BADGE[st], text: STATUS_LABEL[st] || st }), fmtInt(n)]),
      { right: [1] }));
    clear($('top-conversations')).appendChild(table(['Conversation', 'Requests', 'Tokens', 'Cost'],
      s.topConversations.map(c => [c.title, fmtInt(c.requests), fmtInt(c.totalTokens), fmtCost(c.estimatedCost)]),
      { right: [1, 2, 3], wrap: [0] }));
    clear($('recent-requests')).appendChild(table(
      ['Time', 'Outcome', 'Mode', 'Model', 'Input', 'Context', 'History', 'Output', 'Total', 'Cost', 'Usage', 'Chunks'],
      records.map(r => [fmtTime(r.createdAt), el('span', { class: 'badge ' + STATUS_BADGE[r.status], text: r.status }), r.mode || '–',
        r.model || '–', fmtInt(r.inputTokens), fmtInt(r.contextTokens), fmtInt(r.historyTokens), fmtInt(r.outputTokens),
        fmtInt(r.totalTokens), fmtCost(r.estimatedCost), r.usageSource, `${r.chunksUsed}/${r.chunksRetrieved}`]),
      { right: [4, 5, 6, 7, 8, 9, 11], empty: 'No requests recorded yet.' }));
  }

  /** Single-series vertical bar chart (total tokens per day) with hover tooltip. */
  function renderDailyChart(container, daily) {
    clear(container);
    if (!daily.length) { container.appendChild(el('p', { class: 'muted', text: 'No usage yet.' })); return; }
    const data = daily.slice(-14);
    const W = 560, H = 200, L = 46, R = 8, T = 18, B = 26;
    const max = Math.max(1, ...data.map(d => d.totalTokens));
    const nice = niceMax(max);
    const plotW = W - L - R, plotH = H - T - B;
    const step = plotW / data.length;
    const barW = Math.min(36, step * 0.6);
    const root = svg('svg', { viewBox: `0 0 ${W} ${H}`, class: 'chart-svg', role: 'img', 'aria-label': 'Total tokens per day' });
    for (let i = 0; i <= 4; i++) {
      const v = nice * i / 4;
      const y = T + plotH - (v / nice) * plotH;
      root.appendChild(svg('line', { x1: L, x2: W - R, y1: y, y2: y, class: i === 0 ? 'axis-line' : 'grid-line' }));
      root.appendChild(svg('text', { x: L - 6, y: y + 4, 'text-anchor': 'end', text: compact(v) }));
    }
    const tip = el('div', { class: 'tooltip hidden' });
    const maxIdx = data.reduce((bi, d, i) => (d.totalTokens > data[bi].totalTokens ? i : bi), 0);
    data.forEach((d, i) => {
      const cx = L + step * i + step / 2;
      const h = (d.totalTokens / nice) * plotH;
      const y = T + plotH - h;
      if (h > 0) root.appendChild(svg('path', { d: roundedTopBar(cx - barW / 2, y, barW, h, Math.min(4, h)), class: 'bar-1' }));
      root.appendChild(svg('text', { x: cx, y: H - 8, 'text-anchor': 'middle', text: d.date.slice(5) }));
      if (i === maxIdx && d.totalTokens > 0) root.appendChild(svg('text', { x: cx, y: y - 5, 'text-anchor': 'middle', class: 'value-label', text: compact(d.totalTokens) }));
      const hit = svg('rect', { x: L + step * i, y: T, width: step, height: plotH, class: 'hit' });
      hit.addEventListener('mouseenter', () => {
        tip.textContent = `${d.date}: ${fmtInt(d.totalTokens)} tokens · ${d.requests} requests · ${fmtCost(d.estimatedCost)}`;
        tip.classList.remove('hidden');
        const box = root.getBoundingClientRect();
        const scale = box.width / W;
        tip.style.left = (cx * scale) + 'px';
        tip.style.top = (Math.max(T, y) * scale - 6) + 'px';
      });
      hit.addEventListener('mouseleave', () => tip.classList.add('hidden'));
      root.appendChild(hit);
    });
    container.appendChild(root);
    container.appendChild(tip);
    container.appendChild(el('details', null, [el('summary', { class: 'muted', text: 'Table view' }),
      table(['Date', 'Requests', 'Blocked', 'Input', 'Output', 'Total', 'Cost'],
        daily.map(d => [d.date, fmtInt(d.requests), fmtInt(d.blocked), fmtInt(d.inputTokens), fmtInt(d.outputTokens), fmtInt(d.totalTokens), fmtCost(d.estimatedCost)]),
        { right: [1, 2, 3, 4, 5, 6] })]));
  }

  function roundedTopBar(x, y, w, h, r) {
    return `M${x},${y + h} L${x},${y + r} Q${x},${y} ${x + r},${y} L${x + w - r},${y} Q${x + w},${y} ${x + w},${y + r} L${x + w},${y + h} Z`;
  }
  function niceMax(v) {
    const p = Math.pow(10, Math.floor(Math.log10(v)));
    const n = v / p;
    return (n <= 1 ? 1 : n <= 2 ? 2 : n <= 5 ? 5 : 10) * p;
  }
  function compact(v) {
    if (v >= 1e6) return fmtDec(v / 1e6, 1) + 'M';
    if (v >= 1e3) return fmtDec(v / 1e3, 1) + 'k';
    return fmtInt(v);
  }

  // ---------- knowledge base ----------
  async function loadKnowledgeBase() {
    try {
      const kb = await api('/api/knowledge-base');
      $('kb-meta').textContent = `${kb.documents.length} documents · ${kb.totalChunks} chunks · embeddings: ${kb.embeddingModel} · indexed ${fmtTime(kb.lastIndexedAt)}`;
      clear($('kb-docs')).appendChild(table(['Document', 'Title', 'Chunks', 'Tokens'],
        kb.documents.map(d => ({
          cells: [d.fileName, d.title, fmtInt(d.chunks), fmtInt(d.tokens)],
          onclick: () => loadChunks(d.fileName), active: d.fileName === state.selectedDoc,
        })), { right: [2, 3] }));
      if (state.selectedDoc) loadChunks(state.selectedDoc);
    } catch (e) { toast(e.message, true); }
  }

  async function loadChunks(source) {
    state.selectedDoc = source;
    document.querySelectorAll('#kb-docs tr.clickable').forEach(tr => tr.classList.toggle('active', tr.firstChild.textContent === source));
    try {
      const chunks = await api('/api/knowledge-base/chunks?source=' + encodeURIComponent(source));
      $('kb-chunks-title').textContent = 'Chunks — ' + source;
      clear($('kb-chunks')).appendChild(table(['#', 'Section', 'Content', 'Tokens'],
        chunks.map(c => [c.id.split('#')[1], c.section || '–', c.content, fmtInt(c.tokens)]), { right: [3], wrap: [2] }));
    } catch (e) { toast(e.message, true); }
  }

  async function runSearch(ev) {
    ev.preventDefault();
    const q = $('search-input').value.trim();
    if (!q) return;
    try {
      const r = await api('/api/knowledge-base/search?q=' + encodeURIComponent(q));
      const box = clear($('search-results'));
      box.appendChild(el('p', { class: 'muted', text: `Cleaned query: "${r.query}" · top-K ${r.topK} · min similarity ${r.minSimilarity}` }));
      box.appendChild(table(['Score', 'Used', 'Source', 'Section', 'Content'],
        r.hits.map(h => [fmtDec(h.score, 3), el('span', { class: 'badge ' + (h.selected ? 'ok' : 'neutral'), text: h.selected ? 'Selected' : 'Filtered' }),
          h.source, h.section || '–', h.content]), { right: [0], wrap: [4] }));
    } catch (e) { toast(e.message, true); }
  }

  async function reindex() {
    const btn = $('reindex');
    btn.disabled = true;
    try {
      const r = await api('/api/knowledge-base/reindex', { method: 'POST', headers: adminHeaders() });
      toast(`Re-indexed ${r.documents} documents into ${r.chunks} chunks`);
      loadKnowledgeBase();
    } catch (e) {
      toast(e.status === 403 ? 'Admin token required: enter it on the Optimization page.' : e.message, true);
    } finally { btn.disabled = false; }
  }

  // ---------- experiment ----------
  async function loadLatestExperiment() {
    try {
      const r = await api('/api/experiments/optimization/latest');
      if (r) renderExperiment(r); // 204 = none yet
    } catch (e) { /* keep the empty state */ }
  }

  async function runExperiment() {
    const btn = $('run-experiment');
    btn.disabled = true;
    btn.textContent = 'Running 40 requests…';
    try {
      const r = await api('/api/experiments/optimization', { method: 'POST', headers: adminHeaders() });
      renderExperiment(r);
      toast('Experiment finished');
      loadBudget();
    } catch (e) {
      toast(e.message, true);
    } finally {
      btn.disabled = false;
      btn.textContent = 'Run experiment';
    }
  }

  function renderExperiment(r) {
    const box = clear($('experiment-results'));
    const b = r.baseline, o = r.optimized, c = r.comparison;
    box.appendChild(el('p', { class: 'muted', text: `Ran ${fmtTime(r.ranAt)} · provider ${r.provider} · model ${r.model} · usage ${o.usageSource === 'ACTUAL' ? 'reported by provider' : 'estimated with local tokenizer'}` }));
    const grid = el('div', { class: 'compare-grid' });
    grid.appendChild(kpi('Avg input tokens', `${fmtDec(b.avgInputTokens)} → ${fmtDec(o.avgInputTokens)}`, `${fmtDec(c.inputTokenReductionPct)}% reduction`, 'good'));
    grid.appendChild(kpi('Avg output tokens', `${fmtDec(b.avgOutputTokens)} → ${fmtDec(o.avgOutputTokens)}`, `${fmtDec(c.outputTokenReductionPct)}% reduction`));
    grid.appendChild(kpi('Avg total tokens', `${fmtDec(b.avgTotalTokens)} → ${fmtDec(o.avgTotalTokens)}`, `${fmtDec(c.totalTokenReductionPct)}% reduction`, 'good'));
    grid.appendChild(kpi(`Avg cost / request (${currency()})`, `${fmtCostNum(b.avgCostPerRequest)} → ${fmtCostNum(o.avgCostPerRequest)}`, `${fmtDec(c.costReductionPct)}% reduction`));
    grid.appendChild(kpi('Correct answers', `${b.correctAnswers}/${b.requests} → ${o.correctAnswers}/${o.requests}`, 'graded against the answer key'));
    grid.appendChild(kpi('Hallucination control', `${b.correctNotFound}/${b.expectedNotFound} → ${o.correctNotFound}/${o.expectedNotFound}`, 'unsupported questions declined'));
    box.appendChild(grid);

    const chartCard = el('div', { class: 'card' }, [el('h3', { text: 'Average tokens per request' }),
      el('p', { class: 'card-sub', text: 'Baseline vs optimized, same 20 questions, one multi-turn conversation each' })]);
    chartCard.appendChild(groupedBars([
      ['Input', b.avgInputTokens, o.avgInputTokens], ['Context', b.avgContextTokens, o.avgContextTokens],
      ['History', b.avgHistoryTokens, o.avgHistoryTokens], ['Output', b.avgOutputTokens, o.avgOutputTokens],
      ['Total', b.avgTotalTokens, o.avgTotalTokens],
    ]));
    box.appendChild(chartCard);

    const tableCard = el('div', { class: 'card' }, [el('h3', { text: 'Per-question results' })]);
    const rows = b.questions.map((bq, i) => {
      const oq = o.questions[i];
      const mark = q => el('span', { class: 'badge ' + (q.correct ? 'ok' : 'bad'), text: q.correct ? 'correct' : 'incorrect' });
      return [String(bq.number), bq.question, mark(bq), fmtInt(bq.inputTokens), mark(oq), fmtInt(oq.inputTokens),
        (oq.sources || []).join(', ') || '–', oq.answer];
    });
    tableCard.appendChild(el('div', { class: 'table-scroll' }, table(
      ['#', 'Question', 'Baseline', 'Base input', 'Optimized', 'Opt. input', 'Optimized sources', 'Optimized answer'],
      rows, { right: [3, 5], wrap: [1, 7] })));
    box.appendChild(tableCard);
  }

  /** Two-series grouped bars (baseline = slot 1, optimized = slot 2) with legend and value labels. */
  function groupedBars(groups) {
    const wrap = el('div', { class: 'chart-wrap' });
    wrap.appendChild(el('div', { class: 'chart-legend' }, [
      el('span', null, [el('span', { class: 'swatch sw-1' }), 'Baseline']),
      el('span', null, [el('span', { class: 'swatch sw-2' }), 'Optimized']),
    ]));
    const W = 640, H = 230, L = 46, R = 8, T = 20, B = 26;
    const max = niceMax(Math.max(1, ...groups.flatMap(g => [g[1], g[2]])));
    const plotW = W - L - R, plotH = H - T - B;
    const step = plotW / groups.length;
    const barW = Math.min(34, step * 0.32);
    const root = svg('svg', { viewBox: `0 0 ${W} ${H}`, class: 'chart-svg', role: 'img', 'aria-label': 'Average tokens per request, baseline versus optimized' });
    for (let i = 0; i <= 4; i++) {
      const v = max * i / 4;
      const y = T + plotH - (v / max) * plotH;
      root.appendChild(svg('line', { x1: L, x2: W - R, y1: y, y2: y, class: i === 0 ? 'axis-line' : 'grid-line' }));
      root.appendChild(svg('text', { x: L - 6, y: y + 4, 'text-anchor': 'end', text: compact(v) }));
    }
    const tip = el('div', { class: 'tooltip hidden' });
    groups.forEach((g, i) => {
      const cx = L + step * i + step / 2;
      [[g[1], 'bar-1', -1, 'Baseline'], [g[2], 'bar-2', 1, 'Optimized']].forEach(([v, cls, side, name]) => {
        const h = (v / max) * plotH;
        const x = side < 0 ? cx - barW - 1 : cx + 1;
        const y = T + plotH - h;
        if (h > 0) root.appendChild(svg('path', { d: roundedTopBar(x, y, barW, h, Math.min(4, h)), class: cls }));
        root.appendChild(svg('text', { x: x + barW / 2, y: y - 5, 'text-anchor': 'middle', class: 'value-label', text: compact(v) }));
        const hit = svg('rect', { x, y: T, width: barW, height: plotH, class: 'hit' });
        hit.addEventListener('mouseenter', () => {
          tip.textContent = `${g[0]} · ${name}: ${fmtDec(v)} tokens`;
          tip.classList.remove('hidden');
          const scale = root.getBoundingClientRect().width / W;
          tip.style.left = ((x + barW / 2) * scale) + 'px';
          tip.style.top = (y * scale + 20) + 'px';
        });
        hit.addEventListener('mouseleave', () => tip.classList.add('hidden'));
        root.appendChild(hit);
      });
      root.appendChild(svg('text', { x: cx, y: H - 8, 'text-anchor': 'middle', text: g[0] }));
    });
    wrap.appendChild(root);
    wrap.appendChild(tip);
    return wrap;
  }

  // ---------- RAG evaluation ----------
  const evalState = { dataset: null, runs: [], selectedId: null, onlyFailures: true, pollTimer: null };

  function fmtRate(v) { return v === null || v === undefined ? '–' : fmtDec(v * 100, 1) + '%'; }
  function num(v, d) { return v === null || v === undefined ? '–' : fmtDec(v, d === undefined ? 3 : d); }
  const OUTCOME_BADGE = { PASS: 'ok', FAIL: 'bad', DEFERRED: 'neutral', ERROR: 'warn' };
  const RUN_BADGE = { COMPLETED: 'ok', RUNNING: 'neutral', STOPPED_LIMIT: 'warn', FAILED: 'bad', INTERRUPTED: 'warn' };
  function badge(text, cls) { return el('span', { class: 'badge ' + (cls || 'neutral'), text }); }

  async function loadEvaluation() {
    try {
      evalState.dataset = await api('/api/evaluations/dataset');
      const d = evalState.dataset;
      const cats = Object.entries(d.byCategory).map(([k, v]) => `${k.toLowerCase().replace(/_/g, ' ')} ${v}`).join(' · ');
      const live = d.liveEvaluation;
      $('eval-dataset').textContent = `Dataset “${d.name}” v${d.version} · ${d.cases} cases (${cats}) · `
        + `calibration ${d.bySplit.CALIBRATION || 0} / held-out ${d.bySplit.HELD_OUT || 0} · sha ${d.sha256.slice(0, 12)}`
        + (d.valid ? '' : ' · INVALID: ' + d.problems.concat(d.indexProblems).slice(0, 2).join('; '))
        + ` · Full mode uses provider “${live.provider}”` + (live.live ? (live.enabled ? ` (live: max ${live.maxCases} cases, ${live.maxLlmCalls} calls, ${fmtCostNum(live.maxCost)} ${currency()})` : ' (live runs disabled)') : ' (offline)');
    } catch (e) { $('eval-dataset').textContent = e.message; }
    await loadEvalRuns();
  }

  async function loadEvalRuns() {
    try {
      evalState.runs = await api('/api/evaluations/runs?limit=50');
    } catch (e) { toast(e.message, true); return; }
    renderEvalRuns();
    if (!evalState.selectedId && evalState.runs.length) evalState.selectedId = evalState.runs[0].id;
    if (evalState.selectedId) loadEvalRun(evalState.selectedId);
  }

  function runName(r) {
    return `${fmtTime(r.createdAt)} · ${r.label || r.mode.toLowerCase()} · ${r.split.toLowerCase()}`;
  }

  function renderEvalRuns() {
    const runs = evalState.runs;
    const rows = runs.map(r => {
      const m = r.metrics;
      return {
        active: r.id === evalState.selectedId,
        onclick: () => { evalState.selectedId = r.id; renderEvalRuns(); loadEvalRun(r.id); },
        cells: [fmtTime(r.createdAt), r.label || '–', r.mode + (r.live ? ' · live' : ''), r.split, badge(r.status, RUN_BADGE[r.status]),
          `${r.completedCases}/${r.caseCount}`, m ? fmtRate(m.counts.passRate) : '–',
          m ? fmtRate(m.retrieval.recallAtK['5'] !== undefined ? m.retrieval.recallAtK['5'] : null) : '–',
          m ? num(m.retrieval.mrr) : '–', m && m.answers ? num(m.answers.factScore) : '–', r.llmCalls ? fmtInt(r.llmCalls) : '0'],
      };
    });
    clear($('eval-runs')).appendChild(table(
      ['Started', 'Label', 'Mode', 'Split', 'Status', 'Cases', 'Pass rate', 'Recall@5', 'MRR', 'Fact score', 'LLM calls'], rows,
      { right: [5, 6, 7, 8, 9, 10], empty: 'No evaluation runs yet. Start a Retrieval run — it is offline and takes about a second.' }));
    for (const [id, pick] of [['eval-baseline', 1], ['eval-candidate', 0]]) {
      const sel = clear($(id));
      runs.filter(r => r.status !== 'RUNNING').forEach((r, i) => {
        const o = el('option', { value: r.id, text: runName(r) });
        if (i === pick) o.selected = true;
        sel.appendChild(o);
      });
    }
  }

  async function startEvaluation() {
    const mode = $('eval-mode').value;
    const body = { mode, split: $('eval-split').value, label: $('eval-label').value.trim() || null };
    const live = evalState.dataset && evalState.dataset.liveEvaluation;
    if (mode === 'FULL' && live && live.live) {
      if (!window.confirm(`This Full run calls the paid provider “${live.provider}” for every case (limit ${live.maxCases} cases, ${fmtCostNum(live.maxCost)} ${currency()}). Continue?`)) return;
      body.allowLive = true;
    }
    const btn = $('eval-start');
    btn.disabled = true;
    try {
      const r = await api('/api/evaluations/runs', { method: 'POST', headers: adminHeaders(), body });
      evalState.selectedId = r.id;
      toast(`Run started: ${r.caseCount} cases`);
      await loadEvalRuns();
    } catch (e) {
      toast(e.status === 403 && /token/i.test(e.message) ? 'Admin token required: enter it on the Optimization page.' : e.message, true);
    } finally { btn.disabled = false; }
  }

  async function loadEvalRun(id) {
    clearTimeout(evalState.pollTimer);
    let d;
    try { d = await api('/api/evaluations/runs/' + encodeURIComponent(id)); } catch (e) { toast(e.message, true); return; }
    if (evalState.selectedId !== id) return;
    renderEvalDetail(d);
    if (d.run.status === 'RUNNING') {
      evalState.pollTimer = setTimeout(() => {
        if ($('view-evaluation').classList.contains('active')) {
          loadEvalRun(id).then(() => { if (evalState.runs.some(r => r.id === id && r.status === 'RUNNING')) refreshRunList(); });
        }
      }, 1000);
    }
  }

  async function refreshRunList() {
    try { evalState.runs = await api('/api/evaluations/runs?limit=50'); renderEvalRuns(); } catch (e) { /* keep the current list */ }
  }

  function renderEvalDetail(d) {
    const box = clear($('eval-detail'));
    const r = d.run, m = r.metrics;
    const wrap = el('div', { class: 'eval-stack' });
    box.appendChild(wrap);
    wrap.appendChild(el('p', { class: 'muted' }, [badge(r.status, RUN_BADGE[r.status]), ' ',
      `${r.label ? r.label + ' · ' : ''}${r.mode} mode · ${r.split} · pipeline ${r.pipelineMode} · dataset v${r.datasetVersion}`
      + (r.mode === 'FULL' ? ` · ${r.provider} / ${r.model}${r.live ? ' (live)' : ''}` : ' · no LLM')
      + ` · ${r.completedCases}/${r.caseCount} cases` + (r.error ? ` · ${r.error}` : '')]));
    if (!m) {
      wrap.appendChild(el('div', { class: 'empty-card', text: r.status === 'RUNNING' ? `Running… ${r.completedCases} of ${r.caseCount} cases done.` : 'No metrics for this run.' }));
      return;
    }
    const rt = m.retrieval, g = m.gate;
    wrap.appendChild(el('div', { class: 'eval-section-title', text: 'Retrieval (answerable cases: ' + rt.answerableCases + ')' }));
    const k1 = el('div', { class: 'kpis' });
    k1.appendChild(kpi('Pass rate', fmtRate(m.counts.passRate), `${m.counts.passed} pass · ${m.counts.failed} fail · ${m.counts.deferred} deferred · ${m.counts.errors} errors`));
    Object.entries(rt.recallAtK).forEach(([k, v]) => k1.appendChild(kpi(`Recall@${k}`, fmtRate(v), 'evidence groups in the top ' + k)));
    k1.appendChild(kpi('MRR', num(rt.mrr), `mean first relevant rank ${num(rt.meanFirstRelevantRank, 2)}`));
    k1.appendChild(kpi('Context recall', fmtRate(rt.contextRecall), 'evidence that reached the prompt'));
    k1.appendChild(kpi('Retrieval failures', fmtRate(rt.retrievalFailureRate), `${rt.retrievalFailures} of ${rt.answerableCases} cases`));
    k1.appendChild(kpi('Relevance gate', `${g.abstainCorrect}/${g.abstainCases}`, `unanswerable declined before the LLM · ${g.deferredToLlm} left to the LLM · ${g.answerableBlocked} answerable blocked`));
    wrap.appendChild(k1);
    if (m.answers) {
      const a = m.answers;
      wrap.appendChild(el('div', { class: 'eval-section-title', text: 'Answers (lexical checks — see README for their limits)' }));
      const k2 = el('div', { class: 'kpis' });
      k2.appendChild(kpi('Fact score', num(a.factScore), `all facts present in ${fmtRate(a.factPassRate)} of answerable cases`));
      k2.appendChild(kpi('Numeric groundedness', fmtRate(a.groundednessRate), `${a.groundedResponses} answered responses with every number in the evidence`));
      k2.appendChild(kpi('Abstention accuracy', fmtRate(a.abstentionAccuracy), 'answer/decline decision correct'));
      k2.appendChild(kpi('Unsupported answers', fmtRate(a.unsupportedAnswerRate), `${a.unsupportedAnswers} of ${a.abstainCases} should-abstain cases answered`));
      k2.appendChild(kpi('False abstentions', fmtRate(a.falseAbstentionRate), `${a.falseAbstentions} answerable cases declined`));
      k2.appendChild(kpi('Expected source cited', fmtRate(a.citationRate), 'of answered answerable cases'));
      wrap.appendChild(k2);
    }
    if (m.verification) {
      const v = m.verification;
      wrap.appendChild(el('div', { class: 'eval-section-title', text: 'Claim verification (lexical-structural check, not semantic — see README)' }));
      const kv4 = el('div', { class: 'kpis' });
      kv4.appendChild(kpi('Supported claims', fmtRate(v.supportedClaimRate), `${fmtInt(v.claims)} claims in ${fmtInt(v.verifiedAnswers)} verified answers`));
      kv4.appendChild(kpi('Fully verified answers', fmtRate(v.fullyVerifiedRate), `${v.fullyVerifiedAnswers} answers · ${v.qualifiedAnswers} qualified · ${v.withheldAnswers} withheld`));
      kv4.appendChild(kpi('Unfaithful answers flagged', v.errorDetectionRate === null ? '–' : fmtRate(v.errorDetectionRate), `${v.unfaithfulAnswersFlagged} of ${v.unfaithfulAnswers} answers stating what the evidence does not`));
      kv4.appendChild(kpi('Missed by the verifier', fmtInt(v.missedErrors), 'unfaithful answers reported fully verified', v.missedErrors > 0 ? 'bad' : null));
      kv4.appendChild(kpi('False contradictions', fmtInt(v.falseContradictions), `correct answers reported as conflicting · ${v.flaggedCorrectAnswers} correct answers qualified`, v.falseContradictions > 0 ? 'bad' : null));
      kv4.appendChild(kpi('Off-topic but faithful', fmtInt(v.answeredUnanswerableVerified), `of ${v.answeredUnanswerable} unanswerable questions answered: true quotes a faithfulness check cannot flag`));
      kv4.appendChild(kpi('Verifier errors', fmtInt(v.verifierErrors), 'answers the check failed on'));
      wrap.appendChild(kv4);
    }
    const op = m.operational;
    wrap.appendChild(el('div', { class: 'eval-section-title', text: 'Operational' }));
    const k3 = el('div', { class: 'kpis' });
    k3.appendChild(kpi('Latency p50 / p95', `${op.latencyP50Ms === null ? '–' : fmtInt(op.latencyP50Ms)} / ${op.latencyP95Ms === null ? '–' : fmtInt(op.latencyP95Ms)} ms`, `max ${op.latencyMaxMs === null ? '–' : fmtInt(op.latencyMaxMs)} ms · ${r.mode === 'RETRIEVAL' ? 'retrieval only' : 'per case'}`));
    k3.appendChild(kpi('LLM calls', fmtInt(op.llmCalls), `${fmtInt(op.totalTokens)} tokens · ${num(op.avgTokensPerCase, 0)} per case`));
    k3.appendChild(kpi(`Cost (${currency()})`, fmtCostNum(op.totalCost), `${fmtCostNum(op.avgCostPerCase || 0)} per case`));
    const stages = Object.entries(m.failuresByStage).map(([k, v]) => `${k.toLowerCase()} ${v}`).join(' · ') || 'none';
    k3.appendChild(kpi('Failures by stage', stages === 'none' ? '0' : String(Object.values(m.failuresByStage).reduce((x, y) => x + y, 0)), stages));
    wrap.appendChild(k3);

    const catCard = el('div', { class: 'card' }, [el('h3', { text: 'By category' })]);
    catCard.appendChild(el('div', { class: 'table-scroll' }, table(['Category', 'Cases', 'Pass', 'Fail', 'Deferred', 'Pass rate'],
      Object.entries(m.byCategory).map(([k, v]) => [k, fmtInt(v.total), fmtInt(v.passed), fmtInt(v.failed), fmtInt(v.deferred), fmtRate(v.passRate)]),
      { right: [1, 2, 3, 4, 5] })));
    wrap.appendChild(catCard);

    const caseCard = el('div', { class: 'card' });
    const filter = el('input', { type: 'checkbox', id: 'eval-only-failures' });
    filter.checked = evalState.onlyFailures;
    filter.addEventListener('change', () => { evalState.onlyFailures = filter.checked; renderEvalDetail(d); });
    caseCard.appendChild(el('div', { class: 'card-head' }, [el('h3', { text: 'Cases' }),
      el('label', { class: 'eval-filter', for: 'eval-only-failures' }, [filter, 'Only cases that did not pass'])]));
    const shown = d.results.filter(c => !evalState.onlyFailures || c.outcome !== 'PASS');
    caseCard.appendChild(el('div', { class: 'table-scroll' }, table(
      ['Case', 'Category', 'Split', 'Expected', 'Outcome', 'Stage', 'Reasons', 'Question', 'First rel. rank', 'Context recall', 'Top retrieved', 'Answer', 'Claims'],
      shown.map(c => [el('span', { class: 'mono', text: c.caseId }), c.category.toLowerCase().replace(/_/g, ' '), c.split === 'HELD_OUT' ? 'held-out' : 'calibration',
        c.behavior.toLowerCase(), badge(c.outcome, OUTCOME_BADGE[c.outcome]), c.failureStage === 'NONE' ? '–' : c.failureStage.toLowerCase(),
        c.reasons.join(', ') || '–', c.turns.join(' → '), c.firstRelevantRank === null ? '–' : String(c.firstRelevantRank),
        c.contextRecall === null ? '–' : fmtRate(c.contextRecall),
        (c.retrieval || []).slice(0, 3).map(x => `${x.rank}. ${x.section}${x.relevant ? ' ✓' : ''}${x.selected ? '' : ' (filtered)'}`).join('; ') || '–',
        c.answer || (r.mode === 'RETRIEVAL' ? 'not generated' : '–'), caseClaims(c)]),
      { right: [8, 9], wrap: [6, 7, 10, 11, 12], empty: 'Every case passed.' })));
    wrap.appendChild(caseCard);
  }

  /** Per-case claim summary: the verdict, then every statement that was not fully supported. */
  function caseClaims(c) {
    const v = c.verification;
    if (!v) return '–';
    const parts = [verificationBadge(v) || badge(v.status === 'NOT_APPLICABLE' ? 'No claims' : v.status, 'neutral')];
    (v.claims || []).filter(x => x.outcome !== 'SUPPORTED').forEach(x => {
      const [label] = OUTCOME_LABEL[x.outcome] || [x.outcome];
      parts.push(el('div', { class: 'claim-line', text: `${label}: ${x.text}${x.explanation ? ' — ' + x.explanation : ''}` }));
    });
    return el('div', null, parts);
  }

  async function compareEvaluations() {
    const baseline = $('eval-baseline').value, candidate = $('eval-candidate').value;
    if (!baseline || !candidate) { toast('Run at least two evaluations to compare', true); return; }
    let c;
    try {
      c = await api(`/api/evaluations/compare?baseline=${encodeURIComponent(baseline)}&candidate=${encodeURIComponent(candidate)}`);
    } catch (e) { toast(e.message, true); return; }
    const box = clear($('eval-comparison'));
    const card = el('div', { class: 'card' });
    const verdictCls = c.verdict === 'PASS' ? 'ok' : c.verdict === 'REGRESSION' ? 'bad' : 'warn';
    card.appendChild(el('div', { class: 'card-head' }, [el('h3', { text: 'Comparison' }),
      el('span', null, [badge(c.verdict, verdictCls), c.regressedGroups.length ? ' ' + c.regressedGroups.join(', ').toLowerCase() : ''])]));
    card.appendChild(el('p', { class: 'card-sub', text: `${runName(c.baseline)} → ${runName(c.candidate)} · ${c.commonCases} common cases` }));
    if (c.warnings.length) card.appendChild(el('ul', { class: 'eval-warnings' }, c.warnings.map(w => el('li', { text: w }))));
    const SCORES = ['mrr', 'factScore'];   // 0-1 scores, not percentages of cases
    const fmtV = (v, unit, metric) => v === null || v === undefined ? '–' : SCORES.includes(metric) ? num(v) : unit === 'rate' ? fmtRate(v) : fmtDec(v, 4);
    card.appendChild(el('div', { class: 'table-scroll' }, table(['Group', 'Metric', 'Baseline', 'Candidate', 'Change', 'Allowed worsening', 'Result'],
      c.metrics.map(x => [x.group.toLowerCase(), x.metric, fmtV(x.baseline, x.unit, x.metric), fmtV(x.candidate, x.unit, x.metric),
        x.delta === null ? '–' : SCORES.includes(x.metric) ? (x.delta > 0 ? '+' : '') + num(x.delta) : (x.unit === 'rate' ? (x.delta > 0 ? '+' : '') + fmtDec(x.delta * 100, 1) + ' pts' : (x.delta > 0 ? '+' : '') + fmtDec(x.delta, 1) + '%'),
        SCORES.includes(x.metric) ? num(x.tolerance) : x.unit === 'rate' ? fmtDec(x.tolerance * 100, 1) + ' pts' : fmtDec(x.tolerance, 0) + '%',
        x.regression ? badge('regression', 'bad') : badge('ok', 'ok')]),
      { right: [2, 3, 4, 5] })));
    if (c.configChanges.length) {
      card.appendChild(el('h3', { text: 'Configuration changes' }));
      card.appendChild(table(['Setting', 'Baseline', 'Candidate'], c.configChanges.map(x => [x.key, String(x.baseline), String(x.candidate)])));
    }
    const changes = c.caseRegressions.map(x => [el('span', { class: 'mono', text: x.caseId }), x.category, badge('regressed', 'bad'), `${x.baselineOutcome} → ${x.candidateOutcome}`, x.candidateReasons || '–'])
      .concat(c.caseImprovements.map(x => [el('span', { class: 'mono', text: x.caseId }), x.category, badge('improved', 'ok'), `${x.baselineOutcome} → ${x.candidateOutcome}`, '–']));
    card.appendChild(el('h3', { text: 'Case changes' }));
    card.appendChild(table(['Case', 'Category', 'Change', 'Outcome', 'Candidate reasons'], changes, { wrap: [4], empty: 'No case changed outcome.' }));
    box.appendChild(card);
  }

  // ---------- composer ----------
  function autoGrow() {
    const t = $('message-input');
    t.style.height = 'auto';
    t.style.height = Math.min(160, t.scrollHeight) + 'px';
    $('char-count').textContent = `${t.value.length} / 2000`;
  }

  // ---------- init ----------
  function init() {
    document.querySelectorAll('.nav-item').forEach(b => b.addEventListener('click', () => showView(b.dataset.view)));
    $('new-conversation').addEventListener('click', newConversation);
    $('clear-conversation').addEventListener('click', clearConversation);
    $('delete-conversation').addEventListener('click', deleteConversation);
    $('composer').addEventListener('submit', ev => { ev.preventDefault(); sendMessage(); });
    $('message-input').addEventListener('input', autoGrow);
    $('message-input').addEventListener('keydown', ev => {
      if (ev.key === 'Enter' && !ev.shiftKey) { ev.preventDefault(); sendMessage(); }
    });
    document.querySelectorAll('.seg').forEach(b => b.addEventListener('click', () => {
      setUsageScope(b.dataset.scope);
      loadUsage();
    }));
    $('refresh-usage').addEventListener('click', loadUsage);
    $('search-form').addEventListener('submit', runSearch);
    $('reindex').addEventListener('click', reindex);
    $('run-experiment').addEventListener('click', runExperiment);
    $('eval-start').addEventListener('click', startEvaluation);
    $('eval-refresh').addEventListener('click', loadEvaluation);
    $('eval-compare').addEventListener('click', compareEvaluations);

    $('auth-form').addEventListener('submit', submitAuth);
    $('auth-switch').addEventListener('click', () => setAuthMode(state.authMode === 'login' ? 'signup' : 'login'));
    $('logout').addEventListener('click', logout);

    renderMessages();
    loadConfig().then(restoreSession);
  }

  document.addEventListener('DOMContentLoaded', init);
})();
