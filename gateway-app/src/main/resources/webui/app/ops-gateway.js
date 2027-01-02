(function () {
  'use strict';
  var core = window.BFOps;
  var BF = window.BF;
  var el = BF.el;
  var field = core.field;
  var numberValue = core.numberValue;

  function channelsSection() {
    var status = el('p', { className: 'status' });
    var listBox = el('div', {});
    var provider = el('input', { type: 'text', placeholder: 'provider 如 deepseek', maxlength: '32' });
    var baseUrl = el('input', { type: 'text', placeholder: 'https://api.example.com/v1', maxlength: '255' });
    var apiKey = el('input', { type: 'password', placeholder: '上游 API Key（只写不读）', maxlength: '512' });
    var modelId = el('input', { type: 'text', placeholder: '模型 id', maxlength: '64' });
    var contextWindow = el('input', { type: 'number', value: '32768', min: '1' });
    var maxOutput = el('input', { type: 'number', value: '4096', min: '1' });
    var weight = el('input', { type: 'number', value: '100', min: '1' });
    var maxConcurrency = el('input', { type: 'number', value: '100', min: '1' });

    async function load() {
      try {
        var channels = await BF.api('GET', '/api/ops/channels');
        BF.clear(listBox);
        BF.append(listBox, BF.buildTable(['ID', 'Provider', 'Base URL', 'Key', '模型', '权重', '并发', '状态', '操作'],
          channels, function (channel) {
            var models = (channel.models || []).map(function (model) {
              return model.id + ' (' + model.contextWindow + '/' + model.maxOutputTokens + ')';
            }).join(', ');
            var action = el('button', {
              className: 'secondary small',
              text: channel.status === 'ACTIVE' ? '停用' : '启用',
              on: {
                click: async function () {
                  try {
                    await BF.api('PATCH', '/api/ops/channels/' + channel.id, {
                      status: channel.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
                    });
                    await load();
                  } catch (error) {
                    BF.setStatus(status, error.message, 'error');
                  }
                }
              }
            });
            return [channel.id, channel.provider, channel.baseUrl, channel.apiKeyMasked, models,
              channel.weight, channel.maxConcurrency, channel.status, action];
          }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }

    async function create() {
      BF.setStatus(status, '创建中…');
      try {
        var created = await BF.api('POST', '/api/ops/channels', {
          provider: provider.value.trim(),
          baseUrl: baseUrl.value.trim(),
          apiKey: apiKey.value,
          models: [{
            id: modelId.value.trim(),
            displayName: modelId.value.trim(),
            contextWindow: numberValue(contextWindow),
            maxOutputTokens: numberValue(maxOutput)
          }],
          weight: numberValue(weight),
          maxConcurrency: numberValue(maxConcurrency)
        });
        apiKey.value = '';
        BF.setStatus(status, '已创建通道 #' + created.id + '（Key 仅显示脱敏：' + created.apiKeyMasked + '）', 'ok');
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }

    var card = el('section', { className: 'card' },
      el('h2', { text: '上游通道' }),
      listBox,
      el('h3', { text: '新增通道' }),
      el('div', { className: 'form-grid' },
        field('Provider', provider),
        field('Base URL（需命中域名白名单）', baseUrl),
        field('API Key', apiKey),
        field('模型 ID', modelId),
        field('上下文窗口', contextWindow),
        field('最大输出', maxOutput),
        field('权重', weight),
        field('最大并发', maxConcurrency)
      ),
      el('div', { className: 'row' },
        el('button', { text: '创建通道', on: { click: create } }),
        el('button', { className: 'secondary', text: '刷新', on: { click: load } })
      ),
      status
    );
    load();
    return card;
  }

  function pricingSection() {
    var status = el('p', { className: 'status' });
    var listBox = el('div', {});
    var model = el('input', { type: 'text', placeholder: '模型 id', maxlength: '64' });
    var inputPrice = el('input', { type: 'number', placeholder: '输入单价 micros/百万 token', min: '0' });
    var outputPrice = el('input', { type: 'number', placeholder: '输出单价 micros/百万 token', min: '0' });
    async function load() {
      try {
        var rules = await BF.api('GET', '/api/ops/pricing-rules');
        BF.clear(listBox);
        BF.append(listBox, BF.buildTable(['ID', '模型', '输入单价', '输出单价', '生效时间', '创建人', '创建时间'], rules, function (rule) {
          return [rule.id, rule.model, rule.inputPriceMicrosPerMillion, rule.outputPriceMicrosPerMillion,
            BF.formatTime(rule.effectiveFrom), rule.createdBy || '-', BF.formatTime(rule.createdAt)];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function create() {
      BF.setStatus(status, '创建中…');
      try {
        var rule = await BF.api('POST', '/api/ops/pricing-rules', {
          model: model.value.trim(),
          inputPriceMicrosPerMillion: numberValue(inputPrice),
          outputPriceMicrosPerMillion: numberValue(outputPrice)
        });
        BF.setStatus(status, '已新增价格版本 #' + rule.id + '（只增不改，历史请求不受影响）', 'ok');
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('h2', { text: '价格版本（只增不改）' }),
      listBox,
      el('div', { className: 'form-grid' },
        field('模型', model),
        field('输入单价（micros/百万 token，2 元 = 2000000）', inputPrice),
        field('输出单价（micros/百万 token）', outputPrice)
      ),
      el('div', { className: 'row' },
        el('button', { text: '新增价格版本', on: { click: create } }),
        el('button', { className: 'secondary', text: '刷新', on: { click: load } })
      ),
      status
    );
    load();
    return card;
  }

  function catalogSection() {
    var status = el('p', { className: 'status' });
    var plansBox = el('div', {});
    var packsBox = el('div', {});
    var planCode = el('input', { type: 'text', placeholder: '编码，如 reader-plus', maxlength: '32' });
    var planName = el('input', { type: 'text', placeholder: '套餐名称', maxlength: '64' });
    var planPrice = el('input', { type: 'number', placeholder: '价格（分）', min: '0' });
    var planDays = el('input', { type: 'number', placeholder: '周期天数', min: '1', value: '30' });
    var planIncluded = el('input', { type: 'number', placeholder: '额度 micros', min: '0' });
    var planRpm = el('input', { type: 'number', placeholder: 'RPM', min: '1', value: '60' });
    var planTpm = el('input', { type: 'number', placeholder: 'TPM', min: '1', value: '100000' });
    var planConcurrency = el('input', { type: 'number', placeholder: '并发', min: '1', value: '5' });
    async function load() {
      try {
        var plans = await BF.api('GET', '/api/ops/plans');
        BF.clear(plansBox);
        BF.append(plansBox, BF.buildTable(['ID', '编码', '名称', '价格', '周期', '额度', '并发/RPM/TPM', '白名单模型', '状态', '操作'], plans, function (plan) {
          function patchPlan(body, done) {
            BF.api('PATCH', '/api/ops/plans/' + plan.id, body)
              .then(function () {
                BF.setStatus(status, done, 'ok');
                load();
              })
              .catch(function (error) {
                BF.setStatus(status, error.message, 'error');
              });
          }
          function editPrice() {
            var value = window.prompt('新价格（分）', String(plan.priceCents));
            if (value === null || value === '') {
              return;
            }
            patchPlan({ priceCents: Number(value) }, '套餐价格已更新');
          }
          function toggleStatus() {
            patchPlan({ status: plan.status === 'ACTIVE' ? 'INACTIVE' : 'ACTIVE' }, '套餐状态已更新');
          }
          return [plan.id, plan.code, plan.name, BF.formatFen(plan.priceCents), plan.periodDays + ' 天',
            BF.formatMicros(plan.includedMicros),
            plan.maxConcurrency + ' / ' + plan.rpmLimit + ' / ' + plan.tpmLimit,
            plan.allowedModels ? plan.allowedModels.join(', ') : '全部', plan.status,
            el('div', { className: 'row' },
              el('button', { className: 'secondary small', text: '改价', on: { click: editPrice } }),
              el('button', { className: 'secondary small', text: plan.status === 'ACTIVE' ? '下架' : '上架', on: { click: toggleStatus } })
            )];
        }));
        var packs = await BF.api('GET', '/api/ops/credit-packs');
        BF.clear(packsBox);
        BF.append(packsBox, BF.buildTable(['ID', '编码', '名称', '价格', '额度', '状态', '操作'], packs, function (pack) {
          function patchPack(body, done) {
            BF.api('PATCH', '/api/ops/credit-packs/' + pack.id, body)
              .then(function () {
                BF.setStatus(status, done, 'ok');
                load();
              })
              .catch(function (error) {
                BF.setStatus(status, error.message, 'error');
              });
          }
          function editPrice() {
            var value = window.prompt('新价格（分）', String(pack.priceCents));
            if (value === null || value === '') {
              return;
            }
            patchPack({ priceCents: Number(value) }, '额度包价格已更新');
          }
          function toggleStatus() {
            patchPack({ status: pack.status === 'ACTIVE' ? 'INACTIVE' : 'ACTIVE' }, '额度包状态已更新');
          }
          return [pack.id, pack.code, pack.name, BF.formatFen(pack.priceCents), BF.formatMicros(pack.includedMicros), pack.status,
            el('div', { className: 'row' },
              el('button', { className: 'secondary small', text: '改价', on: { click: editPrice } }),
              el('button', { className: 'secondary small', text: pack.status === 'ACTIVE' ? '下架' : '上架', on: { click: toggleStatus } })
            )];
        }));
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    async function createPlan() {
      BF.setStatus(status, '创建中…');
      try {
        await BF.api('POST', '/api/ops/plans', {
          code: planCode.value.trim(),
          name: planName.value.trim(),
          priceCents: numberValue(planPrice),
          periodDays: numberValue(planDays),
          includedMicros: numberValue(planIncluded),
          maxConcurrency: numberValue(planConcurrency),
          rpmLimit: numberValue(planRpm),
          tpmLimit: numberValue(planTpm),
          allowedModels: null
        });
        BF.setStatus(status, '套餐已创建', 'ok');
        await load();
      } catch (error) {
        BF.setStatus(status, error.message, 'error');
      }
    }
    var card = el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h2', { text: '套餐与额度包' }),
        el('button', { className: 'secondary small', text: '刷新', on: { click: load } })
      ),
      plansBox,
      el('h3', { text: '新增套餐' }),
      el('div', { className: 'form-grid' },
        field('编码', planCode),
        field('名称', planName),
        field('价格（分）', planPrice),
        field('周期天数', planDays),
        field('额度（micros）', planIncluded),
        field('并发', planConcurrency),
        field('RPM', planRpm),
        field('TPM', planTpm)
      ),
      el('div', { className: 'row' }, el('button', { text: '创建套餐', on: { click: createPlan } })),
      el('h3', { text: '额度包' }),
      packsBox,
      status
    );
    load();
    return card;
  }

  core.sections['channels'] = channelsSection;
  core.sections['pricing'] = pricingSection;
  core.sections['catalog'] = catalogSection;
})();
