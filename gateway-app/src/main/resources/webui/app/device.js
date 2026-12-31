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

  function renderApprove() {
    BF.clear(app);
    var status = el('p', { className: 'status' });
    var code = el('input', { type: 'text', placeholder: '如 ABCD-EFGH', required: true, maxlength: '16' });
    var form = el('form', {
      className: 'card auth-card',
      on: {
        submit: async function (event) {
          event.preventDefault();
          BF.setStatus(status, '提交中…');
          try {
            var data = await BF.api('POST', '/api/auth/device/approve', { userCode: code.value.trim() });
            BF.setStatus(status, '已授权：' + data.status, 'ok');
          } catch (error) {
            BF.setStatus(status, error.message, 'error');
          }
        }
      }
    },
      el('h2', { text: '输入本地客户端显示的配对码' }),
      el('p', { className: 'muted', text: 'BookFriend 本地服务发起设备码登录后，在此确认授权。' }),
      el('label', {}, '配对码', code),
      el('button', { type: 'submit', text: '确认授权' }),
      status
    );
    BF.append(app, form);
  }

  function boot() {
    refreshHeader();
    if (BF.currentUser()) {
      renderApprove();
    } else {
      BF.clear(app);
      BF.append(app, BF.loginPanel(boot));
    }
  }

  document.getElementById('logout').addEventListener('click', async function () {
    await BF.logout();
    boot();
  });

  boot();
})();
