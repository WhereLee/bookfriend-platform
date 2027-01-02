(function () {
  'use strict';
  var BF = window.BF;
  var el = BF.el;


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
      BF.api('GET', '/api/me/tickets/' + encodeURIComponent(ticket.ticketNo) + '/timeline').then(function (page) {
        var items = (page && page.items) || [];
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
          el('p', { className: 'muted', text: ticket.staffName ? ('处理人：' + ticket.staffName) : '处理人：待工作人员认领' }),
          satisfactionBlock(ticket),
          ticket.resolution ? el('p', { className: 'muted', text: '处理结论 ' + (RESOLUTIONS[ticket.resolution] || ticket.resolution) + (ticket.resolutionNote ? ' · ' + ticket.resolutionNote : '') }) : null,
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

  window.BFReader.sections.notification = notification;
  window.BFReader.sections.tickets = tickets;
})();
