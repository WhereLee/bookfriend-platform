(function () {
  'use strict';

  var ACCESS_KEY = 'bf_gw_access';
  var REFRESH_KEY = 'bf_gw_refresh';
  var USER_KEY = 'bf_gw_user';

  function el(tag, attrs) {
    var node = document.createElement(tag);
    var options = attrs || {};
    Object.keys(options).forEach(function (key) {
      var value = options[key];
      if (value === null || value === undefined) {
        return;
      }
      if (key === 'text') {
        node.textContent = String(value);
      } else if (key === 'className') {
        node.className = value;
      } else if (key === 'on') {
        Object.keys(value).forEach(function (eventName) {
          node.addEventListener(eventName, value[eventName]);
        });
      } else if (key === 'dataset') {
        Object.keys(value).forEach(function (dataKey) {
          node.dataset[dataKey] = value[dataKey];
        });
      } else if (key === 'disabled' || key === 'checked' || key === 'selected') {
        node[key] = Boolean(value);
      } else {
        node.setAttribute(key, value);
      }
    });
    for (var i = 2; i < arguments.length; i++) {
      append(node, arguments[i]);
    }
    return node;
  }

  function append(parent, child) {
    if (child === null || child === undefined || child === false) {
      return;
    }
    if (Array.isArray(child)) {
      child.forEach(function (item) {
        append(parent, item);
      });
      return;
    }
    if (child instanceof Node) {
      parent.appendChild(child);
    } else {
      parent.appendChild(document.createTextNode(String(child)));
    }
  }

  function clear(node) {
    while (node.firstChild) {
      node.removeChild(node.firstChild);
    }
  }

  function saveSession(session) {
    sessionStorage.setItem(ACCESS_KEY, session.accessToken);
    sessionStorage.setItem(REFRESH_KEY, session.refreshToken);
    sessionStorage.setItem(USER_KEY, JSON.stringify(session.user));
  }

  function currentUser() {
    var raw = sessionStorage.getItem(USER_KEY);
    return raw ? JSON.parse(raw) : null;
  }

  function accessToken() {
    return sessionStorage.getItem(ACCESS_KEY);
  }

  function refreshToken() {
    return sessionStorage.getItem(REFRESH_KEY);
  }

  function clearSession() {
    sessionStorage.removeItem(ACCESS_KEY);
    sessionStorage.removeItem(REFRESH_KEY);
    sessionStorage.removeItem(USER_KEY);
  }

  async function refreshSession() {
    var token = refreshToken();
    if (!token) {
      return false;
    }
    var response = await fetch('/api/auth/refresh', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ refreshToken: token })
    });
    if (!response.ok) {
      clearSession();
      return false;
    }
    var data = await response.json();
    sessionStorage.setItem(ACCESS_KEY, data.accessToken);
    sessionStorage.setItem(REFRESH_KEY, data.refreshToken);
    return true;
  }

  async function rawRequest(method, path, body, extraHeaders) {
    var headers = Object.assign({}, extraHeaders || {});
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
    }
    var token = accessToken();
    if (token) {
      headers.Authorization = 'Bearer ' + token;
    }
    return fetch(path, {
      method: method,
      headers: headers,
      body: body === undefined ? undefined : JSON.stringify(body)
    });
  }

  async function request(method, path, body, extraHeaders) {
    var response = await rawRequest(method, path, body, extraHeaders);
    if (response.status === 401 && refreshToken()) {
      var refreshed = await refreshSession();
      if (refreshed) {
        response = await rawRequest(method, path, body, extraHeaders);
      }
    }
    return response;
  }

  function errorMessage(data, status) {
    if (data && data.error) {
      return data.error.code + ': ' + data.error.message;
    }
    return 'HTTP ' + status;
  }

  async function api(method, path, body, extraHeaders) {
    var response = await request(method, path, body, extraHeaders);
    var text = await response.text();
    var data = null;
    if (text) {
      try {
        data = JSON.parse(text);
      } catch (ignored) {
        data = text;
      }
    }
    if (!response.ok) {
      throw new Error(errorMessage(data, response.status));
    }
    return data;
  }

  async function download(path, fallbackName) {
    var response = await request('GET', path);
    if (!response.ok) {
      var message = 'HTTP ' + response.status;
      try {
        var data = await response.json();
        if (data && data.error) {
          message = data.error.code + ': ' + data.error.message;
        }
      } catch (ignored) {
        message = message;
      }
      throw new Error(message);
    }
    var blob = await response.blob();
    var name = fallbackName || 'attachment';
    var disposition = response.headers.get('Content-Disposition') || '';
    var match = /filename\*=UTF-8''([^;]+)/i.exec(disposition) || /filename="?([^";]+)"?/i.exec(disposition);
    if (match) {
      try {
        name = decodeURIComponent(match[1]);
      } catch (ignored) {
        name = match[1];
      }
    }
    var url = URL.createObjectURL(blob);
    var link = document.createElement('a');
    link.href = url;
    link.download = name;
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    window.setTimeout(function () { URL.revokeObjectURL(url); }, 1000);
    return name;
  }

  async function preview(path) {
    var response = await request('GET', path);
    if (!response.ok) {
      throw new Error('HTTP ' + response.status);
    }
    var blob = await response.blob();
    var url = URL.createObjectURL(blob);
    window.open(url, '_blank', 'noopener');
    window.setTimeout(function () { URL.revokeObjectURL(url); }, 60000);
  }

  async function upload(path, file) {
    var form = new FormData();
    form.append('file', file);
    var headers = {};
    var token = accessToken();
    if (token) {
      headers.Authorization = 'Bearer ' + token;
    }
    var response = await fetch(path, { method: 'POST', headers: headers, body: form });
    var text = await response.text();
    var data = null;
    if (text) {
      try {
        data = JSON.parse(text);
      } catch (ignored) {
        data = text;
      }
    }
    if (!response.ok) {
      throw new Error(errorMessage(data, response.status));
    }
    return data;
  }

  async function login(email, password) {
    var response = await fetch('/api/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ email: email, password: password })
    });
    var data = await response.json();
    if (!response.ok) {
      throw new Error(errorMessage(data, response.status));
    }
    saveSession(data);
    return data;
  }

  async function register(email, password) {
    var response = await fetch('/api/auth/register', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ email: email, password: password })
    });
    var data = await response.json();
    if (!response.ok) {
      throw new Error(errorMessage(data, response.status));
    }
    saveSession(data);
    return data;
  }

  async function logout() {
    var token = refreshToken();
    if (token) {
      try {
        await fetch('/api/auth/logout', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ refreshToken: token })
        });
      } catch (ignored) {
        // local logout still clears the session
      }
    }
    clearSession();
  }

  function formatMicros(value) {
    return (Number(value || 0) / 1000000).toFixed(4) + ' 元';
  }

  function formatFen(value) {
    var fen = Number(value || 0);
    return '¥' + Math.floor(fen / 100) + '.' + String(fen % 100).padStart(2, '0');
  }

  function formatTime(value) {
    if (!value) {
      return '-';
    }
    return new Date(value).toLocaleString('zh-CN');
  }

  function randomKey() {
    if (window.crypto && window.crypto.randomUUID) {
      return window.crypto.randomUUID();
    }
    return 'k-' + Date.now() + '-' + Math.random().toString(16).slice(2);
  }

  function setStatus(node, message, kind) {
    node.textContent = message || '';
    node.className = 'status' + (kind ? ' status-' + kind : '');
  }

  function buildTable(columns, rows, toRow) {
    var head = el('tr', {}, columns.map(function (column) {
      return el('th', { text: column });
    }));
    var body = el('tbody', {}, rows.map(function (row) {
      var cells = toRow(row).map(function (cell) {
        var td = el('td');
        append(td, cell);
        return td;
      });
      return el('tr', {}, cells);
    }));
    return el('table', { className: 'grid' }, el('thead', {}, head), body);
  }

  function loginPanel(onLoggedIn) {
    var status = el('p', { className: 'status' });
    var email = el('input', { type: 'email', placeholder: '邮箱', required: true, autocomplete: 'username' });
    var password = el('input', {
      type: 'password',
      placeholder: '密码（至少 8 位）',
      required: true,
      autocomplete: 'current-password'
    });
    async function submit(action) {
      setStatus(status, '处理中…');
      try {
        await action(email.value.trim(), password.value);
        setStatus(status, '');
        onLoggedIn();
      } catch (error) {
        setStatus(status, error.message, 'error');
      }
    }
    var resetCode = el('input', { placeholder: '6 位验证码', autocomplete: 'one-time-code' });
    var resetPassword = el('input', {
      type: 'password',
      placeholder: '新密码（8–72 位）',
      autocomplete: 'new-password'
    });
    async function postJson(path, body) {
      var response = await fetch(path, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body)
      });
      var data = null;
      try {
        data = await response.json();
      } catch (ignored) {
        data = null;
      }
      if (!response.ok) {
        throw new Error(errorMessage(data, response.status));
      }
      return data;
    }
    var resetFlow = el('div', { className: 'hidden' },
      el('label', {}, '验证码（mock 邮件通道发送，当前可在运营页外发消息里查看）', resetCode),
      el('label', {}, '新密码', resetPassword),
      el('div', { className: 'row' },
        el('button', {
          type: 'button',
          className: 'secondary',
          text: '发送验证码',
          on: {
            click: async function () {
              setStatus(status, '发送中…');
              try {
                var sent = await postJson('/api/auth/password/forgot', { email: email.value.trim() });
                setStatus(status, sent.message, 'ok');
              } catch (error) {
                setStatus(status, error.message, 'error');
              }
            }
          }
        }),
        el('button', {
          type: 'button',
          text: '重置密码',
          on: {
            click: async function () {
              setStatus(status, '重置中…');
              try {
                var done = await postJson('/api/auth/password/reset', {
                  email: email.value.trim(),
                  code: resetCode.value.trim(),
                  newPassword: resetPassword.value
                });
                setStatus(status, done.message, 'ok');
              } catch (error) {
                setStatus(status, error.message, 'error');
              }
            }
          }
        })
      )
    );
    var form = el('form', {
      className: 'card auth-card',
      on: {
        submit: function (event) {
          event.preventDefault();
          submit(login);
        }
      }
    },
      el('h2', { text: '登录网关' }),
      el('label', {}, '邮箱', email),
      el('label', {}, '密码', password),
      el('div', { className: 'row' },
        el('button', { type: 'submit', text: '登录' }),
        el('button', {
          type: 'button',
          className: 'secondary',
          text: '注册新读者',
          on: {
            click: function () {
              submit(register);
            }
          }
        }),
        el('button', {
          type: 'button',
          className: 'secondary',
          text: '忘记密码？',
          on: {
            click: function () {
              resetFlow.classList.toggle('hidden');
            }
          }
        })
      ),
      resetFlow,
      status
    );
    return form;
  }

  window.BF = {
    el: el,
    append: append,
    clear: clear,
    api: api,
    download: download,
    preview: preview,
    upload: upload,
    login: login,
    register: register,
    logout: logout,
    currentUser: currentUser,
    clearSession: clearSession,
    formatMicros: formatMicros,
    formatFen: formatFen,
    formatTime: formatTime,
    randomKey: randomKey,
    setStatus: setStatus,
    buildTable: buildTable,
    loginPanel: loginPanel
  };
})();
