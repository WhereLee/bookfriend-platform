(function () {
  'use strict';
  var BF = window.BF;
  var el = BF.el;


  function usageSummarySection() {
    var box = el('div', { className: 'stats' });
    var tableBox = el('div', {});
    var actionNote = el('p', { className: 'muted' });
    var status = el('p', { className: 'status' });
    async function load() {
      try {
        var data = await BF.api('GET', '/api/usage/summary');
        BF.clear(box);
        BF.clear(tableBox);
        BF.clear(actionNote);
        var failed = data.failedRequests;
        var stats = [
          ['统计区间', BF.formatTime(data.from) + ' ~ ' + BF.formatTime(data.to)],
          ['近 7 日日均消耗', BF.formatMicros(data.recentDailyBurnMicros)],
          ['预计可用天数', data.estimatedDaysRemaining === null ? '暂无消耗数据' : String(data.estimatedDaysRemaining) + ' 天'],
          ['失败请求', failed.failed + ' 次（计费 ' + failed.charged + ' 次 / 释放 ' + failed.released + ' 次，计费 '
            + BF.formatMicros(failed.chargedMicros) + '）']
        ];
        stats.forEach(function (item) {
          BF.append(box, el('div', { className: 'stat' },
            el('div', { className: 'label', text: item[0] }),
            el('div', { className: 'value', text: item[1] })
          ));
        });
        if (data.byModel.length) {
          BF.append(tableBox, BF.buildTable(
            ['模型', '请求', '失败', 'Prompt Tokens', 'Completion Tokens', '费用', '相对倍率'],
            data.byModel,
            function (item) {
              return [
                item.model,
                item.requests,
                item.failedRequests,
                item.promptTokens,
                item.completionTokens,
                BF.formatMicros(item.costMicros),
                item.multiplier === null ? '-' : Number(item.multiplier).toFixed(2) + 'x'
              ];
            }
          ));
        }
        if (data.actions && data.actions.length) {
          var parts = data.actions.map(function (action) {
            if (action.type === 'TOP_UP') {
              return '可购买额度包：' + (action.productCodes || []).join('、');
            }
            if (action.type === 'UPGRADE') {
              return '可订阅/升级套餐：' + (action.planCodes || []).join('、');
            }
            if (action.type === 'WAIT_RESET') {
              return '额度将于 ' + BF.formatTime(action.at) + ' 重置';
            }
            return action.type;
          });
          BF.append(actionNote, el('span', { text: '下一步：' + parts.join('；') }));
        }
        BF.setStatus(status, '');
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '用量汇总' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      box,
      tableBox,
      actionNote,
      status
    );
    load();
    return card;
  }

  function usageSection() {
    var box = el('div', {});
    var status = el('p', { className: 'status' });
    async function load() {
      try {
        var data = await BF.api('GET', '/api/usage/requests?limit=20');
        BF.clear(box);
        if (!data.items.length) {
          BF.append(box, el('p', { className: 'muted', text: '暂无请求记录。' }));
          return;
        }
        BF.append(box, BF.buildTable(['请求 ID', '模型', '状态', '结算', 'Tokens', '费用', '时间'], data.items, function (item) {
          var tokens = (item.promptTokens === null ? '-' : item.promptTokens) + ' / '
            + (item.completionTokens === null ? '-' : item.completionTokens);
          return [
            el('span', { className: 'mono', text: item.requestId }),
            item.model,
            item.status,
            item.settleStatus,
            tokens,
            item.costMicros === null ? '-' : BF.formatMicros(item.costMicros),
            BF.formatTime(item.createdAt)
          ];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '最近用量（不含对话正文）' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } }),
        el('button', { className: 'secondary small', text: '导出 CSV', on: { click: function () { BF.download('/api/usage/requests.csv', 'usage-requests.csv'); } } })
      ),
      box,
      status
    );
    load();
    return card;
  }

  function ledgerSection() {
    var box = el('div', {});
    var status = el('p', { className: 'status' });
    async function load() {
      try {
        var data = await BF.api('GET', '/api/wallet/ledger?limit=20');
        BF.clear(box);
        if (!data.items.length) {
          BF.append(box, el('p', { className: 'muted', text: '暂无账本分录。' }));
          return;
        }
        BF.append(box, BF.buildTable(['时间', '账户', '类型', '金额', '备注'], data.items, function (item) {
          return [
            BF.formatTime(item.createdAt),
            item.accountType,
            item.entryType,
            BF.formatMicros(item.amountMicros),
            item.note || '-'
          ];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '账本明细' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } }),
        el('button', { className: 'secondary small', text: '导出 CSV', on: { click: function () { BF.download('/api/wallet/ledger.csv', 'wallet-ledger.csv'); } } })
      ),
      box,
      status
    );
    load();
    return card;
  }

  function tokenSection() {
    var status = el('p', { className: 'status' });
    var createdBox = el('div', {});
    var listBox = el('div', {});
    var name = el('input', { type: 'text', placeholder: '令牌名称，如 bookfriend-cli', maxlength: '64' });
    async function load() {
      try {
        var data = await BF.api('GET', '/api/service-tokens');
        BF.clear(listBox);
        if (!data.tokens.length) {
          BF.append(listBox, el('p', { className: 'muted', text: '暂无服务令牌。' }));
          return;
        }
        BF.append(listBox, BF.buildTable(['名称', '前缀', '状态', '最近使用', '创建时间', '操作'], data.tokens, function (token) {
          var cell = token.status === 'ACTIVE'
            ? el('button', {
              className: 'danger small',
              text: '吊销',
              on: {
                click: async function () {
                  try {
                    await BF.api('DELETE', '/api/service-tokens/' + token.id);
                    await load();
                  } catch (error) {
                    BF.setStatus(status, error.message, 'error');
                  }
                }
              }
            })
            : '-';
          return [
            token.name,
            token.prefix,
            token.status,
            BF.formatTime(token.lastUsedAt),
            BF.formatTime(token.createdAt),
            cell
          ];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function create() {
      if (!name.value.trim()) {
        BF.setStatus(status, '请填写令牌名称', 'error');
        return;
      }
      try {
        var data = await BF.api('POST', '/api/service-tokens', { name: name.value.trim() });
        BF.clear(createdBox);
        BF.append(createdBox,
          el('p', { className: 'muted', text: '令牌只显示这一次，请妥善保存：' }),
          el('p', { className: 'mono', text: data.token }));
        name.value = '';
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('h2', { text: '服务令牌（sk-bf-，供 BookFriend 本地客户端使用）' }),
      el('div', { className: 'row' },
        name,
        el('button', { text: '创建令牌', on: { click: create } }),
        el('button', { className: 'secondary', text: '刷新', on: { click: load } })
      ),
      createdBox,
      listBox,
      status
    );
    load();
    return card;
  }

  window.BFReader.sections.usageSummary = usageSummary;
  window.BFReader.sections.usage = usage;
  window.BFReader.sections.ledger = ledger;
  window.BFReader.sections.token = token;
})();
