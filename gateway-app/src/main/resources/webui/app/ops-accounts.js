(function () {
  'use strict';
  var core = window.BFOps;
  var BF = window.BF;
  var el = BF.el;
  var field = core.field;
  var numberValue = core.numberValue;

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
          function resetPassword() {
            var reason = window.prompt('重置原因（必填，写入审计）', '');
            if (!reason) {
              return;
            }
            BF.api('POST', '/api/ops/users/' + user.id + '/reset-password', { reason: reason })
              .then(function (result) {
                window.alert('临时密码：' + result.temporaryPassword
                  + '\n有效期至：' + BF.formatTime(result.expiresAt)
                  + '\n首次登录后须立即修改密码。');
              })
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
            el('div', { className: 'row' },
              el('button', {
                className: user.status === 'ACTIVE' ? 'danger small' : 'secondary small',
                text: user.status === 'ACTIVE' ? '停用' : '启用',
                on: { click: toggle }
              }),
              el('button', { className: 'secondary small', text: '重置密码', on: { click: resetPassword } })
            )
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

  function outboundSection() {
    var status = el('p', { className: 'status' });
    var box = el('div', {});
    async function load() {
      try {
        var data = await BF.api('GET', '/api/ops/outbound-messages?limit=20');
        BF.clear(box);
        BF.append(box, BF.buildTable(
          ['ID', '时间', '通道', '收件人（脱敏）', '模板', '正文（验证码已脱敏）'],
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

  function requestsSection() {
    var status = el('p', { className: 'status' });
    var box = el('div', {});
    var requestIdInput = el('input', { type: 'text', placeholder: '请求编号（bfreq_...）' });
    var userIdInput = el('input', { type: 'number', placeholder: '用户 ID（可选）', min: '1' });
    async function load() {
      try {
        var params = 'limit=50';
        if (requestIdInput.value.trim()) {
          params += '&requestId=' + encodeURIComponent(requestIdInput.value.trim());
        }
        if (userIdInput.value.trim()) {
          params += '&userId=' + encodeURIComponent(userIdInput.value.trim());
        }
        var data = await BF.api('GET', '/api/ops/requests?' + params);
        BF.clear(box);
        if (!data.items.length) {
          BF.append(box, el('p', { className: 'muted', text: '没有匹配的请求记录。' }));
          return;
        }
        BF.append(box, BF.buildTable(['请求编号', '用户', '模型', '状态', '结算状态', 'Token(入/出)', '费用', '错误码', '时间'], data.items, function (row) {
          return [row.requestId, row.userId, row.model, row.status, row.settleStatus,
            (row.promptTokens || 0) + ' / ' + (row.completionTokens || 0),
            row.costMicros == null ? '-' : BF.formatMicros(row.costMicros),
            row.errorCode || '-', BF.formatTime(row.createdAt)];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '请求查询（按请求编号 / 用户）' }),
        el('button', { className: 'secondary small', text: '查询', on: { click: load } })
      ),
      el('div', { className: 'row' }, requestIdInput, userIdInput),
      box,
      status
    );
    load();
    return card;
  }


  core.sections['users'] = usersSection;
  core.sections['audit'] = auditSection;
  core.sections['outbound'] = outboundSection;
  core.sections['requests'] = requestsSection;
})();
