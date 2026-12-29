/* Staff leave request widget for doctor, nurse, lab, pharmacy and reception portals. */
(function () {
  if (document.getElementById('lrFab')) return;

  var STATUS_COLORS = {
    Pending: 'background:#FEF3C7;color:#92400E;',
    Approved: 'background:#D1FAE5;color:#065F46;',
    Rejected: 'background:#FEE2E2;color:#991B1B;'
  };

  function esc(v) {
    return String(v == null ? '' : v)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }

  function today() {
    return new Date().toISOString().split('T')[0];
  }

  function inject() {
    var btn = document.createElement('button');
    btn.id = 'lrFab';
    btn.type = 'button';
    btn.textContent = '📝 Leave Request';
    btn.style.cssText = 'position:fixed;right:18px;bottom:18px;z-index:950;background:#0D6EFD;color:#fff;border:none;border-radius:24px;padding:10px 16px;font-weight:700;font-size:0.85rem;cursor:pointer;box-shadow:0 6px 18px rgba(13,110,253,0.35);font-family:inherit;';
    btn.onclick = openModal;
    document.body.appendChild(btn);

    var wrap = document.createElement('div');
    wrap.id = 'lrModal';
    wrap.style.cssText = 'display:none;position:fixed;inset:0;background:rgba(15,23,42,0.55);z-index:1200;align-items:center;justify-content:center;padding:16px;';
    wrap.innerHTML =
      '<div style="background:#fff;border-radius:16px;width:100%;max-width:560px;max-height:88vh;overflow-y:auto;padding:22px;box-shadow:0 20px 50px rgba(0,0,0,0.25);font-family:inherit;color:#0F172A;">' +
        '<div style="display:flex;justify-content:space-between;align-items:center;border-bottom:1px solid #E2E8F0;padding-bottom:10px;margin-bottom:14px;">' +
          '<h3 style="margin:0;font-size:1.1rem;">📝 Leave Request</h3>' +
          '<button type="button" id="lrClose" style="border:none;background:#F1F5F9;border-radius:8px;padding:6px 10px;cursor:pointer;font-weight:700;">✕</button>' +
        '</div>' +
        '<form id="lrForm" style="display:grid;gap:10px;">' +
          '<label style="font-size:0.8rem;font-weight:700;">Leave Type *</label>' +
          '<select id="lrType" required style="padding:9px 10px;border:1px solid #CBD5E1;border-radius:8px;">' +
            '<option value="">-- Select Leave Type --</option>' +
            '<option value="Casual Leave">Casual Leave</option>' +
            '<option value="Sick Leave">Sick Leave</option>' +
            '<option value="Earned Leave">Earned Leave</option>' +
            '<option value="Emergency Leave">Emergency Leave</option>' +
            '<option value="Maternity / Paternity Leave">Maternity / Paternity Leave</option>' +
          '</select>' +
          '<div style="display:grid;grid-template-columns:1fr 1fr;gap:10px;">' +
            '<div><label style="font-size:0.8rem;font-weight:700;display:block;margin-bottom:4px;">From Date *</label><input type="date" id="lrFrom" required style="width:100%;box-sizing:border-box;padding:9px 10px;border:1px solid #CBD5E1;border-radius:8px;"></div>' +
            '<div><label style="font-size:0.8rem;font-weight:700;display:block;margin-bottom:4px;">To Date *</label><input type="date" id="lrTo" required style="width:100%;box-sizing:border-box;padding:9px 10px;border:1px solid #CBD5E1;border-radius:8px;"></div>' +
          '</div>' +
          '<label style="font-size:0.8rem;font-weight:700;">Reason *</label>' +
          '<textarea id="lrReason" rows="3" required placeholder="Tell the reason for your leave" style="padding:9px 10px;border:1px solid #CBD5E1;border-radius:8px;font-family:inherit;"></textarea>' +
          '<button type="submit" id="lrSubmit" style="background:#059669;color:#fff;border:none;border-radius:8px;padding:10px 14px;font-weight:700;cursor:pointer;">Submit Leave Request</button>' +
          '<div id="lrMsg" style="font-size:0.82rem;min-height:18px;"></div>' +
        '</form>' +
        '<div style="border-top:1px solid #E2E8F0;margin-top:16px;padding-top:12px;">' +
          '<div style="font-weight:700;font-size:0.9rem;margin-bottom:8px;">My Leave Requests</div>' +
          '<div id="lrList" style="display:grid;gap:8px;font-size:0.82rem;">Loading...</div>' +
        '</div>' +
      '</div>';
    document.body.appendChild(wrap);

    document.getElementById('lrClose').onclick = closeModal;
    wrap.addEventListener('click', function (e) { if (e.target === wrap) closeModal(); });
    document.getElementById('lrForm').addEventListener('submit', submit);

    var fromEl = document.getElementById('lrFrom');
    var toEl = document.getElementById('lrTo');
    fromEl.value = today();
    toEl.value = today();
    fromEl.addEventListener('change', function () {
      if (toEl.value && toEl.value < fromEl.value) toEl.value = fromEl.value;
    });
  }

  function openModal() {
    document.getElementById('lrModal').style.display = 'flex';
    document.getElementById('lrMsg').textContent = '';
    loadMyRequests();
  }

  function closeModal() {
    document.getElementById('lrModal').style.display = 'none';
  }

  async function loadMyRequests() {
    var listEl = document.getElementById('lrList');
    if (!listEl) return;
    try {
      var res = await fetch('/api/leave-requests');
      if (!res.ok) throw new Error('HTTP ' + res.status);
      var list = await res.json();
      if (!Array.isArray(list) || list.length === 0) {
        listEl.innerHTML = '<div style="color:#64748B;">You have not submitted any leave request yet.</div>';
        return;
      }
      listEl.innerHTML = list.map(function (r) {
        var style = STATUS_COLORS[r.status] || STATUS_COLORS.Pending;
        return '<div style="border:1px solid #E2E8F0;border-radius:10px;padding:10px;">' +
          '<div style="display:flex;justify-content:space-between;gap:8px;align-items:center;">' +
            '<strong>' + esc(r.leaveType) + '</strong>' +
            '<span style="padding:2px 8px;border-radius:10px;font-weight:700;font-size:0.75rem;' + style + '">' + esc(r.status) + '</span>' +
          '</div>' +
          '<div style="color:#475569;margin-top:4px;">' + esc(r.fromDate) + ' to ' + esc(r.toDate) + '</div>' +
          '<div style="color:#64748B;margin-top:2px;">' + esc(r.reason) + '</div>' +
          (r.adminNotes ? '<div style="color:#0F172A;margin-top:4px;"><b>Admin note:</b> ' + esc(r.adminNotes) + '</div>' : '') +
        '</div>';
      }).join('');
    } catch (e) {
      listEl.innerHTML = '<div style="color:#DC2626;">Could not load your leave requests.</div>';
    }
  }

  async function submit(e) {
    e.preventDefault();
    var msg = document.getElementById('lrMsg');
    var btn = document.getElementById('lrSubmit');
    var payload = {
      leaveType: document.getElementById('lrType').value,
      fromDate: document.getElementById('lrFrom').value,
      toDate: document.getElementById('lrTo').value,
      reason: document.getElementById('lrReason').value.trim()
    };
    if (!payload.leaveType || !payload.fromDate || !payload.toDate || !payload.reason) {
      msg.style.color = '#DC2626';
      msg.textContent = 'Please fill all fields.';
      return;
    }
    btn.disabled = true;
    try {
      var res = await fetch('/api/leave-requests', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      });
      var data = await res.json();
      if (data && data.success) {
        msg.style.color = '#059669';
        msg.textContent = '✓ ' + (data.message || 'Leave request submitted.');
        document.getElementById('lrForm').reset();
        document.getElementById('lrFrom').value = today();
        document.getElementById('lrTo').value = today();
        loadMyRequests();
      } else {
        msg.style.color = '#DC2626';
        msg.textContent = (data && data.message) || 'Could not submit leave request.';
      }
    } catch (err) {
      msg.style.color = '#DC2626';
      msg.textContent = 'Network error. Please try again.';
    } finally {
      btn.disabled = false;
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', inject);
  } else {
    inject();
  }
})();
