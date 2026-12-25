// Niramaya page guard.
// Checks the server session before the page loads data and on every protected API call.
(function () {
  'use strict';
  var origFetch = window.fetch ? window.fetch.bind(window) : null;
  if (!origFetch) return;

  var DASHBOARD_BY_ROLE = {
    admin: '/admin-dashboard.html',
    doctor: '/doctor-dashboard.html',
    nurse: '/nurse-dashboard.html',
    pharmacy: '/pharmacy-dashboard.html',
    technician: '/lab-dashboard.html',
    receptionist: '/receptionist-dashboard.html',
    patient: '/dashboard.html'
  };

  var PATIENT_LOGIN = '/patient/login';
  var ADMIN_LOGIN = '/admin/login';

  var PAGE_ROLES = {
    'admin-dashboard.html': ['admin'],
    'admin.html': ['admin'],
    'dashboard.html': ['patient'],
    'doctor-dashboard.html': ['doctor'],
    'nurse-dashboard.html': ['nurse'],
    'pharmacy-dashboard.html': ['pharmacy'],
    'lab-dashboard.html': ['technician'],
    'receptionist-dashboard.html': ['receptionist'],
    'telemedicine.html': ['doctor', 'patient']
  };

  var STAFF_PAGES = [
    'admin-dashboard.html', 'admin.html', 'doctor-dashboard.html', 'nurse-dashboard.html',
    'pharmacy-dashboard.html', 'lab-dashboard.html', 'receptionist-dashboard.html'
  ];

  var PUBLIC_API = [
    '/api/login', '/api/logout', '/api/login-status', '/api/register',
    '/api/send-otp', '/api/forgot-password', '/api/reset-password',
    '/api/contact/submit', '/api/doctors', '/api/health'
  ];

  function normalizeRole(role) {
    var r = String(role || '').toLowerCase().trim();
    if (r === 'administrator') return 'admin';
    if (r === 'pharmacist') return 'pharmacy';
    if (r === 'lab_tech') return 'technician';
    if (r === 'reception') return 'receptionist';
    if (r.indexOf('admin') !== -1) return 'admin';
    return r;
  }

  function currentPage() {
    var parts = (window.location.pathname || '').split('/');
    return (parts[parts.length - 1] || 'index.html').toLowerCase();
  }

  function isStaffPage(page) {
    return STAFF_PAGES.indexOf(page) !== -1;
  }

  function loginPathFor(role, page) {
    if (role) return role === 'patient' ? PATIENT_LOGIN : ADMIN_LOGIN;
    if (page && isStaffPage(page)) return ADMIN_LOGIN;
    if (page === 'telemedicine.html') return PATIENT_LOGIN;
    return PATIENT_LOGIN;
  }

  function goLogin(roleHint) {
    var role = normalizeRole(roleHint || sessionStorage.getItem('niramaya_role') || '');
    var page = currentPage();
    try { sessionStorage.clear(); } catch (e) {}
    var target = loginPathFor(role, page);
    if (window.location.pathname !== target) window.location.replace(target);
  }

  function goDashboard(role) {
    var target = DASHBOARD_BY_ROLE[role];
    if (target && target !== window.location.pathname) {
      window.location.replace(target);
      return true;
    }
    return false;
  }

  // Each dashboard has its own session key/cookie (patient, doctor, nurse, admin,
  // pharmacy, technician, receptionist), so logins in different tabs do not replace each other.
  var PAGE_SESSION_KEYS = {
    'dashboard.html': 'patient',
    'doctor-dashboard.html': 'doctor',
    'nurse-dashboard.html': 'nurse',
    'admin-dashboard.html': 'admin',
    'admin.html': 'admin',
    'pharmacy-dashboard.html': 'pharmacy',
    'lab-dashboard.html': 'technician',
    'receptionist-dashboard.html': 'receptionist'
  };

  function currentPortal() {
    try {
      var saved = normalizeRole(sessionStorage.getItem('niramaya_portal'));
      if (saved && saved !== 'staff') return saved;
    } catch (e) {}
    var page = currentPage();
    if (PAGE_SESSION_KEYS[page]) return PAGE_SESSION_KEYS[page];
    if (page === 'index.html' || page === 'login.html') return 'patient';
    if (page === 'telemedicine.html') {
      try {
        var stored = normalizeRole(sessionStorage.getItem('niramaya_role') || localStorage.getItem('userRole'));
        if (stored === 'doctor' || stored === 'patient') return stored;
      } catch (e) {}
      return '';
    }
    try {
      var role = normalizeRole(localStorage.getItem('userRole'));
      if (role && role !== 'staff') return role;
    } catch (e) {}
    return '';
  }

  function addPortalHeader(input, init) {
    var url = typeof input === 'string' ? input : (input && input.url) || '';
    var isApi = url.indexOf('/api/') === 0 || url.indexOf(window.location.origin + '/api/') === 0;
    if (!isApi) return init;
    var portal = currentPortal();
    if (!portal) return init;
    var headers = new Headers((init && init.headers) || (input instanceof Request ? input.headers : undefined));
    headers.set('X-Niramaya-Portal', portal);
    var next = {};
    if (init) for (var k in init) { if (Object.prototype.hasOwnProperty.call(init, k)) next[k] = init[k]; }
    next.headers = headers;
    return next;
  }

  var authReady = origFetch('/api/auth/session', addPortalHeader('/api/auth/session', {
    credentials: 'same-origin',
    headers: { 'Accept': 'application/json' }
  })).then(function (res) {
    if (!res || !res.ok) throw new Error('no-session');
    return res.json();
  }).then(function (data) {
    if (!data || !data.success) throw new Error('no-session');
    var role = normalizeRole(data.role);
    try {
      sessionStorage.setItem('niramaya_portal', role);
      sessionStorage.setItem('niramaya_role', role);
      sessionStorage.setItem('niramaya_name', data.name || '');
      sessionStorage.setItem('niramaya_current_user_email', data.email || '');
      sessionStorage.setItem('niramaya_email', data.email || '');
      sessionStorage.setItem('niramaya_patient_id', data.userId || '');
      sessionStorage.setItem('niramaya_current_patient_id', data.userId || '');
      sessionStorage.setItem('userId', data.userId || '');
      localStorage.setItem('userRole', role);
      localStorage.setItem('userName', data.name || '');
    } catch (e) {}

    var allowed = PAGE_ROLES[currentPage()];
    if (allowed && allowed.indexOf(role) === -1) {
      if (!goDashboard(role)) {
        var target = loginPathFor(role, currentPage());
        try { sessionStorage.clear(); } catch (e) {}
        window.location.replace(target);
      }
      return new Promise(function () {});
    }
    return data;
  }).catch(function () {
    goLogin();
    return new Promise(function () {});
  });

  // Pages can wait for this promise to get the server-verified identity (including patient ID).
  window.niramayaAuthReady = authReady;

  function isPublicApi(url) {
    if (url.indexOf('/api/') !== 0) return true;
    for (var i = 0; i < PUBLIC_API.length; i++) {
      var base = PUBLIC_API[i];
      if (url === base || url.indexOf(base + '?') === 0 || url.indexOf(base + '/') === 0) {
        return true;
      }
    }
    return false;
  }

  window.fetch = function (input, init) {
    var url = typeof input === 'string' ? input : (input && input.url) || '';
    var nextInit = addPortalHeader(input, init);
    if (isPublicApi(url)) return origFetch(input, nextInit);
    return authReady.then(function () {
      return origFetch(input, addPortalHeader(input, nextInit));
    }).then(function (res) {
      if (res && res.status === 401) goLogin();
      return res;
    });
  };

  window.niramayaLogout = function () {
    var role = normalizeRole(sessionStorage.getItem('niramaya_role') || localStorage.getItem('userRole') || '');
    var portal = role || currentPortal();
    try { sessionStorage.clear(); } catch (e) {}
    try {
      localStorage.removeItem('userRole');
      localStorage.removeItem('userName');
    } catch (e) {}
    var target = loginPathFor(role, currentPage());
    var headers = { 'Content-Type': 'application/json' };
    if (portal) headers['X-Niramaya-Portal'] = portal;
    return origFetch('/api/logout', {
      method: 'POST',
      credentials: 'same-origin',
      headers: headers,
      body: '{}'
    }).catch(function () {}).then(function () {
      try { localStorage.removeItem('niramaya_remember_me'); } catch (e) {}
      window.location.replace(target);
    });
  };
})();
