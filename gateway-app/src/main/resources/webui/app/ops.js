(function () {
  'use strict';
  var BF = window.BF;
  var el = BF.el;
  var app = document.getElementById('app');
  var core = window.BFOps;

  function refreshHeader() {
    var user = BF.currentUser();
    document.getElementById('who').textContent = user ? user.email + '（' + user.role + '）' : '';
    document.getElementById('logout').classList.toggle('hidden', !user);
  }

  var SECTION_ORDER = [
    'overview', 'reconciliation', 'adjustment', 'approvals', 'orders',
    'channels', 'pricing', 'catalog', 'users', 'requests',
    'tickets', 'staff', 'kb', 'metrics', 'outbound', 'audit'
  ];

  function renderOps() {
    BF.clear(app);
    SECTION_ORDER.forEach(function (name) {
      var render = core.sections[name];
      if (render) {
        BF.append(app, render());
      }
    });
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
