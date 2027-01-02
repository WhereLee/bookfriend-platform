(function () {
  'use strict';
  // Shared reader shell namespace: section functions are registered per module and rendered by reader.js.
  window.BFReader = { sections: {} };

  // OPS-31: only http(s) checkout URLs may be rendered as links (no javascript:/data: schemes).
  function safePayUrl(url) {
    return typeof url === 'string' && /^https?:\/\//i.test(url) ? url : null;
  }

  window.BFReader.safePayUrl = safePayUrl;
})();
