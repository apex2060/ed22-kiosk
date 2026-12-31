/*
 * window.kiosk: the page-side API of the Little Explorer app.
 * Injected only into https://ed22.org and https://*.ed22.org pages.
 */
(function () {
  'use strict';
  if (window.kiosk || !window.KioskNative) return;

  var nativeObject = window.KioskNative;
  var nextId = 1;
  var pending = {};
  var listeners = {};
  var sensorCallbacks = {};

  nativeObject.onmessage = function (event) {
    var msg;
    try { msg = JSON.parse(event.data); } catch (e) { return; }

    if (msg.id != null && pending[msg.id]) {
      var p = pending[msg.id];
      delete pending[msg.id];
      if (msg.error) p.reject(new Error(msg.error)); else p.resolve(msg.result);
      return;
    }
    if (!msg.event) return;
    if (msg.event === 'sensor') {
      var cb = sensorCallbacks[msg.data.watchId];
      if (cb) { try { cb(msg.data); } catch (e) { console.error(e); } }
      return;
    }
    (listeners[msg.event] || []).slice().forEach(function (fn) {
      try { fn(msg.data); } catch (e) { console.error(e); }
    });
    // kiosk.midi callbacks (kiosk.on('midi' | 'midiClose') listeners above also fire).
    if (msg.event === 'midi' && typeof kiosk.midi.onmessage === 'function') {
      try { kiosk.midi.onmessage(msg.data.data); } catch (e) { console.error(e); }
    }
    if (msg.event === 'midiClose' && typeof kiosk.midi.onclose === 'function') {
      try { kiosk.midi.onclose(); } catch (e) { console.error(e); }
    }
    // kiosk.ble callbacks (kiosk.on('ble' | 'bleClose' | 'bleScan') listeners above also fire).
    if (msg.event === 'ble' && typeof kiosk.ble.onmessage === 'function') {
      try { kiosk.ble.onmessage(msg.data); } catch (e) { console.error(e); }
    }
    if (msg.event === 'bleClose' && typeof kiosk.ble.onclose === 'function') {
      try { kiosk.ble.onclose(msg.data); } catch (e) { console.error(e); }
    }
    // Legacy window.Android NFC callback: nfcScanResult(url, or the tag id when there is no URL).
    if (msg.event === 'nfc' && typeof window.nfcScanResult === 'function') {
      try { window.nfcScanResult(msg.data.url || msg.data.id); } catch (e) { console.error(e); }
    }
  };

  function call(method, args) {
    return new Promise(function (resolve, reject) {
      var id = nextId++;
      pending[id] = { resolve: resolve, reject: reject };
      nativeObject.postMessage(JSON.stringify({ id: id, method: method, args: args || {} }));
    });
  }

  function method(name) {
    return function (args) { return call(name, args); };
  }

  var kiosk = {
    isKiosk: true,
    version: null,
    deviceId: null,

    /** Low-level access to any native method: kiosk.call('getBattery'). */
    call: call,

    /** Subscribe to pushed events: 'battery', 'network', 'nfc', 'speech', 'focus', 'screen', 'policy', 'apps',
     *  'brightness', 'volume', 'quickSettings'. */
    on: function (event, fn) { (listeners[event] = listeners[event] || []).push(fn); },
    off: function (event, fn) {
      var list = listeners[event];
      if (!list) return;
      var i = list.indexOf(fn);
      if (i >= 0) list.splice(i, 1);
    },

    // System information
    getBattery: method('getBattery'),
    getNetwork: method('getNetwork'),
    getWifi: method('getWifi'),
    getDevice: method('getDevice'),
    getStorage: method('getStorage'),
    getMemory: method('getMemory'),
    getLocation: function (options) { return call('getLocation', options); },
    getScreen: method('getScreen'),
    isInFocus: method('isInFocus'),

    // NFC tag reading (scans arrive as 'nfc' events while enabled)
    nfc: {
      status: method('nfcStatus'),
      enable: method('nfcEnable'),
      disable: method('nfcDisable')
    },

    // One MIDI device (USB, or Bluetooth LE MIDI found by a scan). open({match, transport, timeoutMs}) resolves
    // {name, manufacturer, transport, canSend, canReceive}; incoming messages call onmessage([bytes]); onclose() when it goes away.
    midi: {
      open: function (opts) { return call('midiOpen', opts || {}); },
      send: function (bytes) { return call('midiSend', { data: Array.prototype.slice.call(bytes || []) }); },
      close: method('midiClose'),
      onmessage: null,
      onclose: null
    },

    // Generic Bluetooth LE GATT bridge (also backs the document-start navigator.bluetooth shim).
    ble: {
      available: method('bleAvailable'),
      getDevices: method('bleGetDevices'),
      startScan: function (opts) { return call('bleStartScan', opts || {}); },
      stopScan: method('bleStopScan'),
      open: function (opts) { return call('bleOpen', opts || {}); },
      write: function (opts) {
        opts = opts || {};
        return call('bleWrite', {
          deviceId: opts.deviceId,
          service: opts.service,
          characteristic: opts.characteristic,
          data: Array.prototype.slice.call(opts.data || []),
          withResponse: opts.withResponse !== false
        });
      },
      read: function (opts) { return call('bleRead', opts || {}); },
      subscribe: function (opts) { return call('bleSubscribe', opts || {}); },
      unsubscribe: function (opts) { return call('bleUnsubscribe', opts || {}); },
      close: function (opts) { return call('bleClose', opts || {}); },
      onmessage: null,
      onclose: null
    },

    // Native key/value storage that survives clearing web data (string values)
    storage: {
      get: function (key) { return call('storageGet', { key: String(key) }); },
      set: function (key, value) { return call('storageSet', { key: String(key), value: String(value) }); },
      remove: function (key) { return call('storageRemove', { key: String(key) }); },
      keys: method('storageKeys')
    },

    // Permissions: 'camera', 'microphone', 'location', 'phone', 'activity', 'bluetooth'
    permissions: {
      query: method('getPermissions'),
      request: function (names) { return call('requestPermissions', { permissions: names }); }
    },

    // Sensors
    sensors: {
      list: method('sensorList'),
      watch: function (type, callback, options) {
        var rateMs = (options && options.rateMs) || 100;
        return call('sensorWatch', { type: type, rateMs: rateMs }).then(function (id) {
          sensorCallbacks[id] = callback;
          return id;
        });
      },
      clear: function (watchId) {
        delete sensorCallbacks[watchId];
        return call('sensorClear', { watchId: watchId });
      }
    },

    // Device account: link this device to its Firestore doc with a Firebase custom token
    setAuth: function (opts) {
      opts = opts || {};
      if (!opts.token) return Promise.reject(new Error('token is required'));
      return call('setAuth', { token: String(opts.token), deviceDocId: opts.deviceDocId == null ? null : String(opts.deviceDocId) });
    },
    getAuth: method('getAuth'),
    // Push a policy from the page (offline-safe); the newer rev of {doc, local} is applied
    policy: {
      set: function (policy) { return call('policySet', { policy: policy }); },
      get: method('policyGet'),
      // "Must finish first": {studentId, date: 'yyyy-MM-dd', unmet: ['plan:<id>', 'tool:<id>', 'tool:app:<package>']} -> {ok:true}
      need: function (need) { return call('policyNeed', { need: need }); }
    },
    // The active child's screen time on this tablet: {allowed, why, left, until, next, ends, warn}. The tablet enforces it;
    // Screen time: deviceTime() = active child, deviceTime(studentId) = any child; deviceTimeExtra(studentId) = 30 more minutes.
    // kiosk.on('deviceTime', fn) fires on changes and kiosk.on('deviceTimeWarning', fn) a few minutes before it runs out.
    deviceTime: function (sid) {
      return call('deviceTime', sid == null ? {} : typeof sid === 'object' ? sid : { studentId: String(sid) });
    },
    deviceTimeExtra: function (sid) {
      return call('deviceTimeExtra', sid == null ? {} : typeof sid === 'object' ? sid : { studentId: String(sid) });
    },
    // Turns the screen off (device owner lockNow); resolves true when it did, false when this device cannot.
    screenOff: method('screenOff'),
    // Web filter (Private DNS from policy.dns): {mode, host, why, rev, ok, err, since, at, paused, text}. kiosk.on('dns', fn) on changes.
    // While paused (mode 'fallback'), parent mode should show `text` ("Web filter paused — no connection to the filter").
    dns: method('dnsStatus'),
    // The child using the tablet (null = parent mode), for the allowed-apps rules; works offline.
    // An id string, or {studentId}. Objects are not String()'d (that would become "[object Object]").
    // An object with no studentId key is forwarded without that field so the native side leaves the active child unchanged.
    setActiveChild: function (child) {
      if (child != null && typeof child === 'object') {
        if (!Object.prototype.hasOwnProperty.call(child, 'studentId')) {
          return call('setActiveChild', {});
        }
        var sid = child.studentId;
        return call('setActiveChild', { studentId: sid == null ? null : String(sid) });
      }
      return call('setActiveChild', { studentId: child == null ? null : String(child) });
    },
    signOut: method('signOut'),
    // Install an app from an https APK link. opts (optional): {sha256, package, versionCode, certSha256}, each checked only
    // when given. Resolves {id, at, phase, ok, why, package, versionCode, source}; kiosk.on('appInstall', fn) on every change.
    install: function (url, opts) {
      var o = {};
      opts = opts || {};
      for (var k in opts) { if (Object.prototype.hasOwnProperty.call(opts, k)) o[k] = opts[k]; }
      o.url = String(url == null ? '' : url);
      return call('appsInstall', o);
    },
    installStatus: method('appsInstallStatus'),
    // House of Learning: end the visiting family's session (does not sign the house out), arm the visit timer, report to the house doc.
    hol: {
      end: function (opts) { return call('holEnd', opts || {}); },
      setVisit: function (opts) { return call('holSetVisit', opts || {}); },
      report: function (opts) { return call('holReport', opts || {}); },
      takeLogin: function () { return call('holTakeLogin', {}); },
      loginResult: function (loginId, ok, why) { return call('holLoginResult', { loginId: loginId, ok: !!ok, why: why == null ? null : String(why) }); }
    },

    // Temporary Google Play setup window (sign-in + installs). Default 15 minutes, max 60.
    // {open, deadline, remainingMs}. kiosk.on('play', fn) fires when it opens or locks again.
    // /mobile should do its own parent-PIN check before open; the native side does not prompt.
    play: {
      open: function (opts) { return call('playOpen', opts || {}); },
      close: method('playClose'),
      status: method('playStatus')
    },

    // Other installed apps, and launching the ones the device doc's policy allows
    apps: {
      list: method('appsList'),
      usage: method('appsUsage'),
      usageByChild: method('appsUsageByChild'),
      launch: function (pkg) { return call('appsLaunch', { package: String(pkg) }); },
      // Same as kiosk.install, with the url inside opts: {url, sha256?, package?, versionCode?, certSha256?}.
      install: function (opts) { return call('appsInstall', opts || {}); },
      installStatus: method('appsInstallStatus')
    },

    // Device controls
    vibrate: function (msOrPattern) {
      return call('vibrate', Array.isArray(msOrPattern) ? { pattern: msOrPattern } : { ms: msOrPattern || 200 });
    },
    setBrightness: function (level) { return call('setBrightness', { level: level }); },
    getVolume: method('getVolume'),
    // No stream: /mobile's panel (media volume), resolves {level, muted}. With a stream: resolves the per-stream map.
    setVolume: function (level, stream) { return call('setVolume', stream ? { level: level, stream: stream } : { level: level }); },
    setMuted: function (muted) { return call('setMuted', { muted: !!muted }); },
    // /mobile's quick settings panel (same contract as the laptop's window.linux). Setters work only on ed22.org/mobile.
    getQuickSettings: method('getQuickSettings'),
    getBrightness: method('getBrightness'),
    // The tablet cannot scan or join Wi-Fi (allowed.wifi is always false); kept so the contract matches the laptop.
    wifi: {
      list: function () { return Promise.reject(new Error('unsupported')); },
      connect: function () { return Promise.reject(new Error('unsupported')); }
    },
    setKeepScreenOn: function (on) { return call('setKeepScreenOn', { on: on !== false }); },
    setTorch: function (on) { return call('setTorch', { on: on !== false }); },
    setOrientation: function (orientation) { return call('setOrientation', { orientation: orientation }); },
    toast: function (text) { return call('toast', { text: String(text) }); },
    speak: function (text) { return call('speak', { text: String(text) }); },
    stopSpeaking: method('stopSpeaking'),
    cancelSpeak: function (id) { return call('cancelSpeak', { id: String(id) }); },
    reload: method('reload'),
    goHome: method('goHome'),
    reboot: method('reboot')
  };
  kiosk.setPolicy = kiosk.policy.set;

  kiosk.ready = call('hello').then(function (info) {
    kiosk.version = info.version;
    kiosk.deviceId = info.deviceId;
    window.dispatchEvent(new CustomEvent('kioskready', { detail: info }));
    return kiosk;
  });

  Object.defineProperty(window, 'kiosk', { value: kiosk, writable: false, configurable: false });

  // Pages written for the legacy bridge only define nfcScanResult; turn NFC on for them.
  window.addEventListener('load', function () {
    if (typeof window.nfcScanResult === 'function') kiosk.nfc.enable();
  });
})();
