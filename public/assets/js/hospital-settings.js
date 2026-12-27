/**
 * Shared hospital branding/contact loader.
 * Loads admin-managed hospital settings and applies them to any element with
 * a data-hospital attribute: name, address, phone, email, gst, license, reg.
 */
(function () {
  function mapSettings(s) {
    s = s || {};
    return {
      name: s.hospital_name || '',
      address: s.address || '',
      phone: s.phone || '',
      email: s.email || '',
      gst: s.gst_number || '',
      license: s.drug_license || '',
      reg: s.registration_number || '',
      emergency: s.emergency_contact || ''
    };
  }

  function applyHospitalSettings(settings) {
    var raw = settings || {};
    window.NiramayaHospitalSettings = raw;
    var map = mapSettings(raw);
    document.querySelectorAll('[data-hospital]').forEach(function (el) {
      var keys = (el.getAttribute('data-hospital') || '').split('|');
      var prefix = el.getAttribute('data-hospital-prefix') || '';
      var suffix = el.getAttribute('data-hospital-suffix') || '';
      var separator = el.getAttribute('data-hospital-sep') || ' | ';
      var values = keys.map(function (k) { return map[k.trim()] || ''; }).filter(Boolean);
      if (values.length === 0) {
        if (el.hasAttribute('data-hide-empty')) el.style.display = 'none';
        return;
      }
      el.textContent = prefix + values.join(separator) + suffix;
      el.style.display = '';
    });
    document.querySelectorAll('[data-hospital-title]').forEach(function (el) {
      var keys = (el.getAttribute('data-hospital-title') || 'name').split('|');
      var vals = keys.map(function (k) { return map[k.trim()] || ''; }).filter(Boolean);
      if (vals.length) document.title = vals.join(' — ');
    });
  }

  window.applyHospitalSettings = applyHospitalSettings;
  window.loadNiramayaHospitalSettings = function () {
    if (!window.__niramayaSettingsPromise) {
      window.__niramayaSettingsPromise = fetch('/api/public/settings')
        .then(function (r) { return r.ok ? r.json() : {}; })
        .then(function (d) {
          if (window.NiramayaHospitalSettings && Object.keys(window.NiramayaHospitalSettings).length) {
            applyHospitalSettings(window.NiramayaHospitalSettings);
            return window.NiramayaHospitalSettings;
          }
          applyHospitalSettings(d);
          return d;
        })
        .catch(function () { return {}; });
    }
    return window.__niramayaSettingsPromise;
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { window.loadNiramayaHospitalSettings(); });
  } else {
    window.loadNiramayaHospitalSettings();
  }
})();
