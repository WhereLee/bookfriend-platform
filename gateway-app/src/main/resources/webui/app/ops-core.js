(function () {
  'use strict';
  var BF = window.BF;
  window.BFOps = {
    sections: {},
    field: function (label, input) {
      return BF.el('label', {}, label, input);
    },
    numberValue: function (input) {
      var parsed = Number(input.value);
      return Number.isFinite(parsed) ? parsed : 0;
    }
  };
})();
