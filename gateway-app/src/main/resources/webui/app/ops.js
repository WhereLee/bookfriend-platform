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
            })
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
            on: { click: function () { act('POST', '/api/ops/tickets/' + encodeURIComponent(ticket.ticketNo) + '/messages', { body: replyInput.value }, '已回复并通知读者'); } }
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
          on: { click: function () { act('POST', '/api/ops/tickets/' + encodeURIComponent(ticket.ticketNo) + '/close', {}, '已结案'); } }
        }));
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
          attachmentList,
          thread,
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
