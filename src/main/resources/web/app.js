/* ==========================================================================
   医学装备科备件调拨系统 · 工作台脚本（视觉骨架阶段）
   --------------------------------------------------------------------------
   骨架阶段只做三件事：
     1. 抽屉开合（窄屏下右栏草稿表降级为抽屉）与勾选交互；
     2. 机检模式（?audit=1）：在页面内算出横向溢出、元素重叠与七态齐备情况，
        写入 #audit-out，供 scripts/capture-workbench.mjs 读取成证据；
     3. 不接任何业务逻辑 —— 取数、判定、递交在后续任务里接。

   纪律：脚本内不出现裸色值 / 裸字号 / 裸间距（机检 scripts/check-tokens.mjs）。
   ========================================================================== */

(function () {
  'use strict';

  /* 窄屏断点：与 workbench.css 的抽屉断点保持一致 */
  var DRAWER_MQ = '(max-width: 768px)';

  var body = document.body;
  var toggleBtn = document.querySelector('[data-action="toggle-draft"]');
  var checkAllBtn = document.querySelector('[data-action="check-all"]');
  var composer = document.getElementById('composer');

  /* ------------------------------------------------------------ 抽屉开合 */

  function isDrawerMode() {
    return window.matchMedia(DRAWER_MQ).matches;
  }

  function toggleDraft() {
    if (!isDrawerMode()) {
      var panel = document.getElementById('draft-panel');
      if (panel) {
        panel.scrollIntoView({ block: 'nearest' });
        var first = panel.querySelector('input.check:not([disabled])');
        if (first) first.focus();
      }
      return;
    }
    var open = body.classList.toggle('is-draft-open');
    if (toggleBtn) toggleBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
  }

  if (toggleBtn) toggleBtn.addEventListener('click', toggleDraft);

  /* ------------------------------------------------------------ 勾选交互 */

  function refreshSummary() {
    // 真实数据层接管计数（服务端草稿 + 确认记录）；旧骨架回退保留。
    if (typeof WB !== 'undefined' && WB && WB.refreshSummary) {
      WB.refreshSummary();
      return;
    }
    var boxes = document.querySelectorAll('#draft-panel input.check');
    var enabled = 0;
    var checked = 0;
    Array.prototype.forEach.call(boxes, function (box) {
      if (box.disabled) return;
      enabled += 1;
      if (box.checked) checked += 1;
    });
    var counter = document.querySelector('.draft__count');
    if (counter) {
      counter.textContent = '共 ' + enabled + ' 条 · 已确认 ' + checked + ' 条 · 待确认 '
        + (enabled - checked) + ' 条';
    }
  }

  if (checkAllBtn) {
    checkAllBtn.addEventListener('click', function () {
      var boxes = document.querySelectorAll('#draft-panel input.check:not([disabled])');
      var allChecked = true;
      Array.prototype.forEach.call(boxes, function (box) {
        if (!box.checked) allChecked = false;
      });
      var next = !allChecked;
      Array.prototype.forEach.call(boxes, function (box) {
        box.checked = next;
      });
      refreshSummary();
      // 全部勾选/取消也要落到服务端确认记录（递交闸门读的是服务端状态）。
      if (typeof WB !== 'undefined' && WB && WB.confirmAll) {
        WB.confirmAll(next);
      }
    });
  }

  var draftPanel = document.getElementById('draft-panel');
  if (draftPanel) {
    draftPanel.addEventListener('change', function (event) {
      var target = event.target;
      if (target && target.classList && target.classList.contains('check')) {
        var tr = target.closest('tr');
        if (tr) tr.classList.toggle('is-selected', target.checked);
        refreshSummary();
      }
    });
  }

  refreshSummary();

  /* ------------------------------------------------------------ 提问条 */

  if (composer) {
    composer.addEventListener('submit', function (event) {
      event.preventDefault();
      var input = document.getElementById('ask');
      var question = input ? input.value.trim() : '';
      if (!question) return;
      if (input) input.value = '';
      if (typeof WB !== 'undefined' && WB && WB.askFollowup) {
        WB.askFollowup(question);
      }
    });
  }

  /* ========================================================== 真实数据层
     工作台四态接真实路径（Task 12）：
     - 满数据：/api/state → 对话栏逐条结论（带出处）+ 草稿表真实行；
     - 空态：无线程且无待办 → 图标 + 说明 + 「手工录入备件需求」入口；
     - 错态：真实 HttpProblem（轮询失败 / 取数失败）→ problemSlug 中文文案 + 重试；
     - 加载态：真实请求在途 → aria-busy + 递交按钮禁用。
     勾选确认 / 模式切换 / 递交 / 追问 / 轮询重试全部走真实 API。 */

  var WB = (function () {
    var activeThreadId = null;
    var lastState = null;

    /* 拒判码 → 窗口中文文案与责任岗位（与后端 RejectTaxonomy 同口径，不用研发黑话）。 */
    var REASON_ZH = {
      BINDING_CONFIRMED: '可用',
      SKU_LEADING_ZERO_LOST: '件号前导零丢失',
      MISSING_ON_HAND: '在库量为空',
      RESERVED_MISSING: '占用量未维护',
      DIRTY_ON_HAND: '在库量为负',
      ASSET_MISMATCH: '资产编号不符',
      WO_MISMATCH: '工单号不符',
      SERIAL_MISMATCH: '序列号不符',
      MODEL_SUFFIX_MISMATCH: '机型后缀不符',
      NO_AVAILABLE_QTY: '可用量为零',
      INSUFFICIENT_QTY: '数量不够',
      SKU_NOT_FOUND: '导出里没有这个件号',
      AMBIGUOUS_SKU: '件号多候选',
      WARRANTY_RANGE_MISSING: '保修判不了',
      NOT_FETCHED: '取数失败未取到',
      UNVERIFIED_COMPAT: '替代件兼容证据不足',
      INCOMPATIBLE: '替代件有反例',
      STOCK_CONFLICT: '三源库存不一致',
      DIRTY_RESERVED: '库存占用异常',
      ETA_INVALID: '在途单缺到货日期',
      NEED_SUBSTITUTE: '需替代件选型',
      WAIT_IN_TRANSIT: '在途可等'
    };
    var REASON_OWNER = {
      MISSING_ON_HAND: '请库管补齐',
      RESERVED_MISSING: '请库管补齐',
      SKU_LEADING_ZERO_LOST: '请库管重导',
      DIRTY_ON_HAND: '请库管核对',
      DIRTY_RESERVED: '请库管核对',
      STOCK_CONFLICT: '请库管/信息科核对',
      ASSET_MISMATCH: '请工程师核对设备台账',
      WO_MISMATCH: '请工程师核对工单归属',
      SERIAL_MISMATCH: '请工程师核对台账',
      MODEL_SUFFIX_MISMATCH: '请人工选型',
      NO_AVAILABLE_QTY: '请备件管理员选替代件',
      INSUFFICIENT_QTY: '请拆单或换库位',
      NEED_SUBSTITUTE: '请备件管理员选型',
      UNVERIFIED_COMPAT: '请备件管理员选型',
      INCOMPATIBLE: '请备件管理员重新选型',
      ETA_INVALID: '请核对在途单',
      WARRANTY_RANGE_MISSING: '请人工核对合同',
      NOT_FETCHED: '请稍后重试或找信息科',
      WAIT_IN_TRANSIT: '请决定等不等',
      SKU_NOT_FOUND: '请确认导出覆盖范围',
      AMBIGUOUS_SKU: '请人工选型',
      BINDING_CONFIRMED: '可勾选后递交'
    };

    function el(id) { return document.getElementById(id); }

    function esc(s) {
      return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
        return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
      });
    }

    function api(path, method, body) {
      var opts = { method: method || 'GET', headers: {} };
      if (body) {
        opts.headers['Content-Type'] = 'application/json';
        opts.body = JSON.stringify(body);
      }
      return fetch(path, opts).then(function (resp) {
        return resp.json().catch(function () { return null; }).then(function (data) {
          if (!resp.ok) {
            var err = new Error((data && data.title) || ('请求失败（' + resp.status + '）'));
            err.problem = data || {
              title: '请求失败', detail: String(resp.status),
              hint: '请重试；持续失败请联系信息科检查服务是否在跑',
              problemSlug: 'local.http-' + resp.status
            };
            throw err;
          }
          return data;
        });
      });
    }

    function toast(msg, kind) {
      var t = el('toast');
      if (!t) return;
      t.textContent = msg;
      t.className = 'toast' + (kind ? ' toast--' + kind : '');
      t.hidden = false;
      clearTimeout(t._timer);
      t._timer = setTimeout(function () { t.hidden = true; }, 5000);
    }

    function showError(problem) {
      var banner = el('error-banner');
      if (!banner || !problem) return;
      el('error-title').textContent = problem.title || '出错了';
      el('error-body').textContent =
        (problem.detail || '') + (problem.hint ? ' · ' + problem.hint : '');
      el('error-slug').textContent = '错误码 ' + (problem.problemSlug || 'unknown');
      banner.hidden = false;
    }

    function hideError() {
      var b = el('error-banner');
      if (b) b.hidden = true;
    }

    function setBusy(busy) {
      var wb = el('workbench');
      if (wb) wb.setAttribute('aria-busy', busy ? 'true' : 'false');
      var submitBtn = document.querySelector('[data-action="submit"]');
      if (submitBtn) {
        submitBtn.disabled = busy;
        if (busy) {
          submitBtn.setAttribute('aria-busy', 'true');
          // 进度提示：递交中按钮文案换成「递交中…」，完成后还原。
          if (!submitBtn.hasAttribute('data-label')) {
            submitBtn.setAttribute('data-label', submitBtn.textContent.trim());
          }
          submitBtn.textContent = '递交中…';
        } else {
          submitBtn.removeAttribute('aria-busy');
          var original = submitBtn.getAttribute('data-label');
          if (original) {
            submitBtn.textContent = original;
            submitBtn.removeAttribute('data-label');
          }
        }
      }
    }

    function verdictTagClass(c) {
      if (c.verdict === 'ACCEPT') return 'tag--available';
      if (c.verdict === 'REJECT') return 'tag--rejected';
      return 'tag--pending';
    }

    function verdictTagIcon(c) {
      if (c.verdict === 'ACCEPT') return 'i-check-circle';
      if (c.verdict === 'REJECT') return 'i-x-circle';
      return 'i-alert-triangle';
    }

    function firstSource(c) {
      var refs = c.evidenceRefs || [];
      if (!refs.length) return null;
      var r = refs[0];
      var where = r.sourceFile || '';
      if (r.row > 0) where += ' 第 ' + r.row + ' 行';
      return { text: (r.field || '出处') + ' · ' + where, count: refs.length };
    }

    /* ---- 对话栏：逐条结论（它查到的） ---- */
    function renderFindings(thread) {
      var chat = el('chat');
      if (!chat) return;
      var draft = thread && thread.draft;
      if (!draft || !draft.conclusions || !draft.conclusions.length) {
        chat.innerHTML = '';
        return;
      }
      var items = draft.conclusions.map(function (c) {
        var src = firstSource(c);
        return '<li class="finding__item">'
          + '<span class="tag ' + verdictTagClass(c) + '">'
          + '<svg class="icon" aria-hidden="true"><use href="#' + verdictTagIcon(c) + '"></use></svg>'
          + esc(c.verdict === 'ACCEPT' ? '可用' : (c.verdict === 'REJECT' ? '拒判' : '待人工'))
          + '</span>'
          + (c.warrantyState === '保外'
            ? '<span class="tag tag--cost-risk tag--sm">保外风险</span>' : '')
          + '<span class="finding__text"><b class="mono">' + esc(c.sku) + '</b> ×'
          + esc(c.demandQty) + ' · ' + esc(c.detail || '')
          + (c.missingFields && c.missingFields.length
            ? '（缺字段：' + esc(c.missingFields.join('、')) + '）' : '')
          + (c.dirtyFields && c.dirtyFields.length
            ? '（脏字段：' + esc(c.dirtyFields.join('、')) + '）' : '')
          + '</span>'
          + (src ? '<a class="finding__src" href="#draft-rows" title="'
            + esc(src.count > 1 ? ('另有 ' + (src.count - 1) + ' 条出处') : '') + '">'
            + '<svg class="icon" aria-hidden="true"><use href="#i-link"></use></svg>'
            + esc(src.text) + (src.count > 1 ? ' 等 ' + src.count + ' 条' : '') + '</a>' : '')
          + '</li>';
      }).join('');
      chat.innerHTML = '<article class="msg msg--agent">'
        + '<div class="msg__meta"><span class="msg__who">'
        + '<svg class="icon" aria-hidden="true"><use href="#i-package"></use></svg>'
        + '备件调拨助手 · ' + esc(thread.woNo || '') + '</span>'
        + '<span class="msg__time">取数 ' + esc(draft.conclusions.length) + ' 件</span></div>'
        + '<ul class="finding" role="list">' + items + '</ul></article>';
    }

    function appendUserMsg(question) {
      var chat = el('chat');
      if (!chat) return;
      var article = document.createElement('article');
      article.className = 'msg msg--user';
      article.innerHTML = '<div class="msg__meta"><span class="msg__who">'
        + '<svg class="icon" aria-hidden="true"><use href="#i-user"></use></svg>维修工程师</span>'
        + '<span class="msg__time">' + new Date().toTimeString().slice(0, 5) + '</span></div>'
        + '<p class="msg__body">' + esc(question) + '</p>';
      chat.appendChild(article);
    }

    /* ---- 草稿面板：真实行 + 勾选 + 拒判清单 ---- */
    function renderDraft(thread) {
      var tbody = el('draft-rows');
      var draftEmpty = el('draft-empty');
      var tableWrap = document.querySelector('.table-wrap');
      var rejectSection = el('reject-section');
      var draft = thread && thread.draft;

      if (!draft || !draft.conclusions || !draft.conclusions.length) {
        if (tbody) tbody.innerHTML = '';
        if (tableWrap) tableWrap.hidden = true;
        if (draftEmpty) draftEmpty.hidden = false;
        if (rejectSection) rejectSection.hidden = true;
        var noEl = el('draft-no');
        if (noEl) noEl.textContent = '—';
        refreshSummary();
        return;
      }
      if (tableWrap) tableWrap.hidden = false;
      if (draftEmpty) draftEmpty.hidden = true;
      var noEl2 = el('draft-no');
      if (noEl2) noEl2.textContent = draft.draftNo || '—';

      var confBySku = {};
      (thread.confirmations || []).forEach(function (c) { confBySku[c.sku] = c; });

      var rows = draft.conclusions.map(function (c) {
        var conf = confBySku[c.sku] || {};
        var checked = conf.state === 'CONFIRMED';
        var costChecked = !!conf.costConfirmed;
        var disabled = c.verdict !== 'ACCEPT';
        var outWarranty = c.warrantyState === '保外';
        var src = firstSource(c);
        var warrantyTag = c.warrantyState === '保内'
          ? '<span class="tag tag--available tag--sm">保内</span>'
          : (outWarranty
            ? '<span class="tag tag--cost-risk tag--sm">保外</span>'
            : '<span class="tag tag--pending tag--sm">保修待确认</span>');
        return '<tr data-sku="' + esc(c.sku) + '">'
          + '<td class="col-check">'
          + '<input class="check" type="checkbox" data-role="confirm"'
          + (disabled ? ' disabled' : '') + (checked ? ' checked' : '')
          + ' aria-label="确认条目 ' + esc(c.sku) + '">'
          + (outWarranty && !disabled
            ? '<label class="cost-check"><input type="checkbox" data-role="cost"'
              + (costChecked ? ' checked' : '') + '> 成本确认</label>' : '')
          + '</td>'
          + '<td class="mono">' + esc(c.sku) + '</td>'
          + '<td class="col-opt">' + esc(c.location || '—') + '</td>'
          + '<td class="num">' + esc(c.demandQty) + '</td>'
          + '<td class="num num-strong">'
          + (c.availableQty == null ? '—' : esc(c.availableQty)) + '</td>'
          + '<td class="col-opt">' + warrantyTag + '</td>'
          + '<td><span class="tag tag--sm ' + verdictTagClass(c) + '">'
          + esc(c.verdict === 'ACCEPT' ? '可用'
            : (REASON_ZH[c.reason] || c.reason || c.verdict))
          + '</span><div class="cell-detail">' + esc(c.detail || '') + '</div></td>'
          + '<td>' + (src
            ? '<a class="src-link" href="#chat" title="' + esc(src.count > 1 ? '共 ' + src.count + ' 条出处' : '') + '">'
            + esc(src.text) + (src.count > 1 ? ' 等' : '') + '</a>'
            : '—') + '</td>'
          + '</tr>';
      }).join('');
      if (tbody) tbody.innerHTML = rows;

      // 拒判与待人工清单（下一步该找谁）。
      var rejects = draft.conclusions.filter(function (c) { return c.verdict !== 'ACCEPT'; });
      if (rejectSection) {
        rejectSection.hidden = rejects.length === 0;
        var countEl = el('reject-count');
        if (countEl) countEl.textContent = '拒判与待人工处理 ' + rejects.length + ' 条';
        var listEl = el('reject-list');
        if (listEl) {
          listEl.innerHTML = rejects.map(function (c) {
            var src2 = firstSource(c);
            return '<li class="reject__item">'
              + '<span class="mono reject__sku">' + esc(c.sku) + '</span>'
              + '<span class="reject__reason">'
              + esc((REASON_ZH[c.reason] ? REASON_ZH[c.reason] + '：' : '')
                + (c.detail || '判不了'))
              + '</span>'
              + '<span class="reject__who">' + esc(rejectWho(c)) + '</span>'
              + (src2 ? '<a class="src-link" href="#chat">' + esc(src2.text) + '</a>' : '')
              + '</li>';
          }).join('');
        }
      }
      refreshSummary();
    }

    function rejectWho(c) {
      // 责任岗位来自拒判码映射（与后端 RejectTaxonomy.owner 同口径）。
      return REASON_OWNER[c.reason] || '请工程师复核';
    }

    /* ---- 顶栏与计数 ---- */
    function refreshSummary() {
      var counter = el('draft-count');
      var draft = lastState && lastState.activeThread && lastState.activeThread.draft;
      var badge = el('draft-badge');
      if (!draft || !draft.conclusions) {
        if (counter) counter.innerHTML = '共 0 条 · 已确认 <b>0</b> 条 · 待确认 <b>0</b> 条 · 拒判 <b>0</b> 条';
        if (badge) badge.textContent = '0';
        return;
      }
      var confBySku = {};
      ((lastState.activeThread.confirmations) || []).forEach(function (c) { confBySku[c.sku] = c; });
      var enabled = 0, checked = 0, rejected = 0;
      draft.conclusions.forEach(function (c) {
        if (c.verdict !== 'ACCEPT') { rejected += 1; return; }
        enabled += 1;
        if ((confBySku[c.sku] || {}).state === 'CONFIRMED') checked += 1;
      });
      if (counter) {
        counter.innerHTML = '共 ' + draft.conclusions.length + ' 条 · 已确认 <b>' + checked
          + '</b> 条 · 待确认 <b>' + (enabled - checked) + '</b> 条 · 拒判 <b>' + rejected + '</b> 条';
      }
      if (badge) badge.textContent = String(enabled - checked);
      var topCounter = el('topbar-counter');
      if (topCounter) topCounter.textContent = '待确认 ' + (enabled - checked) + ' · 拒判 ' + rejected;
    }

    function renderTopbar(state) {
      var thread = state.activeThread;
      var woEl = el('ctx-wo');
      var assetEl = el('ctx-asset');
      if (woEl) woEl.textContent = thread && thread.woNo ? thread.woNo : '—';
      if (assetEl) {
        assetEl.textContent = thread && thread.assetNo
          ? ('资产 ' + thread.assetNo + ' · ' + (thread.modeZh || ''))
          : '尚未选择工单';
      }
      var mode = thread ? thread.mode : 'PLAN';
      Array.prototype.forEach.call(
        document.querySelectorAll('.mode-btn'), function (btn) {
          var selected = btn.getAttribute('data-mode') === mode;
          btn.classList.toggle('is-selected', selected);
          btn.setAttribute('aria-pressed', selected ? 'true' : 'false');
        });
    }

    /* ---- 待办工单与错态（真实轮询结果） ---- */
    function renderPoll(poll) {
      var box = el('pending-orders');
      var list = el('pending-orders-list');
      if (!poll) { if (box) box.hidden = true; return; }
      if (!poll.ok) {
        if (box) box.hidden = true;
        showError({
          title: poll.title || '工单轮询失败',
          detail: poll.detail || '',
          hint: poll.hint || '',
          problemSlug: poll.problemSlug || 'poll.failed'
        });
        return;
      }
      var orders = poll.orders || [];
      if (list) {
        list.innerHTML = orders.map(function (o) {
          return '<li class="chip">' + esc(o.woNo) + ' · ' + esc(o.assetNo || '')
            + (o.model ? ' · ' + esc(o.model) : '') + '</li>';
        }).join('');
      }
      if (box) box.hidden = orders.length === 0;
    }

    function renderEmpty(show) {
      var empty = el('empty-state');
      if (empty) empty.hidden = !show;
    }

    /* ---- 刷新 ---- */
    function refresh() {
      setBusy(true);
      return api('/api/state').then(function (state) {
        lastState = state;
        hideError();
        renderTopbar(state);
        renderPoll(state.poll);
        var threads = state.threads || [];
        if (state.activeThread && state.activeThread.threadId) {
          activeThreadId = state.activeThread.threadId;
        }
        renderFindings(state.activeThread);
        renderDraft(state.activeThread);
        renderEmpty(threads.length === 0);
      }).catch(function (e) {
        showError(e.problem || {
          title: '工作台加载失败', detail: e.message,
          hint: '请重试；持续失败请联系信息科', problemSlug: 'local.fetch-failed'
        });
      }).then(function () {
        setBusy(false);
      });
    }

    /* ---- 动作 ---- */
    function confirmSku(sku, checked, costConfirmed) {
      if (!activeThreadId) return Promise.resolve();
      return api('/api/threads/' + activeThreadId + '/confirm', 'POST', {
        sku: sku, checked: checked, costConfirmed: !!costConfirmed, operator: '窗口用户'
      }).then(function () { return refresh(); });
    }

    function confirmAll(next) {
      if (!activeThreadId || !lastState || !lastState.activeThread) return;
      var draft = lastState.activeThread.draft;
      if (!draft || !draft.conclusions) return;
      var accepts = draft.conclusions.filter(function (c) { return c.verdict === 'ACCEPT'; });
      var chain = Promise.resolve();
      accepts.forEach(function (c) {
        var row = document.querySelector('#draft-rows tr[data-sku="' + c.sku + '"]');
        var costBox = row ? row.querySelector('[data-role="cost"]') : null;
        chain = chain.then(function () {
          return confirmSku(c.sku, next, costBox ? costBox.checked : false);
        });
      });
      chain.then(function () {
        toast(next ? ('已勾选 ' + accepts.length + ' 条，可递交' ) : '已取消全部勾选', next ? 'ok' : 'warn');
      });
    }

    function submitDraft() {
      if (!activeThreadId) {
        toast('请先发起一条备件需求', 'warn');
        return;
      }
      setBusy(true);
      fetch('/api/threads/' + activeThreadId + '/submit', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ operator: '窗口用户' })
      }).then(function (resp) {
        return resp.json().catch(function () { return null; }).then(function (data) {
          return { ok: resp.ok, data: data || {} };
        });
      }).then(function (r) {
        var result = r.data;
        if (result.submitted) {
          toast('递交成功，回执号 ' + result.receiptNo, 'ok');
        } else {
          var why = result.rejectionReason
            || (result.gate && result.gate.reason)
            || '请先在右侧草稿逐条勾选';
          toast('递交未完成：' + why, 'warn');
          showError({
            title: '递交未完成', detail: why,
            hint: '逐条勾选草稿条目；保外条目需二次确认成本；切到「递交」模式后重试',
            problemSlug: 'gate.closed'
          });
        }
        return refresh();
      }).catch(function (e) {
        toast('递交请求失败：' + e.message + '，可重试', 'err');
      }).then(function () {
        setBusy(false);
      });
    }

    function switchMode(mode) {
      if (!activeThreadId) {
        toast('请先发起一条备件需求', 'warn');
        return;
      }
      api('/api/threads/' + activeThreadId + '/mode', 'POST', { mode: mode })
        .then(function () {
          var zh = mode === 'ASK' ? '查' : (mode === 'PLAN' ? '起草' : '递交');
          toast('已切换到「' + zh + '」模式', 'ok');
          return refresh();
        })
        .catch(function (e) { showError(e.problem); });
    }

    function askFollowup(question) {
      if (!activeThreadId) {
        toast('请先发起一条备件需求，再追问', 'warn');
        return;
      }
      appendUserMsg(question);
      api('/api/threads/' + activeThreadId + '/followup', 'POST', { question: question })
        .then(function () {
          toast('追问已留痕；结论以右侧草稿为准（追问不重复取数）', 'ok');
          return refresh();
        })
        .catch(function (e) { showError(e.problem); });
    }

    function toggleManual(show) {
      var form = el('manual-form');
      if (!form) return;
      form.hidden = !show;
      if (show) {
        var first = form.querySelector('input[name="woNo"]');
        if (first) first.focus();
      }
    }

    function addManualItem() {
      var wrap = el('manual-items');
      if (!wrap) return;
      var proto = wrap.querySelector('.manual-form__item');
      if (!proto) return;
      var clone = proto.cloneNode(true);
      Array.prototype.forEach.call(clone.querySelectorAll('input'), function (input) {
        if (input.name === 'sku') input.value = '';
        if (input.name === 'qty') input.value = '1';
      });
      wrap.appendChild(clone);
    }

    function submitManual(form) {
      var data = new FormData(form);
      var items = [];
      Array.prototype.forEach.call(form.querySelectorAll('.manual-form__item'), function (row) {
        var sku = (row.querySelector('[name="sku"]') || {}).value;
        var qty = parseInt((row.querySelector('[name="qty"]') || {}).value, 10);
        if (sku && sku.trim()) {
          items.push({ sku: sku.trim(), qty: qty > 0 ? qty : 1 });
        }
      });
      if (!items.length) {
        toast('请至少填一个备件料号', 'warn');
        return;
      }
      var body = {
        woNo: (data.get('woNo') || '').toString().trim(),
        assetNo: (data.get('assetNo') || '').toString().trim(),
        serialNo: (data.get('serialNo') || '').toString().trim(),
        model: (data.get('model') || '').toString().trim(),
        suffix: (data.get('suffix') || '').toString().trim(),
        faultDate: (data.get('faultDate') || '').toString().trim(),
        warehouse: (data.get('warehouse') || '').toString().trim(),
        items: items
      };
      if (!body.woNo || !body.assetNo) {
        toast('工单号与资产编号必填', 'warn');
        return;
      }
      setBusy(true);
      api('/api/threads', 'POST', body).then(function (thread) {
        activeThreadId = thread.threadId;
        toggleManual(false);
        toast('判定完成，结论与草稿已更新', 'ok');
        return refresh();
      }).catch(function (e) {
        showError(e.problem);
        toast('发起判定失败：' + ((e.problem && e.problem.title) || e.message), 'err');
      }).then(function () {
        setBusy(false);
      });
    }

    /* ---- 事件绑定（委托） ---- */
    document.addEventListener('click', function (ev) {
      var btn = ev.target.closest ? ev.target.closest('[data-action]') : null;
      if (!btn) return;
      var action = btn.getAttribute('data-action');
      if (action === 'open-manual') toggleManual(true);
      else if (action === 'close-manual') toggleManual(false);
      else if (action === 'add-item') addManualItem();
      else if (action === 'retry-poll') {
        api('/api/poll', 'POST').then(function () { return refresh(); })
          .catch(function (e) { showError(e.problem); });
      } else if (action === 'mode') switchMode(btn.getAttribute('data-mode'));
      else if (action === 'submit') submitDraft();
    });

    var draftTbody = el('draft-rows');
    if (draftTbody) {
      draftTbody.addEventListener('change', function (ev) {
        var input = ev.target;
        if (!input || !input.closest) return;
        var tr = input.closest('tr');
        if (!tr) return;
        var sku = tr.getAttribute('data-sku');
        var role = input.getAttribute('data-role');
        if (!sku || !role) return;
        var confirmBox = tr.querySelector('[data-role="confirm"]');
        var costBox = tr.querySelector('[data-role="cost"]');
        confirmSku(sku,
          role === 'confirm' ? input.checked : !!(confirmBox && confirmBox.checked),
          costBox ? costBox.checked : false);
      });
    }

    var manualForm = el('manual-form');
    if (manualForm) {
      manualForm.addEventListener('submit', function (ev) {
        ev.preventDefault();
        submitManual(manualForm);
      });
    }

    /* 键盘可达（Task 42）：Esc 关闭手工录入抽屉 / 收起草稿面板；
       勾选与递交本身走原生控件（checkbox 空格切换、按钮 Enter/Space），
       Tab 顺序 = DOM 顺序，focus-visible 样式在 workbench.css。 */
    document.addEventListener('keydown', function (ev) {
      if (ev.key !== 'Escape' && ev.key !== 'Esc') return;
      var form = el('manual-form');
      if (form && !form.hidden) {
        toggleManual(false);
        var openBtn = document.querySelector('[data-action="open-manual"]');
        if (openBtn) openBtn.focus();
        return;
      }
      var toggleBtn = document.querySelector('[data-action="toggle-draft"]');
      if (toggleBtn && toggleBtn.getAttribute('aria-expanded') === 'true') {
        toggleBtn.click();
        toggleBtn.focus();
      }
    });
    // 键盘可达记录（Task 42）：?audit=1 自检读取此标志。
    window.__wbEscHandler = true;

    refresh();

    return {
      refresh: refresh,
      refreshSummary: refreshSummary,
      confirmAll: confirmAll,
      askFollowup: askFollowup
    };
  })();

  /* -------------------------------------------------------------- 机检 */

  function describe(el) {
    var id = el.id ? '#' + el.id : '';
    var cls = el.className && typeof el.className === 'string'
      ? '.' + el.className.trim().split(/\s+/).join('.')
      : '';
    return el.tagName.toLowerCase() + id + cls;
  }

  function rectOf(el) {
    var r = el.getBoundingClientRect();
    return {
      top: r.top,
      left: r.left,
      right: r.right,
      bottom: r.bottom,
      width: r.width,
      height: r.height,
    };
  }

  function intersectArea(a, b) {
    var w = Math.min(a.right, b.right) - Math.max(a.left, b.left);
    var h = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
    if (w <= 0 || h <= 0) return 0;
    return w * h;
  }

  function inScrollable(el) {
    var node = el.parentElement;
    while (node && node !== document.body) {
      var style = window.getComputedStyle(node);
      if (style && (style.overflowX === 'auto' || style.overflowX === 'scroll')) return true;
      node = node.parentElement;
    }
    return false;
  }

  /* 找出把内容裁掉的祖先，并区分「可横向滚动（表格区，设计如此）」与
     「溢出被 hidden 裁掉（真缺陷，看不到也够不着）」 */
  function clipperOf(el) {
    var node = el.parentElement;
    while (node && node !== document.body) {
      var style = window.getComputedStyle(node);
      if (style && (style.overflowX === 'auto' || style.overflowX === 'scroll'
        || style.overflowX === 'hidden' || style.overflowX === 'clip')) {
        return { node: node, scrollable: style.overflowX === 'auto' || style.overflowX === 'scroll' };
      }
      node = node.parentElement;
    }
    return null;
  }

  function stylesheetText() {
    var parts = [];
    Array.prototype.forEach.call(document.styleSheets, function (sheet) {
      var rules;
      try {
        rules = sheet.cssRules;
      } catch (err) {
        return;
      }
      if (!rules) return;
      Array.prototype.forEach.call(rules, function (rule) {
        parts.push(rule.cssText || '');
      });
    });
    return parts.join('\n');
  }

  function audit() {
    var doc = document.documentElement;
    var clientWidth = doc.clientWidth;
    var scrollWidth = doc.scrollWidth;

    var offenders = [];
    Array.prototype.forEach.call(document.querySelectorAll('body *'), function (el) {
      var style = window.getComputedStyle(el);
      if (!style || style.display === 'none' || style.visibility === 'hidden') return;
      if (style.position === 'fixed') return;
      var r = el.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) return;
      if (r.right > clientWidth + 1 || r.left < -1) {
        if (inScrollable(el)) return;
        offenders.push(describe(el) + ' → ' + Math.round(r.left) + '..' + Math.round(r.right));
      }
    });

    var overlapTargets = ['.topbar', '.pane--chat', '.divider', '.pane--draft'];
    var boxes = [];
    overlapTargets.forEach(function (sel) {
      var el = document.querySelector(sel);
      if (!el) return;
      var style = window.getComputedStyle(el);
      if (!style || style.display === 'none') return;
      /* 固定定位的元素是抽屉覆盖层，按设计压在内容之上，不算布局重叠 */
      if (style.position === 'fixed') return;
      boxes.push({ sel: sel, rect: rectOf(el) });
    });
    var overlaps = [];
    for (var i = 0; i < boxes.length; i += 1) {
      for (var j = i + 1; j < boxes.length; j += 1) {
        var area = intersectArea(boxes[i].rect, boxes[j].rect);
        if (area > 0) {
          overlaps.push(boxes[i].sel + ' × ' + boxes[j].sel + ' 重叠 ' + Math.round(area) + ' 平方像素');
        }
      }
    }

    /* 被祖先裁掉的内容：容器能横向滚动不等于排版正确，窄屏下要换行而不是被切 */
    var clipped = [];
    var scrollableOnly = [];
    Array.prototype.forEach.call(document.querySelectorAll('body *'), function (el) {
      var style = window.getComputedStyle(el);
      if (!style || style.display === 'none' || style.visibility === 'hidden') return;
      if (style.position === 'fixed') return;
      var clip = clipperOf(el);
      if (!clip) return;
      var r = el.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) return;
      var c = clip.node.getBoundingClientRect();
      if (r.right > c.right + 1 || r.left < c.left - 1) {
        var line = describe(el) + ' → ' + Math.round(r.left) + '..' + Math.round(r.right)
          + ' 超出 ' + describe(clip.node) + ' ' + Math.round(c.left) + '..' + Math.round(c.right);
        if (clip.scrollable) scrollableOnly.push(line);
        else clipped.push(line);
      }
    });

    var widths = {};
    ['body', '.workbench', '.pane--chat', '.chat', '.finding', '.pane--draft', '.table-wrap']
      .forEach(function (sel) {
        var el = sel === 'body' ? document.body : document.querySelector(sel);
        if (!el) return;
        widths[sel] = Math.round(el.getBoundingClientRect().width);
      });

    var css = stylesheetText();
    var sevenStates = {
      '默认': document.querySelectorAll('.btn--primary').length > 0,
      '悬停': document.querySelectorAll('.is-hover').length > 0,
      '按下': document.querySelectorAll('.is-active').length > 0,
      '焦点可见': document.querySelectorAll('.is-focus').length > 0,
      '禁用': document.querySelectorAll('[disabled]').length > 0,
      '加载': document.querySelectorAll('[aria-busy="true"]').length > 0,
      '空态': document.querySelectorAll('.empty').length > 0,
      '错态': document.querySelectorAll('.problem').length > 0,
    };

    return {
      viewport: { width: window.innerWidth, height: window.innerHeight },
      clientWidth: clientWidth,
      scrollWidth: scrollWidth,
      horizontalOverflow: scrollWidth - clientWidth,
      overflowOffenders: offenders,
      clippedByAncestor: clipped,
      scrollableOverflow: scrollableOnly,
      containerWidths: widths,
      overlaps: overlaps,
      sevenStates: sevenStates,
      focusVisibleRule: css.indexOf(':focus-visible') >= 0,
      reducedMotionRule: css.indexOf('prefers-reduced-motion') >= 0,
      // 键盘可达记录（Task 42）：Esc 处理已注册 / 勾选框有可访问名 /
      // focus-visible 规则存在 / 可 Tab 元素计数。
      keyboard: {
        escHandlerRegistered: window.__wbEscHandler === true,
        checkboxesLabeled: Array.prototype.every.call(
          document.querySelectorAll('input[type="checkbox"]'),
          function (c) {
            return c.hasAttribute('aria-label')
              || (c.labels && c.labels.length > 0);
          }),
        focusVisibleRule: css.indexOf(':focus-visible') >= 0,
        tabbableCount: document.querySelectorAll(
          'button, [href], input, select, textarea, [tabindex]').length
      },
      rawValueHits: countRawValuesInBusinessCss(),
      emojiHits: countEmoji(),
    };
  }

  /* 页面内复算一遍裸值与 emoji，机检脚本 check-tokens.mjs 会再算一次 */
  function countRawValuesInBusinessCss() {
    var hits = 0;
    Array.prototype.forEach.call(document.styleSheets, function (sheet) {
      /* 只算业务样式层；theme.css 是令牌派生文件，原始值由设计系统自己管 */
      var href = sheet.href || '';
      if (href.indexOf('workbench.css') < 0) return;
      var rules;
      try {
        rules = sheet.cssRules;
      } catch (err) {
        return;
      }
      if (!rules) return;
      Array.prototype.forEach.call(rules, function (rule) {
        if (!rule.style) return;
        var text = rule.style.cssText || '';
        var matches = text.match(/#[0-9a-fA-F]{3,8}\b|\brgba?\s*\(|\bhsla?\s*\(/g);
        if (matches) hits += matches.length;
        var lengths = text.match(/\b\d*\.?\d+(px|rem|em|ms|s)\b/g) || [];
        lengths.forEach(function (v) {
          if (v !== '0' && v !== '0px' && v !== '0rem' && v !== '0ms' && v !== '0s' && v !== '1px' && v !== '100%') {
            hits += 1;
          }
        });
      });
    });
    return hits;
  }

  function countEmoji() {
    var re = /[\u{1F000}-\u{1FAFF}\u{2600}-\u{26FF}\u{2705}\u{2708}\u{274C}\u{2B50}\u{FE0F}]/gu;
    var text = document.documentElement.innerHTML;
    var matches = text.match(re);
    return matches ? matches.length : 0;
  }

  var params = new URLSearchParams(window.location.search);
  if (params.get('audit') === '1') {
    var result = audit();
    var out = document.getElementById('audit-out');
    if (out) {
      out.hidden = false;
      out.textContent = JSON.stringify(result);
    }
    document.documentElement.setAttribute('data-audit-done', '1');
  }
}());
