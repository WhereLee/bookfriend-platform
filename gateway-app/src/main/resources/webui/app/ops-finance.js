(function () {
  'use strict';
  var core = window.BFOps;
  var BF = window.BF;
  var el = BF.el;
  var field = core.field;
  var numberValue = core.numberValue;

  function reconciliationSection() {
    var status = el('p', { className: 'status' });
    var itemsBox = el('div', {});
    var runsBox = el('div', {});
    var bizDate = el('input', { type: 'date' });
    async function loadRuns() {
      try {
        var runsPage = await BF.api('GET', '/api/ops/reconciliation/runs?limit=100');
        var runs = runsPage.items || [];
        BF.clear(runsBox);
        BF.append(runsBox, BF.buildTable(['运行 ID', 'Kind', '业务日', '状态', '开始', '完成'], runs, function (run) {
          return [run.id, run.kind, run.bizDate, run.status, BF.formatTime(run.startedAt), BF.formatTime(run.finishedAt)];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function load() {
      try {
        await loadRuns();
        var itemsPage = await BF.api('GET', '/api/ops/reconciliation/items?status=OPEN&limit=100');
        var items = itemsPage.items || [];
        BF.clear(itemsBox);
        if (!items.length) {
          BF.append(itemsBox, el('p', { className: 'muted', text: '没有待处置差异。' }));
          return;
        }
        BF.append(itemsBox, BF.buildTable(['ID', '类型', 'Kind', '引用', '本地/外部/差额', '说明', '状态', '操作'], items, function (item) {
          var ref = item.requestId || item.orderNo || '-';
          var info = item.localMicros + ' / ' + item.externalMicros + ' / ' + item.diffMicros;
          function resolve(action) {
            var note = window.prompt('处置说明（必填）', '');
            if (!note) {
              return;
            }
            BF.api('POST', '/api/ops/reconciliation/items/' + item.id + '/resolve', { action: action, note: note })
              .then(function () {
                load();
              })
              .catch(function (error) {
                BF.setStatus(status, error.message, 'error');
              });
          }
          return [
            item.id, item.type, item.kind, ref, info, item.note || '-', item.status,
            el('div', { className: 'row' },
              el('button', { className: 'secondary small', text: '确认', on: { click: function () { resolve('CONFIRM'); } } }),
              el('button', { className: 'secondary small', text: '忽略', on: { click: function () { resolve('IGNORE'); } } })
            )
          ];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    function runKind(kind) {
      BF.setStatus(status, '对账运行中…');
      BF.api('POST', '/api/ops/reconciliation/runs', {
        kind: kind,
        bizDate: bizDate.value || null
      }).then(function (result) {
        BF.setStatus(status, kind + ' 对账完成：检查 ' + result.checked + ' 项，新增差异 ' + result.created + ' 条', 'ok');
        load();
      }).catch(function (error) {
        BF.setStatus(status, error.message, 'error');
      });
    }
    var card = el('section', { className: 'card' },
      el('h2', { text: '对账与差异处置' }),
      el('div', { className: 'row' },
        field('业务日（留空=昨日）', bizDate),
        el('button', { text: '运行 USAGE', on: { click: function () { runKind('USAGE'); } } }),
        el('button', { text: '运行 LEDGER', on: { click: function () { runKind('LEDGER'); } } }),
        el('button', { text: '运行 PAYMENT', on: { click: function () { runKind('PAYMENT'); } } }),
        el('button', { className: 'secondary', text: '刷新差异', on: { click: load } })
      ),
      el('h3', { text: '最近运行记录' }),
      runsBox,
      el('h3', { text: '待处置差异' }),
      itemsBox,
      status
    );
    load();
    return card;
  }

  function adjustmentSection() {
    var status = el('p', { className: 'status' });
    var userId = el('input', { type: 'number', placeholder: '用户 ID', min: '1' });
    var bucket = el('select', {},
      el('option', { value: 'PACK', text: 'PACK（额度包）' }),
      el('option', { value: 'SUBSCRIPTION', text: 'SUBSCRIPTION（订阅）' })
    );
    var amount = el('input', { type: 'number', placeholder: '金额 micros，正加负减' });
    var reason = el('input', { type: 'text', placeholder: '原因（必填）', maxlength: '255' });
    var itemId = el('input', { type: 'number', placeholder: '关联差异单 ID（可选）' });
    // OPS-13: the key is generated once per attempted adjustment and reused on retries, so a
    // double click or timeouts never turn into two real ledger adjustments.
    var pendingKey = null;
    async function submit() {
      var body = {
        userId: numberValue(userId),
        bucket: bucket.value,
        amountMicros: numberValue(amount),
        reason: reason.value.trim()
      };
      if (itemId.value) {
        body.reconciliationItemId = numberValue(itemId);
      }
      if (!pendingKey) {
        pendingKey = BF.randomKey();
      }
      BF.setStatus(status, '提交中…');
      try {
        var result = await BF.api('POST', '/api/ops/wallet-adjustments', body, {
          'Idempotency-Key': pendingKey
        });
        pendingKey = null;
        BF.setStatus(status, '调账成功，分录组 ' + result.entryGroup, 'ok');
      } catch (error) {
        BF.setStatus(status, error.message + '（重试将复用同一幂等键）', 'error');
      }
    }
    return el('section', { className: 'card' },
      el('h2', { text: '人工调账（原因必填 + 幂等 + 审计）' }),
      el('div', { className: 'form-grid' },
        field('用户 ID', userId),
        field('桶', bucket),
        field('金额（micros，正加负减）', amount),
        field('原因', reason),
        field('关联差异单 ID', itemId)
      ),
      el('div', { className: 'row' }, el('button', { text: '提交调账', on: { click: submit } })),
      status
    );
  }

  function approvalsSection() {
    var status = el('p', { className: 'status' });
    var box = el('div', {});
    async function load() {
      try {
        var data = await BF.api('GET', '/api/ops/approvals?status=PENDING&limit=50');
        BF.clear(box);
        if (!data.items.length) {
          BF.append(box, el('p', { className: 'muted', text: '没有待复核的大额调账申请。' }));
          return;
        }
        BF.append(box, BF.buildTable(['ID', '类型', '申请人', '用户', '桶', '金额(micros)', '原因', '状态', '提交时间', '操作'], data.items, function (row) {
          function decide(action) {
            BF.api('POST', '/api/ops/approvals/' + row.id + '/' + action, {})
              .then(function () {
                BF.setStatus(status, action === 'approve' ? '已复核通过并入账' : '已驳回', 'ok');
                load();
              })
              .catch(function (error) {
                BF.setStatus(status, error.message, 'error');
              });
          }
          return [row.id, row.kind, row.requesterId, row.userId, row.bucket, row.deltaMicros, row.reason, row.status,
            BF.formatTime(row.createdAt),
            el('div', { className: 'row' },
              el('button', { className: 'secondary small', text: '通过', on: { click: function () { decide('approve'); } } }),
              el('button', { className: 'secondary small', text: '驳回', on: { click: function () { decide('reject'); } } })
            )];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '大额调账复核（四眼原则）' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      box,
      status
    );
    load();
    return card;
  }

  function ordersSection() {
    var status = el('p', { className: 'status' });
    var statusFilter = el('input', { type: 'text', placeholder: '订单状态（可选，如 PAID）' });
    var ordersBox = el('div', {});
    var refundsBox = el('div', {});
    async function load() {
      try {
        var query = statusFilter.value.trim() ? '&status=' + encodeURIComponent(statusFilter.value.trim()) : '';
        var orders = await BF.api('GET', '/api/ops/orders?limit=50' + query);
        BF.clear(ordersBox);
        BF.append(ordersBox, BF.buildTable(['订单号', '用户', '产品', '金额', '状态', '创建时间', '操作'], orders.items, function (order) {
          function refund() {
            var reason = window.prompt('退款原因（必填）', '');
            if (!reason) {
              return;
            }
            var amountText = window.prompt('退款金额（分，留空 = 剩余可退全额）', '');
            var body = { reason: reason };
            if (amountText) {
              body.amountFen = Number(amountText);
            }
            BF.api('POST', '/api/ops/orders/' + order.orderNo + '/refunds', body, { 'Idempotency-Key': BF.randomKey() })
              .then(function () {
                BF.setStatus(status, '退款申请已提交', 'ok');
                load();
              })
              .catch(function (error) {
                BF.setStatus(status, error.message, 'error');
              });
          }
          var canRefund = order.status === 'PAID' || order.status === 'PARTIAL_REFUNDED';
          return [order.orderNo, order.userId, order.productType + '/' + order.productCode,
            BF.formatFen(order.amountFen), order.status, BF.formatTime(order.createdAt),
            canRefund ? el('button', { className: 'secondary small', text: '退款', on: { click: refund } }) : '-'];
        }));
        var refunds = await BF.api('GET', '/api/ops/refunds?limit=50');
        BF.clear(refundsBox);
        BF.append(refundsBox, BF.buildTable(['退款单号', '订单号', '用户', '金额', '状态', '原因', '创建时间'], refunds.items, function (row) {
          return [row.refundNo, row.orderNo, row.userId, BF.formatFen(row.amountFen), row.status,
            row.reason || '-', BF.formatTime(row.createdAt)];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '订单与退款查询' }),
        statusFilter,
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      ordersBox,
      el('h3', { text: '退款单' }),
      refundsBox,
      status
    );
    load();
    return card;
  }


  core.sections['reconciliation'] = reconciliationSection;
  core.sections['adjustment'] = adjustmentSection;
  core.sections['approvals'] = approvalsSection;
  core.sections['orders'] = ordersSection;
})();
