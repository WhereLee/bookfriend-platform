(function () {
  'use strict';
  var core = window.BFOps;
  var BF = window.BF;
  var el = BF.el;
  var field = core.field;
  var numberValue = core.numberValue;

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

  core.sections['overview'] = overviewSection;
})();
