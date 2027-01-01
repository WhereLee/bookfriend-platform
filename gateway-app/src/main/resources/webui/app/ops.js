(function () {
  'use strict';
  var BF = window.BF;
  var el = BF.el;
  var app = document.getElementById('app');

  function refreshHeader() {
    var user = BF.currentUser();
    document.getElementById('who').textContent = user ? user.email + '（' + user.role + '）' : '';
    document.getElementById('logout').classList.toggle('hidden', !user);
  }

  function field(label, input) {
    return el('label', {}, label, input);
  }

  function numberValue(input) {
    var parsed = Number(input.value);
    return Number.isFinite(parsed) ? parsed : 0;
  }

  function overviewSection() {
    var status = el('p', { className: 'status' });
    var statsBox = el('div', { className: 'stats' });
    var channelsBox = el('div', {});
    async function load() {
      try {
        var data = await BF.api('GET', '/api/ops/overview');
        BF.clear(statsBox);
        var items = [
          ['业务日（Asia/Shanghai）', data.bizDate],
          ['用户总数', data.usersTotal],
          ['生效订阅', data.activeSubscriptions],
          ['累计实付', BF.formatFen(data.grossPaidFen)],
          ['累计退款', BF.formatFen(data.refundedFen)],
          ['净收入', BF.formatFen(data.netRevenueFen)],
          ['今日消耗', BF.formatMicros(data.consumptionMicrosToday)],
          ['今日请求', data.requestsToday],
          ['今日失败请求', data.errorRequestsToday],
          ['待处理差异', 'USAGE ' + data.openReconByKind.USAGE + ' / LEDGER ' + data.openReconByKind.LEDGER
            + ' / PAYMENT ' + data.openReconByKind.PAYMENT],
          ['Outbox 待投递', data.outboxPending],
          ['Outbox 失败', data.outboxFailed]
        ];
        items.forEach(function (item) {
          BF.append(statsBox, el('div', { className: 'stat' },
            el('div', { className: 'label', text: item[0] }),
            el('div', { className: 'value', text: String(item[1]) })
          ));
        });
        BF.clear(channelsBox);
        BF.append(channelsBox, BF.buildTable(['ID', 'Provider', 'Base URL', '状态', '权重', '并发', '熔断'], data.channels, function (channel) {
          return [channel.id, channel.provider, channel.baseUrl, channel.status, channel.weight,
            channel.maxConcurrency, channel.circuitState];
        }));
        BF.setStatus(status, '');
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '运营总览' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      statsBox,
      el('h3', { text: '渠道健康' }),
      channelsBox,
      status
    );
    load();
    return card;
  }

  function channelsSection() {
    var status = el('p', { className: 'status' });
    var listBox = el('div', {});
    var provider = el('input', { type: 'text', placeholder: 'provider 如 deepseek', maxlength: '32' });
    var baseUrl = el('input', { type: 'text', placeholder: 'https://api.example.com/v1', maxlength: '255' });
    var apiKey = el('input', { type: 'password', placeholder: '上游 API Key（只写不读）', maxlength: '512' });
    var modelId = el('input', { type: 'text', placeholder: '模型 id', maxlength: '64' });
    var contextWindow = el('input', { type: 'number', value: '32768', min: '1' });
    var maxOutput = el('input', { type: 'number', value: '4096', min: '1' });
    var weight = el('input', { type: 'number', value: '100', min: '1' });
    var maxConcurrency = el('input', { type: 'number', value: '100', min: '1' });

    async function load() {
      try {
        var channels = await BF.api('GET', '/api/ops/channels');
        BF.clear(listBox);
        BF.append(listBox, BF.buildTable(['ID', 'Provider', 'Base URL', 'Key', '模型', '权重', '并发', '状态', '操作'],
          channels, function (channel) {
            var models = (channel.models || []).map(function (model) {
              return model.id + ' (' + model.contextWindow + '/' + model.maxOutputTokens + ')';
            }).join(', ');
            var action = el('button', {
              className: 'secondary small',
              text: channel.status === 'ACTIVE' ? '停用' : '启用',
              on: {
                click: async function () {
                  try {
                    await BF.api('PATCH', '/api/ops/channels/' + channel.id, {
                      status: channel.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
                    });
                    await load();
                  } catch (error) {
                    BF.setStatus(status, error.message, 'error');
                  }
                }
              }
            });
            return [channel.id, channel.provider, channel.baseUrl, channel.apiKeyMasked, models,
              channel.weight, channel.maxConcurrency, channel.status, action];
          }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }

    async function create() {
      BF.setStatus(status, '创建中…');
      try {
        var created = await BF.api('POST', '/api/ops/channels', {
          provider: provider.value.trim(),
          baseUrl: baseUrl.value.trim(),
          apiKey: apiKey.value,
          models: [{
            id: modelId.value.trim(),
            displayName: modelId.value.trim(),
            contextWindow: numberValue(contextWindow),
            maxOutputTokens: numberValue(maxOutput)
          }],
          weight: numberValue(weight),
          maxConcurrency: numberValue(maxConcurrency)
        });
        apiKey.value = '';
        BF.setStatus(status, '已创建通道 #' + created.id + '（Key 仅显示脱敏：' + created.apiKeyMasked + '）', 'ok');
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }

    var card = el('section', { className: 'card' },
      el('h2', { text: '上游通道' }),
      listBox,
      el('h3', { text: '新增通道' }),
      el('div', { className: 'form-grid' },
        field('Provider', provider),
        field('Base URL（需命中域名白名单）', baseUrl),
        field('API Key', apiKey),
        field('模型 ID', modelId),
        field('上下文窗口', contextWindow),
        field('最大输出', maxOutput),
        field('权重', weight),
        field('最大并发', maxConcurrency)
      ),
      el('div', { className: 'row' },
        el('button', { text: '创建通道', on: { click: create } }),
        el('button', { className: 'secondary', text: '刷新', on: { click: load } })
      ),
      status
    );
    load();
    return card;
  }

  function pricingSection() {
    var status = el('p', { className: 'status' });
    var listBox = el('div', {});
    var model = el('input', { type: 'text', placeholder: '模型 id', maxlength: '64' });
    var inputPrice = el('input', { type: 'number', placeholder: '输入单价 micros/百万 token', min: '0' });
    var outputPrice = el('input', { type: 'number', placeholder: '输出单价 micros/百万 token', min: '0' });
    async function load() {
      try {
        var rules = await BF.api('GET', '/api/ops/pricing-rules');
        BF.clear(listBox);
        BF.append(listBox, BF.buildTable(['ID', '模型', '输入单价', '输出单价', '生效时间', '创建人', '创建时间'], rules, function (rule) {
          return [rule.id, rule.model, rule.inputPriceMicrosPerMillion, rule.outputPriceMicrosPerMillion,
            BF.formatTime(rule.effectiveFrom), rule.createdBy || '-', BF.formatTime(rule.createdAt)];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function create() {
      BF.setStatus(status, '创建中…');
      try {
        var rule = await BF.api('POST', '/api/ops/pricing-rules', {
          model: model.value.trim(),
          inputPriceMicrosPerMillion: numberValue(inputPrice),
          outputPriceMicrosPerMillion: numberValue(outputPrice)
        });
        BF.setStatus(status, '已新增价格版本 #' + rule.id + '（只增不改，历史请求不受影响）', 'ok');
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('h2', { text: '价格版本（只增不改）' }),
      listBox,
      el('div', { className: 'form-grid' },
        field('模型', model),
        field('输入单价（micros/百万 token，2 元 = 2000000）', inputPrice),
        field('输出单价（micros/百万 token）', outputPrice)
      ),
      el('div', { className: 'row' },
        el('button', { text: '新增价格版本', on: { click: create } }),
        el('button', { className: 'secondary', text: '刷新', on: { click: load } })
      ),
      status
    );
    load();
    return card;
  }

  function catalogSection() {
    var status = el('p', { className: 'status' });
    var plansBox = el('div', {});
    var packsBox = el('div', {});
    var planCode = el('input', { type: 'text', placeholder: '编码，如 reader-plus', maxlength: '32' });
    var planName = el('input', { type: 'text', placeholder: '套餐名称', maxlength: '64' });
    var planPrice = el('input', { type: 'number', placeholder: '价格（分）', min: '0' });
    var planDays = el('input', { type: 'number', placeholder: '周期天数', min: '1', value: '30' });
    var planIncluded = el('input', { type: 'number', placeholder: '额度 micros', min: '0' });
    var planRpm = el('input', { type: 'number', placeholder: 'RPM', min: '1', value: '60' });
    var planTpm = el('input', { type: 'number', placeholder: 'TPM', min: '1', value: '100000' });
    var planConcurrency = el('input', { type: 'number', placeholder: '并发', min: '1', value: '5' });
    async function load() {
      try {
        var plans = await BF.api('GET', '/api/ops/plans');
        BF.clear(plansBox);
        BF.append(plansBox, BF.buildTable(['ID', '编码', '名称', '价格', '周期', '额度', '并发/RPM/TPM', '白名单模型', '状态'], plans, function (plan) {
          return [plan.id, plan.code, plan.name, BF.formatFen(plan.priceCents), plan.periodDays + ' 天',
            BF.formatMicros(plan.includedMicros),
            plan.maxConcurrency + ' / ' + plan.rpmLimit + ' / ' + plan.tpmLimit,
            plan.allowedModels ? plan.allowedModels.join(', ') : '全部', plan.status];
        }));
        var packs = await BF.api('GET', '/api/ops/credit-packs');
        BF.clear(packsBox);
        BF.append(packsBox, BF.buildTable(['ID', '编码', '名称', '价格', '额度', '状态'], packs, function (pack) {
          return [pack.id, pack.code, pack.name, BF.formatFen(pack.priceCents), BF.formatMicros(pack.includedMicros), pack.status];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function createPlan() {
      BF.setStatus(status, '创建中…');
      try {
        await BF.api('POST', '/api/ops/plans', {
          code: planCode.value.trim(),
          name: planName.value.trim(),
          priceCents: numberValue(planPrice),
          periodDays: numberValue(planDays),
          includedMicros: numberValue(planIncluded),
          maxConcurrency: numberValue(planConcurrency),
          rpmLimit: numberValue(planRpm),
          tpmLimit: numberValue(planTpm),
          allowedModels: null
        });
        BF.setStatus(status, '套餐已创建', 'ok');
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '套餐与额度包' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      plansBox,
      el('h3', { text: '新增套餐' }),
      el('div', { className: 'form-grid' },
        field('编码', planCode),
        field('名称', planName),
        field('价格（分）', planPrice),
        field('周期天数', planDays),
        field('额度（micros）', planIncluded),
        field('并发', planConcurrency),
        field('RPM', planRpm),
        field('TPM', planTpm)
      ),
      el('div', { className: 'row' }, el('button', { text: '创建套餐', on: { click: createPlan } })),
      el('h3', { text: '额度包' }),
      packsBox,
      status
    );
    load();
    return card;
  }

  function reconciliationSection() {
    var status = el('p', { className: 'status' });
    var itemsBox = el('div', {});
    var bizDate = el('input', { type: 'date' });
    async function load() {
      try {
        var items = await BF.api('GET', '/api/ops/reconciliation/items?status=OPEN&limit=100');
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
      BF.setStatus(status, '提交中…');
      try {
        var result = await BF.api('POST', '/api/ops/wallet-adjustments', body, {
          'Idempotency-Key': BF.randomKey()
        });
        BF.setStatus(status, '调账成功，分录组 ' + result.entryGroup, 'ok');
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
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

  function usersSection() {
    var status = el('p', { className: 'status' });
    var box = el('div', {});
    var query = el('input', { type: 'text', placeholder: '邮箱或用户 ID' });
    async function load() {
      try {
        var data = await BF.api('GET', '/api/ops/users?limit=50&query=' + encodeURIComponent(query.value.trim()));
        BF.clear(box);
        BF.append(box, BF.buildTable(['ID', '邮箱', '角色', '状态', '订阅/额度包可用', '创建时间', '操作'], data.items, function (user) {
          function toggle() {
            var target = user.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE';
            var reason = window.prompt('操作原因（必填）', '');
            if (!reason) {
              return;
            }
            BF.api('PATCH', '/api/ops/users/' + user.id + '/status', { status: target, reason: reason })
              .then(load)
              .catch(function (error) {
                BF.setStatus(status, error.message, 'error');
              });
          }
          var subAvailable = user.subBalanceMicros - user.subHeldMicros;
          var packAvailable = user.packBalanceMicros - user.packHeldMicros;
          return [
            user.id, user.email, user.role, user.status,
            BF.formatMicros(subAvailable) + ' / ' + BF.formatMicros(packAvailable),
            BF.formatTime(user.createdAt),
            el('button', {
              className: user.status === 'ACTIVE' ? 'danger small' : 'secondary small',
              text: user.status === 'ACTIVE' ? '停用' : '启用',
              on: { click: toggle }
            })
          ];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('h2', { text: '用户管理' }),
      el('div', { className: 'row' },
        query,
        el('button', { text: '查询', on: { click: load } })
      ),
      box,
      status
    );
    load();
    return card;
  }

  function auditSection() {
    var status = el('p', { className: 'status' });
    var box = el('div', {});
    async function load() {
      try {
        var data = await BF.api('GET', '/api/ops/audit-logs?limit=30');
        BF.clear(box);
        BF.append(box, BF.buildTable(['ID', '时间', '操作者', '动作', '对象', '结果'], data.items, function (log) {
          var after = log.afterJson ? String(log.afterJson).slice(0, 160) : '-';
          return [log.id, BF.formatTime(log.createdAt), log.actorType + ':' + log.actorId, log.action,
            log.targetType + ':' + log.targetId, after];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '审计日志（最近 30 条）' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      box,
      status
    );
    load();
    return card;
  }

  function ticketsSection() {
    var status = el('p', { className: 'status' });
    var filter = el('select', {},
      el('option', { value: '', text: '全部状态' }),
      el('option', { value: 'OPEN', text: '待处理 OPEN' }),
      el('option', { value: 'IN_PROGRESS', text: '处理中 IN_PROGRESS' }),
      el('option', { value: 'RESOLVED', text: '已解决 RESOLVED' }),
      el('option', { value: 'CLOSED', text: '已结案 CLOSED' })
    );
    var listBox = el('div', {});
    var detailBox = el('div', {});
    var STATUS_LABELS = {
      OPEN: '待处理', IN_PROGRESS: '处理中', RESOLVED: '已解决', CLOSED: '已结案'
    };
    var RESOLUTIONS = { EXPLAINED: '已说明', REFUNDED: '已退款', ADJUSTED: '已调账', NO_ACTION: '无需处理' };
    var waitSort = function (a, b) {
      var activeA = a.status === 'OPEN' || a.status === 'IN_PROGRESS';
      var activeB = b.status === 'OPEN' || b.status === 'IN_PROGRESS';
      if (activeA !== activeB) return activeA ? -1 : 1;
      if (activeA) return String(a.createdAt).localeCompare(String(b.createdAt));
      return String(b.updatedAt).localeCompare(String(a.updatedAt));
    };
    function remainLabel(iso) {
      var diff = Date.parse(iso) - Date.now();
      if (!Number.isFinite(diff)) return '-';
      if (diff <= 0) return '已到期';
      var minutes = Math.round(diff / 60000);
      return minutes >= 60 ? (Math.floor(minutes / 60) + ' 小时') : (minutes + ' 分钟');
    }
    function slaLabel(ticket) {
      if (ticket.firstResponseBreachedAt) return '首响超时';
      if (ticket.resolveBreachedAt) return '解决超时';
      if (ticket.status === 'RESOLVED' || ticket.status === 'CLOSED') return '已完成';
      if (!ticket.firstRespondedAt && ticket.firstResponseDueAt) return '首响剩 ' + remainLabel(ticket.firstResponseDueAt);
      if (ticket.resolveDueAt) return '解决剩 ' + remainLabel(ticket.resolveDueAt);
      return '-';
    }
    function waitingLabel(ticket) {
      if (ticket.status !== 'OPEN' && ticket.status !== 'IN_PROGRESS') {
        return BF.formatTime(ticket.updatedAt);
      }
      var created = Date.parse(ticket.createdAt);
      if (!Number.isFinite(created)) return '-';
      var minutes = Math.max(0, Math.round((Date.now() - created) / 60000));
      return minutes >= 60 ? '已等待 ' + Math.floor(minutes / 60) + ' 小时' : '已等待 ' + minutes + ' 分钟';
    }
    async function load() {
      try {
        var query = '/api/ops/tickets?limit=30' + (filter.value ? '&status=' + filter.value : '');
        var data = await BF.api('GET', query);
        var items = (data.items || []).slice().sort(waitSort);
        BF.clear(listBox);
        BF.append(listBox, BF.buildTable(
          ['工单号', '状态', '类别', '标题', '读者', 'SLA', '等待 / 更新', '认领', '操作'],
          items,
          function (t) {
            return [
              t.ticketNo,
              STATUS_LABELS[t.status] || t.status,
              t.category,
              t.subject,
              t.userEmail || ('#' + t.userId),
              slaLabel(t),
              waitingLabel(t),
              t.assignedOpsId ? ('#' + t.assignedOpsId) : '-',
              el('button', {
                className: 'secondary small',
                text: '查看',
                on: { click: function () { openDetail(t.ticketNo); } }
              })
            ];
          }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function openDetail(ticketNo) {
      try {
        renderDetail(await BF.api('GET', '/api/ops/tickets/' + encodeURIComponent(ticketNo)));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    function renderDetail(ticket) {
      BF.clear(detailBox);
      var base = '/api/ops/tickets/' + encodeURIComponent(ticket.ticketNo);
      var adoptedRunId = null;
      var timelineBox = el('div', {});
      BF.api('GET', base + '/timeline').then(function (items) {
        BF.clear(timelineBox);
        if (!items || !items.length) {
          BF.append(timelineBox, el('p', { className: 'muted', text: '暂无时间线记录' }));
          return;
        }
        BF.append(timelineBox, el('ul', { className: 'ticket-timeline' }, items.map(function (item) {
          return el('li', {},
            el('span', { className: 'muted', text: BF.formatTime(item.at) + ' · ' + item.label + ' · ' + item.actorName }),
            item.detail ? el('p', { text: item.detail }) : null);
        })));
      }).catch(function (error) { BF.setStatus(status, error.message, 'error'); });
      var thread = el('ul', { className: 'ticket-thread' },
        (ticket.messages || []).map(function (message) {
          return el('li', {},
            el('span', { className: 'muted', text: (message.authorRole === 'OPS' ? '运营' : '读者') + ' · ' + BF.formatTime(message.createdAt) }),
            el('p', { text: message.body })
          );
        }));
      var attachmentList = el('ul', { className: 'ticket-attachments' },
        (ticket.attachments || []).map(function (attachment) {
          return el('li', {},
            el('span', { className: 'muted', text: attachment.fileName + ' · ' + attachment.contentType + ' · ' + attachment.sizeBytes + ' B · '
              + (attachment.uploaderRole === 'OPS' ? '运营' : '读者') + ' · ' + BF.formatTime(attachment.createdAt) }),
            el('button', {
              className: 'secondary small',
              text: '下载',
              on: {
                click: function () {
                  BF.download('/api/ops/tickets/' + encodeURIComponent(ticket.ticketNo) + '/attachments/' + attachment.id, attachment.fileName)
                    .catch(function (error) { BF.setStatus(status, error.message, 'error'); });
                }
              }
            }),
            attachment.contentType.indexOf('image/') === 0 ? el('button', {
              className: 'secondary small',
              text: '预览',
              on: {
                click: function () {
                  BF.preview('/api/ops/tickets/' + encodeURIComponent(ticket.ticketNo) + '/attachments/' + attachment.id)
                    .catch(function (error) { BF.setStatus(status, error.message, 'error'); });
                }
              }
            }) : null
          );
        }));
      var replyInput = el('textarea', { placeholder: '回复读者（1–2000 字）', rows: '3' });
      var resolution = el('select', {},
        Object.keys(RESOLUTIONS).map(function (key) {
          return el('option', { value: key, text: RESOLUTIONS[key] });
        }));
      var noteInput = el('input', { placeholder: '处理说明（4–500 字）' });
      async function act(method, path, body, okMessage) {
        try {
          var updated = await BF.api(method, path, body);
          BF.setStatus(status, okMessage, 'ok');
          renderDetail(updated);
          load();
        } catch (error) {
          BF.setStatus(status, error.message, 'error');
        }
      }
      var actions = el('div', { className: 'row' });
      if (ticket.status === 'OPEN' && !ticket.assignedOpsId) {
        BF.append(actions, el('button', {
          className: 'secondary small',
          text: '认领工单',
          on: { click: function () { act('POST', '/api/ops/tickets/' + encodeURIComponent(ticket.ticketNo) + '/claim', {}, '已认领'); } }
        }));
      }
      var refundBox = null;
      if (ticket.status === 'OPEN' || ticket.status === 'IN_PROGRESS') {
        BF.append(actions,
          el('button', {
            className: 'secondary small',
            text: '回复',
            on: { click: function () { act('POST', base + '/messages', { body: replyInput.value, assistantRunId: adoptedRunId }, '已回复并通知读者'); } }
          }),
          resolution,
          noteInput,
          el('button', {
            className: 'secondary small',
            text: '解决',
            on: { click: function () { act('POST', '/api/ops/tickets/' + encodeURIComponent(ticket.ticketNo) + '/resolve', { resolution: resolution.value, note: noteInput.value }, '已解决并通知读者'); } }
          })
        );
        if (ticket.orderNo && !ticket.refundNo) {
          var refundReason = el('input', { placeholder: '退款原因（4–200 字），结论选「已退款」前需先发起' });
          refundBox = el('div', { className: 'row' },
            refundReason,
            el('button', {
              className: 'secondary small',
              text: '对关联订单全额退款',
              on: {
                click: function () {
                  act('POST', '/api/ops/tickets/' + encodeURIComponent(ticket.ticketNo) + '/refund', { reason: refundReason.value }, '已发起退款（幂等键绑定工单号，到账以渠道回调为准）');
                }
              }
            })
          );
        }
      }
      if (ticket.status === 'RESOLVED') {
        BF.append(actions, el('button', {
          className: 'secondary small',
          text: '结案',
          on: { click: function () { act('POST', base + '/close', {}, '已结案'); } }
        }));
      }
      var intel = el('div', { className: 'ticket-intel' });
      var prioritySelect = el('select', {},
        ['P1', 'P2', 'P3'].map(function (p) { return el('option', { value: p, text: p }); }));
      prioritySelect.value = ticket.priority || 'P2';
      var tagsInput = el('input', { value: (ticket.tags || []).join(','), placeholder: '标签（逗号分隔）' });
      BF.append(intel, el('p', { className: 'muted', text: '分诊：' + (ticket.priority || '-') + ' / ' + (ticket.prioritySource || 'RULE')
        + (ticket.triageRule ? ' / 规则 ' + ticket.triageRule : '')
        + (ticket.possibleDuplicateOf ? ' · 疑似重复：' + ticket.possibleDuplicateOf : '')
        + (ticket.escalatedAt ? ' · 已升级 ' + BF.formatTime(ticket.escalatedAt) : '') }));
      if (ticket.status !== 'CLOSED') {
        BF.append(intel, el('div', { className: 'row' }, prioritySelect, tagsInput,
          el('button', { className: 'secondary small', text: '改写分诊', on: { click: function () { act('POST', base + '/retriage', { priority: prioritySelect.value, tags: tagsInput.value }, '分诊已更新（priority_source=OPS）'); } } })));
      }
      if (ticket.status === 'OPEN' || ticket.status === 'IN_PROGRESS') {
        var staffSelect = el('select', {});
        BF.api('GET', '/api/ops/staff').then(function (list) {
          list.forEach(function (staff) {
            staffSelect.appendChild(el('option', { value: staff.id, text: staff.displayName + '（' + staff.openCount + '/' + staff.maxOpen + (staff.onDuty ? '' : '，未值班') + '）' }));
          });
        }).catch(function () { /* suggestions stay empty; manual id entry not needed */ });
        BF.append(intel, el('div', { className: 'row' },
          el('span', { className: 'muted', text: ticket.assignedOpsId ? ('已派发：' + (ticket.staffName || '工作人员')) : '未派发（共享队列，工作人员可认领）' }),
          staffSelect,
          el('button', { className: 'secondary small', text: '派发给所选工作人员', on: { click: function () { if (!staffSelect.value) { BF.setStatus(status, '请先选择工作人员', 'error'); return; } act('POST', base + '/assign', { staffId: Number(staffSelect.value) }, '已派发并通知队列'); } } }),
          el('button', { className: 'secondary small', text: '自动派发', on: { click: function () { act('POST', base + '/auto-assign', {}, '已自动派发给最合适的工作人员'); } } }),
          ticket.assignedOpsId ? el('button', { className: 'secondary small', text: '退回待办池', on: { click: function () { act('POST', base + '/release', {}, '已退回待办池'); } } }) : null
        ));
      }
      var evidenceBox = el('div', {});
      BF.append(intel, el('div', { className: 'row' },
        el('button', { className: 'secondary small', text: '查看证据包', on: { click: function () { BF.api('GET', base + '/evidence').then(function (data) { BF.clear(evidenceBox); BF.append(evidenceBox, el('pre', { className: 'mono evidence', text: JSON.stringify(data, null, 2) })); }).catch(function (error) { BF.setStatus(status, error.message, 'error'); }); } } }),
        el('span', { className: 'muted', text: '只读：订单 / 请求 / 订阅 / 钱包 / 对账差异 / 历史工单' })
      ), evidenceBox);
      var assistantBox = el('div', {});
      function runAssistant(kind) {
        BF.api('POST', base + '/assistant', { kind: kind }).then(function (result) {
          BF.clear(assistantBox);
          if (kind === 'ACTIONS') {
            BF.append(assistantBox, el('p', { className: 'muted', text: '建议动作（仅供人工参考，不会自动执行）：' + (result.actions || []).join(' / ') }));
            return;
          }
          BF.append(assistantBox,
            el('p', { className: 'muted', text: (kind === 'SUMMARY' ? '助手摘要' : '助手草稿') + ' · ' + result.provider + (result.degraded ? '（降级：模板）' : '') + ' · ' + result.status }),
            el('p', { text: result.text }));
          if (kind === 'DRAFT') {
            BF.append(assistantBox, el('button', { className: 'secondary small', text: '采用草稿（填入回复框）', on: { click: function () { replyInput.value = result.text; adoptedRunId = result.runId; BF.setStatus(status, '草稿已填入回复框；点「回复」发送并记录 assistantRunId', 'ok'); } } }));
          }
        }).catch(function (error) { BF.setStatus(status, error.message, 'error'); });
      }
      if (ticket.status !== 'CLOSED') {
        BF.append(intel, el('div', { className: 'row' },
          el('span', { className: 'muted', text: '助手（只生成建议，不自动发送、不自动动钱）' }),
          el('button', { className: 'secondary small', text: '摘要', on: { click: function () { runAssistant('SUMMARY'); } } }),
          el('button', { className: 'secondary small', text: '草稿', on: { click: function () { runAssistant('DRAFT'); } } }),
          el('button', { className: 'secondary small', text: '建议动作', on: { click: function () { runAssistant('ACTIONS'); } } })
        ), assistantBox);
        var opsFile = el('input', { type: 'file' });
        BF.append(intel, el('div', { className: 'row' }, opsFile,
          el('button', { className: 'secondary small', text: '上传运营证据', on: { click: function () { var f = opsFile.files && opsFile.files[0]; if (!f) { BF.setStatus(status, '请先选择文件', 'error'); return; } BF.upload(base + '/attachments', f).then(function () { BF.setStatus(status, '已上传', 'ok'); openDetail(ticket.ticketNo); load(); }).catch(function (error) { BF.setStatus(status, error.message, 'error'); }); } } })
        ));
      }
      BF.append(detailBox,
        el('div', { className: 'ticket-detail' },
          el('div', { className: 'row' },
            el('strong', { text: ticket.ticketNo + ' · ' + ticket.subject }),
            el('span', { className: 'muted', text: (STATUS_LABELS[ticket.status] || ticket.status) + ' · ' + (ticket.userEmail || ('#' + ticket.userId)) })
          ),
          el('p', { className: 'muted', text: '类别 ' + ticket.category
            + (ticket.requestId ? ' · 请求编号 ' + ticket.requestId : '')
            + (ticket.orderNo ? ' · 订单号 ' + ticket.orderNo : '') }),
          ticket.resolution ? el('p', { className: 'muted', text: '结论 ' + (RESOLUTIONS[ticket.resolution] || ticket.resolution) + (ticket.resolutionNote ? ' · ' + ticket.resolutionNote : '') }) : null,
          el('p', { className: 'muted', text: 'SLA：' + slaLabel(ticket)
            + (ticket.firstResponseDueAt ? ' · 首次响应截止 ' + BF.formatTime(ticket.firstResponseDueAt) : '')
            + (ticket.resolveDueAt ? ' · 解决截止 ' + BF.formatTime(ticket.resolveDueAt) : '')
            + (ticket.firstResponseBreachedAt ? ' · 首响超时于 ' + BF.formatTime(ticket.firstResponseBreachedAt) : '')
            + (ticket.resolveBreachedAt ? ' · 解决超时于 ' + BF.formatTime(ticket.resolveBreachedAt) : '') }),
          ticket.refundNo ? el('p', { className: 'muted', text: '已关联退款单 ' + ticket.refundNo }) : null,
          el('h3', { text: '处理时间线' }),
          timelineBox,
          attachmentList,
          thread,
          intel,
          replyInput,
          resolution.value === 'REFUNDED' && !ticket.refundNo
            ? el('p', { className: 'muted', text: '「已退款」结论需要工单已有真实退款单：请先在上面发起对关联订单的退款。' })
            : null,
          actions,
          refundBox
        )
      );
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '争议工单队列' }),
        filter,
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      listBox,
      detailBox,
      status
    );
    load();
    return card;
  }

  function staffSection() {
    var status = el('p', { className: 'status' });
    var box = el('div', {});
    var userInput = el('input', { placeholder: 'OPS 账号 ID', value: (BF.currentUser() && BF.currentUser().id) ? String(BF.currentUser().id) : '' });
    var nameInput = el('input', { placeholder: '显示名（2–32 字）' });
    var catsInput = el('input', { placeholder: '负责类别，逗号分隔（空=全部）' });
    var capInput = el('input', { placeholder: '最大同时处理数（默认 20）' });
    var dutyInput = el('input', { type: 'checkbox' });
    dutyInput.checked = true;
    async function load() {
      try {
        var list = await BF.api('GET', '/api/ops/staff');
        BF.clear(box);
        BF.append(box, BF.buildTable(['ID', '账号', '显示名', '负责类别', '值班', '负载'], list, function (staff) {
          return [staff.id, '#' + staff.userId, staff.displayName, (staff.categories || []).join(',') || '全部', staff.onDuty ? '在岗' : '未值班', staff.openCount + '/' + staff.maxOpen];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function save() {
      try {
        await BF.api('POST', '/api/ops/staff', {
          userId: Number(userInput.value),
          displayName: nameInput.value.trim(),
          categories: catsInput.value.trim(),
          maxOpen: capInput.value.trim() ? Number(capInput.value.trim()) : null,
          onDuty: dutyInput.checked
        });
        BF.setStatus(status, '工作人员档案已保存', 'ok');
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '工作人员（派发与认领）' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      box,
      el('div', { className: 'row' }, userInput, nameInput, catsInput, capInput, el('label', {}, dutyInput, ' 值班'), el('button', { text: '保存工作人员', on: { click: save } })),
      el('p', { className: 'muted', text: '工作人员 = OPS 账号的值班/技能/容量档案；默认共享队列 + 认领，多工作人员时可按值班/类别/负载派发。' }),
      status
    );
    load();
    return card;
  }

  function metricsSection() {
    var status = el('p', { className: 'status' });
    var box = el('div', {});
    var assistantLine = el('p', { className: 'muted' });
    var LABELS = {
      openCount: '未结工单', unclaimedCount: '未派发', unclaimedOverdue: '未派发且首响超时',
      firstResponseMedianMinutes: '首响中位数（分）', resolveMedianMinutes: '解决中位数（分）',
      firstResponseMetRate: '首响达标率', resolveMetRate: '解决达标率', reopenRate: '重开率',
      satisfactionRate: '满意率', ratedCount: '评价数', kbHelpfulCount: '知识库有帮助', kbUnhelpfulCount: '知识库没帮助', kbHelpfulRate: '知识库有帮助率',
      kbSearchCount: '知识库搜索次数', kbHelpfulFeedbackCount: '知识库有帮助反馈', kbDeflectedCount: '知识库拦截（有帮助且窗口内未建单）', kbDeflectionRate: '知识库拦截率'
    };
    async function load() {
      try {
        var data = await BF.api('GET', '/api/ops/support/metrics');
        BF.clear(box);
        Object.keys(LABELS).forEach(function (key) {
          var value = data[key];
          BF.append(box, el('p', { className: 'muted', text: LABELS[key] + '：' + (value === null || value === undefined ? '—' : value) }));
        });
        var stats = data.assistant || {};
        if (stats.runs !== undefined) {
          BF.append(box, el('p', { className: 'muted', text: '助手运行：' + stats.runs + ' 次 · 草稿 ' + stats.draftRuns
            + ' · OK ' + stats.okRuns + ' · 降级 ' + stats.fallbackRuns + '（' + (stats.fallbackRate === null || stats.fallbackRate === undefined ? '—' : stats.fallbackRate) + '）'
            + ' · 平均耗时 ' + (stats.avgLatencyMs === null || stats.avgLatencyMs === undefined ? '—' : stats.avgLatencyMs) + ' ms' }));
          BF.append(box, el('p', { className: 'muted', text: '助手草稿采用：' + stats.adoptedDrafts + ' / ' + stats.draftRuns
            + '（采纳率 ' + (stats.adoptionRate === null || stats.adoptionRate === undefined ? '—' : stats.adoptionRate) + '）'
            + ' · 原样 ' + stats.verbatimAdoptions + ' · 修改后 ' + stats.editedAdoptions
            + '（修改率 ' + (stats.editRate === null || stats.editRate === undefined ? '—' : stats.editRate) + '）' }));
        }
        var assistant = await BF.api('GET', '/api/ops/support/assistant/status');
        assistantLine.textContent = '助手：provider=' + assistant.provider + '，llmConfigured=' + assistant.llmConfigured
          + (assistant.model ? '，model=' + assistant.model : '') + (assistant.reason ? '（' + assistant.reason + '）' : '');
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '工单指标' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      box, assistantLine, status
    );
    load();
    return card;
  }

  function kbSection() {
    var status = el('p', { className: 'status' });
    var box = el('div', {});
    var slugInput = el('input', { placeholder: 'slug（可空，自动生成）' });
    var titleInput = el('input', { placeholder: '标题（4–120 字）' });
    var bodyInput = el('textarea', { placeholder: '正文 Markdown（10–4000 字）', rows: '2' });
    var tagsInput = el('input', { placeholder: '关键词，逗号分隔' });
    var stateSelect = el('select', {}, el('option', { value: 'PUBLISHED', text: '发布 PUBLISHED' }), el('option', { value: 'DRAFT', text: '草稿 DRAFT' }));
    async function load() {
      try {
        var list = await BF.api('GET', '/api/ops/kb/articles');
        BF.clear(box);
        BF.append(box, BF.buildTable(['ID', 'slug', '标题', '关键词', '状态', '有帮助/没帮助'], list, function (a) {
          return [a.id, a.slug, a.title, (a.tags || []).join(','), a.status === 'PUBLISHED' ? '已发布' : '草稿', a.helpfulCount + ' / ' + a.unhelpfulCount];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function create() {
      try {
        await BF.api('POST', '/api/ops/kb/articles', { slug: slugInput.value.trim() || null, title: titleInput.value.trim(), bodyMd: bodyInput.value.trim(), tags: tagsInput.value.trim(), status: stateSelect.value });
        BF.setStatus(status, '文章已保存', 'ok');
        titleInput.value = '';
        bodyInput.value = '';
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '知识库（读者建单前自助检索）' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      box,
      el('div', { className: 'row' }, slugInput, titleInput, tagsInput, stateSelect),
      bodyInput,
      el('button', { text: '保存文章', on: { click: create } }),
      status
    );
    load();
    return card;
  }

  function outboundSection() {
    var status = el('p', { className: 'status' });
    var box = el('div', {});
    async function load() {
      try {
        var data = await BF.api('GET', '/api/ops/outbound-messages?limit=20');
        BF.clear(box);
        BF.append(box, BF.buildTable(
          ['ID', '时间', '通道', '收件人', '模板', '正文（mock 通道，含验证码仅供本地演示）'],
          data.items || [],
          function (m) {
            return [m.id, BF.formatTime(m.createdAt), m.channel, m.recipient, m.template, m.body];
          }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '外发消息（邮件 / 短信 mock）' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      box,
      status
    );
    load();
    return card;
  }

  function renderOps() {
    BF.clear(app);
    BF.append(app,
      overviewSection(),
      reconciliationSection(),
      adjustmentSection(),
      channelsSection(),
      pricingSection(),
      catalogSection(),
      usersSection(),
      ticketsSection(),
      staffSection(),
      kbSection(),
      metricsSection(),
      outboundSection(),
      auditSection()
    );
  }

  function boot() {
    refreshHeader();
    var user = BF.currentUser();
    if (user && user.role === 'OPS') {
      renderOps();
    } else {
      BF.clear(app);
      var note = el('p', { className: 'status' });
      if (user) {
        BF.setStatus(note, '当前账号不是运营角色，请退出后使用运营账号登录。', 'error');
      }
      BF.append(app, note, BF.loginPanel(function () {
        var next = BF.currentUser();
        if (next && next.role === 'OPS') {
          boot();
        } else {
          BF.clearSession();
          boot();
        }
      }));
    }
  }

  document.getElementById('logout').addEventListener('click', async function () {
    await BF.logout();
    boot();
  });

  boot();
})();
