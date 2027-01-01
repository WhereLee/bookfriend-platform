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

  function walletSection() {
    var box = el('div', { className: 'stats' });
    var status = el('p', { className: 'status' });
    async function load() {
      try {
        var wallet = await BF.api('GET', '/api/wallet');
        BF.clear(box);
        var stats = [
          ['订阅余额', BF.formatMicros(wallet.subBalanceMicros)],
          ['订阅可用', BF.formatMicros(wallet.subAvailableMicros)],
          ['额度包余额', BF.formatMicros(wallet.packBalanceMicros)],
          ['额度包可用', BF.formatMicros(wallet.packAvailableMicros)],
          ['总可用额度', BF.formatMicros(wallet.totalAvailableMicros)]
        ];
        stats.forEach(function (item) {
          BF.append(box, el('div', { className: 'stat' },
            el('div', { className: 'label', text: item[0] }),
            el('div', { className: 'value', text: item[1] })
          ));
        });
        BF.setStatus(status, '');
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '我的额度' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      box,
      status
    );
    load();
    return card;
  }

  function subscriptionSection() {
    var box = el('div', { className: 'stats' });
    var actionsBox = el('div', {});
    var status = el('p', { className: 'status' });
    async function load() {
      try {
        var sub = await BF.api('GET', '/api/me/subscription');
        BF.clear(box);
        BF.clear(actionsBox);
        if (!sub.active) {
          BF.append(box, el('p', {
            className: 'muted',
            text: sub.status === 'EXPIRED'
              ? '套餐已过期，订阅额度已清零；可重新购买套餐或使用额度包继续使用。'
              : '当前没有生效中的订阅套餐。'
          }));
          if (sub.planCode) {
            BF.append(actionsBox, el('p', {
              className: 'muted',
              text: '最近套餐：' + sub.planName + '（' + sub.planCode + '）'
            }));
          }
          BF.setStatus(status, '');
          return;
        }
        var stats = [
          ['当前套餐', sub.planName + '（' + sub.planCode + '）'],
          ['周期', BF.formatTime(sub.periodStart) + ' ~ ' + BF.formatTime(sub.periodEnd)],
          ['本期已用', BF.formatMicros(sub.periodUsedMicros) + ' / ' + BF.formatMicros(sub.includedMicros)],
          ['本期剩余', BF.formatMicros(sub.periodRemainingMicros)],
          ['自动续费', sub.autoRenew && sub.agreementSigned ? '已开启（到期自动扣款）' : '未开启'],
          ['下次扣款', sub.nextChargeAt ? BF.formatTime(sub.nextChargeAt) : '-'],
          ['宽限期至', sub.graceUntil ? BF.formatTime(sub.graceUntil) : '-'],
          ['扣款失败次数', String(sub.renewalFailures || 0)]
        ];
        stats.forEach(function (item) {
          BF.append(box, el('div', { className: 'stat' },
            el('div', { className: 'label', text: item[0] }),
            el('div', { className: 'value', text: item[1] })
          ));
        });
        if (sub.autoRenew && sub.agreementSigned) {
          BF.append(actionsBox, el('button', {
            className: 'secondary small',
            text: '取消自动续费',
            on: { click: cancelRenewal }
          }));
        } else {
          BF.append(actionsBox, el('button', {
            className: 'secondary small',
            text: '手动续订',
            on: { click: renew }
          }));
        }
        if (sub.allowedModels && sub.allowedModels.length) {
          BF.append(actionsBox, el('p', {
            className: 'muted',
            text: '套餐允许模型：' + sub.allowedModels.join('、')
          }));
        }
        BF.setStatus(status, '');
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function cancelRenewal() {
      BF.setStatus(status, '取消自动续费中…');
      try {
        await BF.api('POST', '/api/me/subscription/cancel-renewal');
        BF.setStatus(status, '已取消自动续费，本期额度继续可用至周期结束。', 'ok');
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function renew() {
      BF.setStatus(status, '创建续费订单中…');
      try {
        var order = await BF.api('POST', '/api/me/subscription/renew');
        await load();
        if (order.payUrl) {
          BF.append(actionsBox, el('p', {},
            el('a', { href: order.payUrl, target: '_blank', rel: 'noopener', text: '前往收银台支付' })));
        }
        BF.setStatus(status, '续费订单 ' + order.orderNo + ' 已创建，请完成支付。', 'ok');
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '我的套餐' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      box,
      actionsBox,
      status
    );
    load();
    return card;
  }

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

  function productsSection() {
    var status = el('p', { className: 'status' });
    var productsBox = el('div', {});
    var ordersBox = el('div', {});
    var refreshOrders;
    async function buy(product) {
      BF.setStatus(status, '创建订单中…');
      try {
        var order = await BF.api('POST', '/api/payment/orders', { productCode: product.code }, {
          'Idempotency-Key': BF.randomKey()
        });
        BF.setStatus(status, '订单已创建，请在收银台完成支付：' + order.orderNo, 'ok');
        await refreshOrders();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function loadProducts() {
      try {
        var data = await BF.api('GET', '/api/payment/products');
        BF.clear(productsBox);
        if (!data.products.length) {
          BF.append(productsBox, el('p', { className: 'muted', text: '暂无在售商品。' }));
          return;
        }
        BF.append(productsBox, BF.buildTable(['类型', '名称', '编码', '价格', '额度', '操作'], data.products, function (product) {
          return [
            product.productType === 'PLAN' ? '订阅套餐' : '额度包',
            product.name,
            product.code,
            BF.formatFen(product.priceCents),
            BF.formatMicros(product.includedMicros),
            el('button', {
              className: 'small',
              text: '下单',
              on: {
                click: function () {
                  buy(product);
                }
              }
            })
          ];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function refund(order) {
      var reason = window.prompt('退款原因（未使用额度包可整包退款）', '');
      if (reason === null) {
        return;
      }
      BF.setStatus(status, '申请退款中…');
      try {
        var result = await BF.api('POST', '/api/payment/orders/' + encodeURIComponent(order.orderNo) + '/refunds',
          { reason: reason }, { 'Idempotency-Key': BF.randomKey() });
        BF.setStatus(status, '退款单 ' + result.refundNo + ' 状态：' + result.status, 'ok');
        await refreshOrders();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var knownOrderStatus = {};
    var orderPollTimer = null;
    function scheduleOrderPoll(hasPending) {
      if (orderPollTimer) {
        window.clearTimeout(orderPollTimer);
        orderPollTimer = null;
      }
      if (!hasPending) return;
      orderPollTimer = window.setTimeout(function () { refreshOrders(); }, 5000);
    }
    refreshOrders = async function () {
      try {
        var data = await BF.api('GET', '/api/payment/orders');
        var pending = false;
        var justPaid = false;
        data.orders.forEach(function (order) {
          if (order.status === 'CREATED' || order.status === 'PAYING') pending = true;
          var previous = knownOrderStatus[order.orderNo];
          if (previous && previous !== 'PAID' && order.status === 'PAID') justPaid = true;
          knownOrderStatus[order.orderNo] = order.status;
        });
        scheduleOrderPoll(pending);
        if (justPaid) {
          BF.setStatus(status, '支付成功，正在刷新余额与套餐…', 'ok');
          window.setTimeout(function () { window.location.reload(); }, 600);
          return;
        }
        BF.clear(ordersBox);
        if (!data.orders.length) {
          BF.append(ordersBox, el('p', { className: 'muted', text: '还没有订单。' }));
          return;
        }
        BF.append(ordersBox, BF.buildTable(['订单号', '商品', '金额', '状态', '创建时间', '操作'], data.orders, function (order) {
          var actionCell = el('div', { className: 'row' });
          if (order.payUrl && (order.status === 'CREATED' || order.status === 'PAYING')) {
            BF.append(actionCell, el('a', {
              href: order.payUrl,
              target: '_blank',
              rel: 'noopener noreferrer',
              text: '去支付'
            }));
          }
          if (order.status === 'PAID' && order.productType === 'PACK') {
            BF.append(actionCell, el('button', {
              className: 'secondary small',
              text: '申请退款',
              on: {
                click: function () {
                  refund(order);
                }
              }
            }));
          }
          return [
            order.orderNo,
            order.productCode,
            BF.formatFen(order.amountFen),
            order.status,
            BF.formatTime(order.createdAt),
            actionCell
          ];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    };
    window.__bfRefreshOrders = refreshOrders;
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '充值 / 套餐' }),
        el('button', {
          className: 'secondary small',
          text: '刷新',
          on: {
            click: function () {
              loadProducts();
              refreshOrders();
            }
          }
        })
      ),
      productsBox,
      el('h3', { text: '我的订单' }),
      ordersBox,
      status
    );
    loadProducts();
    refreshOrders();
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
        el('a', { href: '/api/usage/requests.csv', text: '导出 CSV' })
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
        el('a', { href: '/api/wallet/ledger.csv', text: '导出 CSV' })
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

  function notificationSection() {
    var box = el('div', {});
    var count = el('span', { className: 'muted' });
    var status = el('p', { className: 'status' });
    async function load() {
      try {
        var data = await BF.api('GET', '/api/notifications?limit=20');
        count.textContent = '未读 ' + data.unreadCount + ' 条';
        BF.clear(box);
        if (!data.items.length) {
          BF.append(box, el('p', { className: 'muted', text: '暂无通知。' }));
          return;
        }
        var list = el('ul', { className: 'list' }, data.items.map(function (item) {
          var row = el('li', {},
            el('div', { className: 'row' },
              el('strong', { text: item.title }),
              el('span', { className: 'muted', text: BF.formatTime(item.createdAt) }),
              item.read ? el('span', { className: 'muted', text: '已读' }) : el('button', {
                className: 'secondary small',
                text: '标为已读',
                on: {
                  click: async function () {
                    try {
                      await BF.api('POST', '/api/notifications/' + item.id + '/read');
                      await load();
                    } catch (error) {
                      BF.setStatus(status, error.message, 'error');
                    }
                  }
                }
              })
            ),
            el('div', { text: item.body })
          );
          return row;
        }));
        BF.append(box, list);
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '站内通知' }),
        count,
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } }),
        el('button', {
          className: 'secondary small',
          text: '全部已读',
          on: {
            click: async function () {
              try {
                await BF.api('POST', '/api/notifications/read-all');
                await load();
              } catch (error) {
                BF.setStatus(status, error.message, 'error');
              }
            }
          }
        })
      ),
      box,
      status
    );
    load();
    return card;
  }

  function ticketsSection() {
    var status = el('p', { className: 'status' });
    var listBox = el('div', {});
    var detailBox = el('div', {});
    var STATUS_LABELS = {
      OPEN: '待处理', IN_PROGRESS: '处理中', RESOLVED: '已解决', CLOSED: '已结案'
    };
    var CATEGORY_LABELS = { BILLING: '计费', USAGE: '用量', ACCOUNT: '账号', OTHER: '其他' };
    var RESOLUTIONS = { EXPLAINED: '已说明', REFUNDED: '已退款', ADJUSTED: '已调账', NO_ACTION: '无需处理' };
    var category = el('select', {},
      el('option', { value: 'BILLING', text: '计费 BILLING' }),
      el('option', { value: 'USAGE', text: '用量 USAGE' }),
      el('option', { value: 'ACCOUNT', text: '账号 ACCOUNT' }),
      el('option', { value: 'OTHER', text: '其他 OTHER' })
    );
    var subject = el('input', { placeholder: '标题（4–120 字）' });
    var requestId = el('input', { placeholder: '关联请求编号（可选，如 bfreq_…）' });
    var orderNo = el('input', { placeholder: '关联订单号（可选，如 bfpay_…）' });
    var description = el('textarea', { placeholder: '描述你的问题（4–2000 字）', rows: '3' });

    async function load() {
      try {
        var data = await BF.api('GET', '/api/me/tickets?limit=20');
        BF.clear(listBox);
        if (!data.items || !data.items.length) {
          BF.append(listBox, el('p', { className: 'muted', text: '还没有工单。' }));
          return;
        }
        BF.append(listBox, BF.buildTable(
          ['工单号', '状态', '类别', '标题', '更新时间', '操作'],
          data.items,
          function (t) {
            return [
              t.ticketNo,
              STATUS_LABELS[t.status] || t.status,
              CATEGORY_LABELS[t.category] || t.category,
              t.subject,
              BF.formatTime(t.updatedAt),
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

    var kbQuery = el('input', { placeholder: '建单前先搜知识库（如：重复扣费 怎么退款）' });
    var kbBox = el('div', {});
    async function searchKb() {
      try {
        var hits = await BF.api('GET', '/api/kb/articles?q=' + encodeURIComponent(kbQuery.value.trim()));
        BF.clear(kbBox);
        if (!hits.length) {
          BF.append(kbBox, el('p', { className: 'muted', text: '知识库没有匹配文章，可以直接提交工单。' }));
          return;
        }
        hits.forEach(function (hit) {
          BF.append(kbBox, el('div', { className: 'kb-hit' },
            el('strong', { text: hit.title }),
            el('p', { className: 'muted', text: hit.bodyMd }),
            el('div', { className: 'row' },
              el('button', { className: 'secondary small', text: '有帮助（已解决）', on: { click: function () { BF.api('POST', '/api/kb/articles/' + hit.id + '/feedback', { helpful: true }).then(function () { BF.setStatus(status, '感谢反馈：已记录为有帮助', 'ok'); }).catch(function (error) { BF.setStatus(status, error.message, 'error'); }); } } }),
              el('button', { className: 'secondary small', text: '没解决', on: { click: function () { BF.api('POST', '/api/kb/articles/' + hit.id + '/feedback', { helpful: false }).then(function () { BF.setStatus(status, '已记录：请继续提交工单', 'ok'); }).catch(function (error) { BF.setStatus(status, error.message, 'error'); }); } } })
            )
          ));
        });
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }

    async function create() {
      var payload = {
        category: category.value,
        subject: subject.value.trim(),
        description: description.value.trim()
      };
      if (requestId.value.trim()) payload.requestId = requestId.value.trim();
      if (orderNo.value.trim()) payload.orderNo = orderNo.value.trim();
      try {
        var created = await BF.api('POST', '/api/me/tickets', payload);
        subject.value = '';
        description.value = '';
        requestId.value = '';
        orderNo.value = '';
        BF.setStatus(status, '工单已提交：' + created.ticketNo, 'ok');
        await load();
        renderDetail(created);
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }

    async function openDetail(ticketNo) {
      try {
        renderDetail(await BF.api('GET', '/api/me/tickets/' + encodeURIComponent(ticketNo)));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }

    function slaText(ticket) {
      var parts = [];
      if (ticket.firstResponseBreachedAt) {
        parts.push('首次响应已超时（' + BF.formatTime(ticket.firstResponseBreachedAt) + '）');
      } else if (ticket.firstRespondedAt) {
        parts.push('运营已响应（' + BF.formatTime(ticket.firstRespondedAt) + '）');
      } else if (ticket.firstResponseDueAt) {
        parts.push('首次响应截止 ' + BF.formatTime(ticket.firstResponseDueAt));
      }
      if (ticket.resolveBreachedAt) {
        parts.push('解决已超时（' + BF.formatTime(ticket.resolveBreachedAt) + '）');
      } else if (ticket.resolveDueAt) {
        parts.push('解决截止 ' + BF.formatTime(ticket.resolveDueAt));
      }
      return parts.join(' · ');
    }

    function satisfactionBlock(ticket) {
      if (ticket.status !== 'RESOLVED' && ticket.status !== 'CLOSED') return null;
      if (ticket.satisfaction !== null && ticket.satisfaction !== undefined) {
        return el('p', { className: 'muted', text: '我的评价：' + (ticket.satisfaction === 1 ? '满意' : '不满意') + (ticket.satisfactionNote ? ' · ' + ticket.satisfactionNote : '') });
      }
      var note = el('input', { placeholder: '评价说明（可选）' });
      function rate(satisfied) {
        BF.api('POST', '/api/me/tickets/' + encodeURIComponent(ticket.ticketNo) + '/satisfaction', { satisfied: satisfied, note: note.value.trim() })
          .then(function () { BF.setStatus(status, '评价已提交', 'ok'); openDetail(ticket.ticketNo); })
          .catch(function (error) { BF.setStatus(status, error.message, 'error'); });
      }
      return el('div', { className: 'row' },
        el('span', { className: 'muted', text: '这次处理你满意吗？' }),
        note,
        el('button', { className: 'secondary small', text: '满意', on: { click: function () { rate(true); } } }),
        el('button', { className: 'secondary small', text: '不满意', on: { click: function () { rate(false); } } })
      );
    }

    function renderDetail(ticket) {
      BF.clear(detailBox);
      var timelineBox = el('div', {});
      BF.api('GET', '/api/me/tickets/' + encodeURIComponent(ticket.ticketNo) + '/timeline').then(function (items) {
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
      var attachmentList = el('ul', { className: 'ticket-attachments' },
        (ticket.attachments || []).map(function (attachment) {
          return el('li', {},
            el('span', { className: 'muted', text: attachment.fileName + ' · ' + attachment.contentType + ' · ' + attachment.sizeBytes + ' B · ' + BF.formatTime(attachment.createdAt) }),
            el('button', {
              className: 'secondary small',
              text: '下载',
              on: {
                click: function () {
                  BF.download('/api/me/tickets/' + encodeURIComponent(ticket.ticketNo) + '/attachments/' + attachment.id, attachment.fileName)
                    .catch(function (error) { BF.setStatus(status, error.message, 'error'); });
                }
              }
            }),
            attachment.contentType.indexOf('image/') === 0 ? el('button', {
              className: 'secondary small',
              text: '预览',
              on: {
                click: function () {
                  BF.preview('/api/me/tickets/' + encodeURIComponent(ticket.ticketNo) + '/attachments/' + attachment.id)
                    .catch(function (error) { BF.setStatus(status, error.message, 'error'); });
                }
              }
            }) : null
          );
        }));
      var thread = el('ul', { className: 'ticket-thread' },
        (ticket.messages || []).map(function (message) {
          return el('li', {},
            el('span', { className: 'muted', text: (message.authorRole === 'OPS' ? '运营' : '我') + ' · ' + BF.formatTime(message.createdAt) }),
            el('p', { text: message.body })
          );
        }));
      var fileInput = el('input', { type: 'file' });
      var replyInput = el('textarea', { placeholder: '补充说明（1–2000 字）', rows: '3' });
      var closed = ticket.status === 'CLOSED';
      async function uploadFile() {
        var file = fileInput.files && fileInput.files[0];
        if (!file) {
          BF.setStatus(status, '请先选择文件（PNG / JPEG / WebP / PDF / 纯文本，≤2 MB）', 'error');
          return;
        }
        try {
          await BF.upload('/api/me/tickets/' + encodeURIComponent(ticket.ticketNo) + '/attachments', file);
          BF.setStatus(status, '附件已上传', 'ok');
          await openDetail(ticket.ticketNo);
        } catch (error) {
          BF.setStatus(status, error.message, 'error');
        }
      }
      async function reply() {
        try {
          var updated = await BF.api('POST', '/api/me/tickets/' + encodeURIComponent(ticket.ticketNo) + '/messages', { body: replyInput.value });
          BF.setStatus(status, ticket.status === 'RESOLVED' ? '已追问，工单重新打开' : '已补充', 'ok');
          renderDetail(updated);
          await load();
        } catch (error) {
          BF.setStatus(status, error.message, 'error');
        }
      }
      BF.append(detailBox,
        el('div', { className: 'ticket-detail' },
          el('div', { className: 'row' },
            el('strong', { text: ticket.ticketNo + ' · ' + ticket.subject }),
            el('span', { className: 'muted', text: (STATUS_LABELS[ticket.status] || ticket.status) + ' · ' + (CATEGORY_LABELS[ticket.category] || ticket.category) })
          ),
          el('p', { className: 'muted', text: '提交于 ' + BF.formatTime(ticket.createdAt)
            + (ticket.requestId ? ' · 请求编号 ' + ticket.requestId : '')
            + (ticket.orderNo ? ' · 订单号 ' + ticket.orderNo : '') }),
          el('p', { className: 'muted', text: 'SLA：' + slaText(ticket) }),
          el('p', { className: 'muted', text: ticket.assignedOpsId || ticket.staffName ? ('处理人：工作人员' + (ticket.staffName ? '（' + ticket.staffName + '）' : '')) : '处理人：待工作人员认领' }),
          satisfactionBlock(ticket),
          ticket.resolution ? el('p', { className: 'muted', text: '处理结论 ' + (RESOLUTIONS[ticket.resolution] || ticket.resolution) + (ticket.resolutionNote ? ' · ' + ticket.resolutionNote : '') }) : null,
          ticket.refundNo ? el('p', { className: 'muted', text: '关联退款单 ' + ticket.refundNo }) : null,
          el('h3', { text: '证据附件' }),
          attachmentList,
          closed ? el('p', { className: 'muted', text: '工单已结案，如需继续请新开工单。' }) : el('div', { className: 'row' }, fileInput, el('button', { className: 'secondary small', text: '上传附件', on: { click: uploadFile } })),
          el('h3', { text: '处理时间线' }),
          timelineBox,
          el('h3', { text: '沟通记录' }),
          thread,
          closed ? null : el('div', {},
            replyInput,
            el('button', { className: 'secondary small', text: '发送', on: { click: reply } })
          )
        ));
    }

    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '我的工单（扣费争议与咨询）' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      listBox,
      el('h3', { text: '提交新工单' }),
      el('div', { className: 'row' }, kbQuery, el('button', { className: 'secondary small', text: '先搜知识库', on: { click: searchKb } })),
      kbBox,
      el('div', { className: 'row' }, category, subject),
      el('div', { className: 'row' }, requestId, orderNo),
      description,
      el('button', { text: '提交工单', on: { click: create } }),
      detailBox,
      status
    );
    load();
    return card;
  }

  function renderReader() {
    BF.clear(app);
    BF.append(app,
      walletSection(),
      subscriptionSection(),
      productsSection(),
      usageSummarySection(),
      notificationSection(),
      usageSection(),
      ticketsSection(),
      ledgerSection(),
      tokenSection()
    );
  }

  function boot() {
    refreshHeader();
    if (BF.currentUser()) {
      renderReader();
    } else {
      BF.clear(app);
      BF.append(app, BF.loginPanel(boot));
    }
  }

  document.addEventListener('visibilitychange', function () {
    if (document.visibilityState === 'visible' && typeof window.__bfRefreshOrders === 'function') {
      window.__bfRefreshOrders();
    }
  });

  document.getElementById('logout').addEventListener('click', async function () {
    await BF.logout();
    boot();
  });

  boot();
})();
