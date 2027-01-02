(function () {
  'use strict';
  var BF = window.BF;
  var el = BF.el;
  var safePayUrl = window.BFReader.safePayUrl;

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
        if (safePayUrl(order.payUrl)) {
          BF.append(actionsBox, el('p', {},
            el('a', { href: safePayUrl(order.payUrl), target: '_blank', rel: 'noopener noreferrer', text: '前往收银台支付' })));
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
          if (safePayUrl(order.payUrl) && (order.status === 'CREATED' || order.status === 'PAYING')) {
            BF.append(actionCell, el('a', {
              href: safePayUrl(order.payUrl),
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

  window.BFReader.sections.wallet = wallet;
  window.BFReader.sections.subscription = subscription;
  window.BFReader.sections.products = products;
})();
