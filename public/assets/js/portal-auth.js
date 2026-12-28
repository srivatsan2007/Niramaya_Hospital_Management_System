// Shared helpers for the Patient Portal and Administration Portal auth pages.
// Uses the existing server APIs: /api/login, /api/register, /api/forgot-password, /api/reset-password.
(function () {
  'use strict';

  function showToast(message) {
    var toast = document.getElementById('toast');
    if (!toast) return;
    toast.textContent = message;
    toast.classList.add('show');
    clearTimeout(showToast._timer);
    showToast._timer = setTimeout(function () { toast.classList.remove('show'); }, 3000);
  }

  function escapeHtml(str) {
    return String(str == null ? '' : str)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  }

  // Show / Hide password buttons
  document.querySelectorAll('.password-toggle').forEach(function (btn) {
    btn.addEventListener('click', function () {
      var input = document.getElementById(btn.getAttribute('data-target'));
      if (!input) return;
      var show = input.type === 'password';
      input.type = show ? 'text' : 'password';
      btn.textContent = show ? 'Hide' : 'Show';
      btn.setAttribute('aria-label', show ? 'Hide password' : 'Show password');
      btn.setAttribute('aria-pressed', show ? 'true' : 'false');
      input.focus();
    });
  });

  // Remember Me stores only the login identifier on this device (never the password).
  window.portalAuth = {
    showToast: showToast,
    escapeHtml: escapeHtml,

    restoreRemembered: function (key, inputId, checkboxId) {
      try {
        var saved = localStorage.getItem(key);
        if (saved) {
          var input = document.getElementById(inputId);
          var chk = document.getElementById(checkboxId);
          if (input) input.value = saved;
          if (chk) chk.checked = true;
        }
      } catch (e) {}
    },

    saveRemembered: function (key, inputId, checkboxId) {
      try {
        var input = document.getElementById(inputId);
        var chk = document.getElementById(checkboxId);
        if (chk && chk.checked && input && input.value.trim()) {
          localStorage.setItem(key, input.value.trim());
        } else {
          localStorage.removeItem(key);
        }
      } catch (e) {}
    },

    clearRemembered: function (key) {
      try { localStorage.removeItem(key); } catch (e) {}
    },

    // Writes the server-confirmed identity into the existing browser storage keys.
    storeSession: function (data, fallbackIdentifier) {
      var role = String(data.role || '').toLowerCase();
      var email = String(data.email || fallbackIdentifier || '').toLowerCase();
      var patientKey = data.patientId || data.assignedId || '';
      try {
        sessionStorage.setItem('niramaya_role', role);
        sessionStorage.setItem('niramaya_name', data.name || '');
        sessionStorage.setItem('niramaya_email', email);
        sessionStorage.setItem('niramaya_current_user_email', email);
        sessionStorage.setItem('niramaya_patient_id', patientKey);
        sessionStorage.setItem('niramaya_current_patient_id', patientKey);
        sessionStorage.setItem('userId', patientKey);
        sessionStorage.setItem('niramaya_age', data.age || '');
        sessionStorage.setItem('niramaya_gender', data.gender || '');
        sessionStorage.setItem('niramaya_phone', data.phone || '');
        sessionStorage.removeItem('niramaya_weight');
        sessionStorage.removeItem('niramaya_height');
        sessionStorage.setItem('niramaya_portal', role);
        localStorage.setItem('userRole', role);
        localStorage.setItem('userName', data.name || '');
      } catch (e) {}
    }
  };

  // ---------------- Forgot Password (existing OTP + reset workflow) ----------------
  var forgotStep = 1;
  var resetEmail = '';
  var resetCallback = null;

  function q(id) { return document.getElementById(id); }

  function setError(message) {
    var box = q('forgotError');
    if (!box) return;
    if (!message) { box.classList.remove('show'); box.textContent = ''; return; }
    box.textContent = message;
    box.classList.add('show');
  }

  function showStep(step) {
    forgotStep = step;
    var s1 = q('forgotStep1');
    var s2 = q('forgotStep2');
    if (s1) s1.style.display = step === 1 ? 'block' : 'none';
    if (s2) s2.style.display = step === 2 ? 'block' : 'none';
    setError('');
  }

  window.openForgotModal = function (prefill) {
    var overlay = q('forgotModalOverlay');
    if (!overlay) return;
    var input = q('forgotEmailInput');
    if (input && prefill && !input.value.trim()) input.value = prefill;
    showStep(1);
    overlay.classList.add('show');
    if (input) setTimeout(function () { input.focus(); }, 40);
  };

  window.closeForgotModal = function () {
    var overlay = q('forgotModalOverlay');
    if (overlay) overlay.classList.remove('show');
    setError('');
  };

  window.backToForgotStep1 = function () {
    showStep(1);
    var input = q('forgotEmailInput');
    if (input) input.focus();
  };

  window.bindForgotPassword = function (onResetSuccess) {
    resetCallback = onResetSuccess || null;
    var sendBtn = q('btnSendForgotOtp');
    var resetBtn = q('btnSubmitPasswordReset');

    if (sendBtn) {
      sendBtn.addEventListener('click', async function () {
        var email = (q('forgotEmailInput') && q('forgotEmailInput').value.trim().toLowerCase()) || '';
        if (!email || !email.includes('@')) {
          setError('Please enter a valid registered email address.');
          return;
        }
        setError('');
        var original = sendBtn.innerHTML;
        sendBtn.disabled = true;
        sendBtn.innerHTML = 'Sending recovery code…';
        try {
          var res = await fetch('/api/forgot-password', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ email: email })
          });
          var data = await res.json();
          if (!data.success) {
            setError(data.message || 'Could not start password recovery.');
            return;
          }
          resetEmail = email;
          var otpBanner = q('lblSimulatedForgotOtp');
          if (otpBanner) otpBanner.textContent = 'Sent privately';
          var msg = q('forgotOtpMessage');
          if (msg) msg.textContent = 'If this email is registered, a recovery code has been sent for ' + email + '. Check your email or contact hospital support.';
          showStep(2);
          showToast('If the email is registered, a recovery code was sent privately.');
        } catch (err) {
          setError('Server communication error. Please try again.');
        } finally {
          sendBtn.disabled = false;
          sendBtn.innerHTML = original;
        }
      });
    }

    if (resetBtn) {
      resetBtn.addEventListener('click', async function () {
        var otp = (q('forgotOtpInput') && q('forgotOtpInput').value.trim()) || '';
        var newPass = (q('forgotNewPassword') && q('forgotNewPassword').value) || '';
        var confirmPass = (q('forgotConfirmPassword') && q('forgotConfirmPassword').value) || '';
        if (!resetEmail) { showStep(1); return; }
        if (otp.length !== 6) {
          setError('Please enter the 6-digit recovery code.');
          return;
        }
        if (newPass.length < 6) {
          setError('Password must be at least 6 characters long.');
          return;
        }
        if (newPass !== confirmPass) {
          setError('Passwords do not match. Please check and re-enter.');
          return;
        }
        setError('');
        var original = resetBtn.innerHTML;
        resetBtn.disabled = true;
        resetBtn.innerHTML = 'Resetting password…';
        try {
          var res = await fetch('/api/reset-password', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ email: resetEmail, otp: otp, password: newPass, confirmPassword: confirmPass })
          });
          var data = await res.json();
          if (!data.success) {
            setError(data.message || 'Failed to reset password.');
            return;
          }
          var emailUsed = resetEmail;
          window.closeForgotModal();
          showToast('Password reset successfully. You can now log in.');
          if (resetCallback) resetCallback(emailUsed, newPass);
        } catch (err) {
          setError('Server communication error. Please try again.');
        } finally {
          resetBtn.disabled = false;
          resetBtn.innerHTML = original;
        }
      });
    }
  };

  // Close modal on overlay click or Escape, keep keyboard navigation inside.
  document.addEventListener('keydown', function (e) {
    var overlay = q('forgotModalOverlay');
    if (!overlay || !overlay.classList.contains('show')) return;
    if (e.key === 'Escape') { window.closeForgotModal(); return; }
    if (e.key === 'Tab') {
      var focusable = overlay.querySelectorAll('button, input, a[href]');
      var visible = [];
      focusable.forEach(function (el) {
        if (el.offsetParent !== null && !el.disabled) visible.push(el);
      });
      if (!visible.length) return;
      var first = visible[0];
      var last = visible[visible.length - 1];
      if (e.shiftKey && document.activeElement === first) { e.preventDefault(); last.focus(); }
      else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus(); }
    }
  });

  document.addEventListener('click', function (e) {
    var overlay = q('forgotModalOverlay');
    if (overlay && e.target === overlay) window.closeForgotModal();
  });
})();
