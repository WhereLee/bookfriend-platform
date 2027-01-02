(function () {
  'use strict';
  var BF = window.BF;
  var app = document.getElementById('app');
  var sections = window.BFReader.sections;

  function refreshHeader() {
    var user = BF.currentUser();
    document.getElementById('who').textContent = user ? user.email + '（' + user.role + '）' : '';
    document.getElementById('logout').classList.toggle('hidden', !user);
  }

  function renderReader() {
    BF.clear(app);
    BF.append(app,
      sections.wallet(),
      sections.subscription(),
      sections.products(),
      sections.usageSummary(),
      sections.notification(),
      sections.usage(),
      sections.tickets(),
      sections.ledger(),
      sections.token()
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
